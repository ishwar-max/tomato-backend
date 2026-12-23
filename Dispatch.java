package tomato;

import java.util.*;
import java.util.concurrent.*;
import tomato.Model.*;

/**
 * Dispatch (M4): a delay-queue of jobs drained by worker THREADS - the HTTP request only enqueues.
 *
 * Double-assignment safety:
 *  1. Per-order ReentrantLock: dispatch, accept, timeout and cancel for ONE order are mutually exclusive.
 *  2. Order.liveOffer: at most one PENDING offer per order exists, checked and set under that lock.
 *  3. Accept re-checks order.status == READY and order.riderId == null under the lock before assigning.
 *  4. Capacity: checked under the per-rider lock both when OFFERING (assigned + live offers < capacity - capacity is reserved)
 *     and when ACCEPTING (assigned < capacity).
 *  Lock order is always  order -> rider  (never the reverse), so there are no deadlocks.
 */
public final class Dispatch {
    private final Ctx c;
    private final DelayQueue<Job> queue = new DelayQueue<>();
    private final ConcurrentHashMap<String, Long> pendingAt = new ConcurrentHashMap<>();
    private ExecutorService workers;
    private volatile boolean stopped;
    public Dispatch(Ctx c) { this.c = c; }

    static final class Job implements Delayed {
        final String type, ref; final long runAt;
        Job(String type, String ref, long runAt) { this.type = type; this.ref = ref; this.runAt = runAt; }
        public long getDelay(TimeUnit u) { return u.convert(runAt - Util.now(), TimeUnit.MILLISECONDS); }
        public int compareTo(Delayed o) { return Long.compare(runAt, ((Job) o).runAt); }
    }

    // ---- queue ----
    public void enqueue(String type, String ref, long delayMs) {
        long at = Util.now() + delayMs;
        String key = type + "|" + ref;
        long min = pendingAt.merge(key, at, Math::min);     // dedupe: keep only the earliest pending job per (type, ref)
        if (min == at) queue.add(new Job(type, ref, at));
    }
    public void enqueue(String type, String ref) { enqueue(type, ref, 0); }

    public void start() {
        int n = Math.max(1, c.cfg.dispatchWorkers);
        workers = Executors.newFixedThreadPool(n, r -> { Thread t = new Thread(r, "dispatch-worker"); t.setDaemon(true); return t; });
        for (int i = 0; i < n; i++) workers.submit(this::loop);
        for (Order o : c.orderMap.values()) if (o.status.equals("READY") && o.riderId == null) enqueue("DISPATCH", o.id);
    }
    public void stop() { stopped = true; if (workers != null) workers.shutdownNow(); }

    private void loop() {
        while (!stopped) {
            Job j;
            try { j = queue.poll(200, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { return; }
            if (j == null) continue;
            pendingAt.remove(j.type + "|" + j.ref, j.runAt);
            try {
                if (j.type.equals("DISPATCH")) handleDispatch(j.ref); else if (j.type.equals("OFFER_TIMEOUT")) handleTimeout(j.ref);
            } catch (Throwable t) { t.printStackTrace(); enqueue(j.type, j.ref, 1000); }
        }
    }

    // ---- load ----
    public int livePending(User r) { long now = Util.now(); int n = 0; for (Offer o : r.pending) if (o.status.equals("PENDING") && o.expiresAt > now) n++; return n; }

    private boolean batchBonus(User r, Order o) {
        for (Order a : r.assigned)
            if (Util.haversineKm(a.pLat, a.pLng, o.pLat, o.pLng) <= c.cfg.batchDetourKm && Util.haversineKm(a.dLat, a.dLng, o.dLat, o.dLng) <= c.cfg.batchDetourKm * 1.5) return true;
        return false;
    }

    private enum Kind { DONE, WAITING, OFFERED, NONE }
    private record Result(Kind kind, long until, Offer offer) {}
    private record Cand(User rider, LocationIndex.Near near, double score) {}

    /** Resolve an offer (caller holds the ORDER lock). */
    void resolveOffer(Order o, Offer of, String status) {
        if (!of.status.equals("PENDING")) return;
        of.status = status; of.resolvedAt = Util.now();
        of.rider.lock.lock();
        try { of.rider.pending.remove(of); } finally { of.rider.lock.unlock(); }
        if (o.liveOffer == of) o.liveOffer = null;
        if (status.equals("EXPIRED") || status.equals("DECLINED")) o.unansweredOffers++;
        o.event("offer_" + status.toLowerCase(), Json.map("offer_id", of.id, "rider_id", of.rider.id));
    }

    private Result dispatchOrder(String orderId) {
        Order o = c.orderMap.get(orderId);
        if (o == null) return new Result(Kind.DONE, 0, null);
        o.lock.lock();
        try {
            if (!o.status.equals("READY") || o.riderId != null) return new Result(Kind.DONE, 0, null);
            Offer live = o.liveOffer;
            if (live != null) {
                if (live.expiresAt > Util.now()) return new Result(Kind.WAITING, live.expiresAt, null);
                resolveOffer(o, live, "EXPIRED");
            }
            int attempts = o.dispatchAttempts;
            // surge-aware: keep failing to match -> widen the search radius
            double radius = Math.min(c.cfg.dispatchMaxRadiusKm, c.cfg.dispatchRadiusKm * (attempts >= 8 ? 4 : attempts >= 3 ? 2 : 1));
            List<LocationIndex.Near> near = c.index.nearby(o.pLat, o.pLng, radius, 40);
            for (boolean allowTried : new boolean[]{false, true}) {   // fresh riders first; re-offer to riders who timed out/declined only afterwards
                List<Cand> cands = new ArrayList<>();
                for (LocationIndex.Near n : near) {
                    if (!allowTried && o.tried.contains(n.id())) continue;
                    User r = c.users.get(n.id());
                    if (r == null) continue;
                    int load = r.assigned.size() + livePending(r);
                    if (load >= r.capacity) continue;
                    double score = n.km() + r.assigned.size() * c.cfg.loadPenaltyKm - (!r.assigned.isEmpty() && batchBonus(r, o) ? c.cfg.loadPenaltyKm : 0);
                    cands.add(new Cand(r, n, score));
                }
                cands.sort(Comparator.comparingDouble(Cand::score));
                for (Cand cd : cands) {
                    User r = cd.rider();
                    r.lock.lock();
                    try {
                        if (r.assigned.size() + livePending(r) >= r.capacity) continue;   // lost a capacity race: try the next rider
                        long now = Util.now();
                        Offer of = new Offer(Util.uid(), o, r, cd.near().km(), now, now + c.cfg.offerTtlMs);
                        r.pending.add(of); o.liveOffer = of; o.tried.add(r.id); c.offerMap.put(of.id, of);
                        o.event("offer_created", Json.map("offer_id", of.id, "rider_id", r.id, "distance_km", Math.round(cd.near().km() * 1000) / 1000.0));
                        return new Result(Kind.OFFERED, of.expiresAt, of);
                    } finally { r.lock.unlock(); }
                }
            }
            o.dispatchAttempts++;
            return new Result(Kind.NONE, 0, null);
        } finally { o.lock.unlock(); }
    }

    private void handleDispatch(String orderId) {
        Result r = dispatchOrder(orderId);
        switch (r.kind()) {
            case OFFERED -> enqueue("OFFER_TIMEOUT", r.offer().id, Math.max(0, r.until() - Util.now()));
            case NONE -> enqueue("DISPATCH", orderId, c.cfg.dispatchRetryMs);
            case WAITING -> enqueue("DISPATCH", orderId, Math.max(0, r.until() - Util.now()) + 5);
            default -> {}
        }
    }

    private void handleTimeout(String offerId) {
        Offer of = c.offerMap.get(offerId);
        if (of == null) return;
        Order o = of.order;
        o.lock.lock();
        try {
            if (!of.status.equals("PENDING")) return;
            if (of.expiresAt > Util.now()) { enqueue("OFFER_TIMEOUT", offerId, of.expiresAt - Util.now() + 5); return; }
            resolveOffer(o, of, "EXPIRED");
        } finally { o.lock.unlock(); }
        enqueue("DISPATCH", o.id);
    }

    // ---- rider API ----
    public List<Object> listOffers(String riderId) {
        User r = c.users.get(riderId);
        List<Object> out = new ArrayList<>();
        if (r == null) return out;
        long now = Util.now();
        List<Offer> offers = new ArrayList<>(r.pending);
        offers.sort(Comparator.comparingLong(x -> x.createdAt));
        for (Offer of : offers) {
            if (!of.status.equals("PENDING") || of.expiresAt <= now) continue;
            Order o = of.order;
            out.add(Json.map("offer_id", of.id, "order_id", o.id, "expires_at", Util.iso(of.expiresAt), "expires_in_ms", of.expiresAt - now,
                    "distance_km", Math.round(of.km * 1000) / 1000.0, "pickup", Json.map("lat", o.pLat, "lng", o.pLng),
                    "dropoff", Json.map("lat", o.dLat, "lng", o.dLng), "total", o.totalCents / 100.0));
        }
        return out;
    }

    public Map<String, Object> accept(String riderId, String offerId) {
        Offer of = c.offerMap.get(offerId);
        if (of == null) throw ApiException.notFound("Offer");
        if (!of.rider.id.equals(riderId)) throw ApiException.forbidden("This offer belongs to another rider");
        Order o = of.order;
        String problem = null; // set under the lock, thrown after unlocking
        o.lock.lock();
        try {
            if (of.status.equals("ACCEPTED")) return Json.map("order_id", o.id, "offer_id", offerId, "status", "ACCEPTED"); // idempotent retry
            if (of.status.equals("EXPIRED")) throw expired();                                                           // worker got there first
            if (!of.status.equals("PENDING")) throw ApiException.conflict("OFFER_NOT_PENDING", "Offer is " + of.status, null);
            if (of.expiresAt <= Util.now()) {
                // Accept after the 30 s window: rejected now (we don't wait for the worker); the order moves on to the next rider.
                resolveOffer(o, of, "EXPIRED");
                o.event("late_accept_rejected", Json.map("offer_id", of.id, "rider_id", riderId));
                problem = "expired";
            } else if (!o.status.equals("READY") || o.riderId != null) {
                resolveOffer(o, of, "CANCELLED");
                throw ApiException.conflict("ORDER_NOT_AVAILABLE", "Order is no longer available", null);
            } else {
                User r = of.rider;
                r.lock.lock();
                try {
                    if (r.assigned.size() >= r.capacity) { problem = "full"; }
                    else {
                        o.riderId = r.id; o.assignedAt = Util.now(); o.updatedAt = o.assignedAt;
                        r.assigned.add(o);
                        resolveOfferLocked(o, of, "ACCEPTED");
                    }
                } finally { r.lock.unlock(); }
                if (problem == null) o.event("rider_assigned", Json.map("rider_id", riderId, "offer_id", offerId));
                else resolveOffer(o, of, "CANCELLED");
            }
        } finally { o.lock.unlock(); }
        if (problem != null) {
            enqueue("DISPATCH", o.id);
            if (problem.equals("expired")) throw expired();
            throw ApiException.conflict("RIDER_AT_CAPACITY", "Rider is already carrying the maximum number of orders", null);
        }
        c.tracking.publish(o, "status");
        return Json.map("order_id", o.id, "offer_id", offerId, "status", "ACCEPTED");
    }

    /** Same as resolveOffer but the caller already holds the rider lock (ReentrantLock makes this safe anyway). */
    private void resolveOfferLocked(Order o, Offer of, String status) { resolveOffer(o, of, status); }

    private static ApiException expired() { return ApiException.conflict("OFFER_EXPIRED", "Offer expired (30s acceptance window passed); the order was re-offered", null); }

    public Map<String, Object> decline(String riderId, String offerId) {
        Offer of = c.offerMap.get(offerId);
        if (of == null) throw ApiException.notFound("Offer");
        if (!of.rider.id.equals(riderId)) throw ApiException.forbidden("This offer belongs to another rider");
        Order o = of.order;
        boolean requeue = false;
        o.lock.lock();
        try {
            if (of.status.equals("ACCEPTED")) throw ApiException.conflict("OFFER_NOT_PENDING", "Offer already accepted", null);
            if (of.status.equals("PENDING")) { resolveOffer(o, of, "DECLINED"); requeue = true; }
        } finally { o.lock.unlock(); }
        if (requeue) enqueue("DISPATCH", o.id);
        return Json.map("offer_id", offerId, "status", "DECLINED");
    }
}

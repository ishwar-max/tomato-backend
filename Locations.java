package tomato;

import java.util.*;
import java.util.concurrent.*;
import tomato.Model.User;

/**
 * Rider location ingestion (M3).
 *  - A ping is an O(1) lock-free update of the in-memory grid index (no DB/disk write per ping).
 *  - A sweeper marks riders silent for > riderOfflineMs as OFFLINE and removes them from the index, so they cannot be offered orders.
 *    The next ping brings them back ONLINE.
 */
public final class Locations {
    private final Ctx c;
    private final Util.RateLimiter limiter;
    private ScheduledExecutorService sched;
    public Locations(Ctx c) { this.c = c; this.limiter = new Util.RateLimiter(c.cfg.pingBurst, c.cfg.pingRefillPerSec); }

    public Map<String, Object> ping(String riderId, Object body) {
        Util.Validator v = new Util.Validator(body);
        Double lat = v.lat("lat", v.body.get("lat"), false), lng = v.lng("lng", v.body.get("lng"), false);
        v.done();
        if (!limiter.take(riderId)) throw new ApiException(429, "RATE_LIMITED", "Too many location pings; send at most ~1 every 0.5s", null);
        User u = c.users.get(riderId);
        if (u == null || !u.role.equals("rider")) throw ApiException.notFound("Rider");
        long now = Util.now();
        c.index.set(riderId, lat, lng, now);
        u.lat = lat; u.lng = lng; u.lastSeen = now;
        u.riderStatus = "ONLINE";
        c.tracking.onRiderPing(riderId);
        return Json.map("ok", true, "status", "ONLINE", "ts", Util.iso(now));
    }

    /** Put a rider online at a position without rate limiting (eval seeding). */
    public void seed(User u, double lat, double lng) { u.lat = lat; u.lng = lng; u.lastSeen = Util.now(); u.riderStatus = "ONLINE"; c.index.set(u.id, lat, lng, u.lastSeen); }

    public void sweep() {
        long cut = Util.now() - c.cfg.riderOfflineMs;
        for (var e : c.index.entries()) {
            if (e.getValue().ts() < cut) {
                c.index.remove(e.getKey());
                User u = c.users.get(e.getKey());
                if (u != null) u.riderStatus = "OFFLINE";
            }
        }
    }

    public Map<String, Object> describe(String riderId) {
        User u = c.users.get(riderId);
        if (u == null || !u.role.equals("rider")) throw ApiException.notFound("Rider");
        LocationIndex.Pos p = c.index.get(riderId);
        return Json.map("id", u.id, "capacity", u.capacity, "status", p != null ? "ONLINE" : "OFFLINE", "active_orders", u.assigned.size(),
                "pending_offers", c.dispatch.livePending(u),
                "location", p == null ? null : Json.map("lat", p.lat(), "lng", p.lng(), "updated_at", Util.iso(p.ts())));
    }

    public void start() {
        sched = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "offline-sweeper"); t.setDaemon(true); return t; });
        sched.scheduleAtFixedRate(() -> { try { sweep(); } catch (Exception e) { e.printStackTrace(); } }, c.cfg.offlineSweepMs, c.cfg.offlineSweepMs, TimeUnit.MILLISECONDS);
    }
    public void stop() { if (sched != null) sched.shutdownNow(); }
}

package tomato;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import tomato.Model.Order;

/** ETA calculation + realtime gateway (Server-Sent Events). In-process pub/sub keyed by order id. */
public final class Tracking {
    private final Ctx c;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Sub>> subs = new ConcurrentHashMap<>();
    private final AtomicInteger subscribers = new AtomicInteger();
    private ScheduledExecutorService sched;
    public Tracking(Ctx c) { this.c = c; }

    static final class Sub {
        final HttpExchange ex; final OutputStream os; int n; boolean closed;
        Sub(HttpExchange ex) { this.ex = ex; this.os = ex.getResponseBody(); }
        synchronized boolean raw(String s) {
            if (closed) return false;
            try { os.write(s.getBytes(StandardCharsets.UTF_8)); os.flush(); return true; } catch (IOException e) { close(); return false; }
        }
        boolean data(String json) { synchronized (this) { n++; return raw("id: " + n + "\ndata: " + json + "\n\n"); } }
        synchronized void close() { if (closed) return; closed = true; try { ex.close(); } catch (Exception ignored) {} }
    }

    public void start() {
        sched = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "tracking-timer"); t.setDaemon(true); return t; });
        sched.scheduleAtFixedRate(() -> { for (CopyOnWriteArrayList<Sub> l : subs.values()) for (Sub s : l) if (!s.raw(": keepalive\n\n")) l.remove(s); }, 15, 15, TimeUnit.SECONDS);
        // ETA also moves with the clock when the rider is stationary: refresh every 10 s
        sched.scheduleAtFixedRate(() -> { try { for (var e : subs.entrySet()) if (!e.getValue().isEmpty()) { Order o = c.orderMap.get(e.getKey()); if (o != null) publish(o, "eta"); } } catch (Exception ignored) {} }, 10, 10, TimeUnit.SECONDS);
    }
    public void stop() { if (sched != null) sched.shutdownNow(); for (var l : subs.values()) for (Sub s : l) s.close(); }

    private double travelSec(double km) { return km * c.cfg.roadFactor / c.cfg.riderSpeedKmh * 3600; }
    static boolean terminal(String s) { return s.equals("DELIVERED") || s.equals("CANCELLED"); }

    /** Seconds until delivery from the order's stage and the rider's live position. */
    public long etaSeconds(Order o, long now) {
        String st = o.status;
        if (terminal(st)) return 0;
        LocationIndex.Pos rider = o.riderId != null ? c.index.get(o.riderId) : null;
        double leg2 = travelSec(Util.haversineKm(o.pLat, o.pLng, o.dLat, o.dLng));
        double s;
        if (st.equals("PICKED_UP")) s = rider != null ? travelSec(Util.haversineKm(rider.lat(), rider.lng(), o.dLat, o.dLng)) : leg2;
        else if (st.equals("READY")) s = (rider != null ? travelSec(Util.haversineKm(rider.lat(), rider.lng(), o.pLat, o.pLng)) : 300) + 60 + leg2;
        else { double since = (now - (o.acceptedAt > 0 ? o.acceptedAt : o.createdAt)) / 1000.0; s = Math.max(60, c.cfg.prepSeconds - since) + 300 + 60 + leg2; }
        return Math.round(s);
    }

    /** Payload of every SSE message and embedded in GET /orders/:id. */
    public Map<String, Object> snapshot(Order o, String type) {
        long now = Util.now();
        LocationIndex.Pos r = o.riderId != null ? c.index.get(o.riderId) : null;
        long eta = etaSeconds(o, now);
        Map<String, Object> loc = r == null ? null : Json.map("lat", r.lat(), "lng", r.lng(), "updated_at", Util.iso(r.ts()));
        return Json.map("type", type, "order_id", o.id, "status", o.status, "rider_id", o.riderId, "rider_location", loc,
                "eta_seconds", eta, "eta_at", terminal(o.status) ? null : Util.iso(now + eta * 1000), "ts", Util.iso(now));
    }

    public void publish(Order o, String type) {
        CopyOnWriteArrayList<Sub> l = subs.get(o.id);
        if (l == null || l.isEmpty()) return;
        String json = Json.write(snapshot(o, type));
        for (Sub s : l) if (!s.data(json)) l.remove(s);
        if (type.equals("status") && terminal(o.status)) {
            Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }).schedule(() -> { for (Sub s : l) { s.close(); l.remove(s); } }, 100, TimeUnit.MILLISECONDS);
        }
    }

    /** Called for every rider ping: push the new position + refreshed ETA to the rider's active orders. */
    public void onRiderPing(String riderId) {
        if (subscribers.get() == 0) return;
        Model.User r = c.users.get(riderId);
        if (r != null) for (Order o : r.assigned) publish(o, "location");
    }

    public void stream(HttpExchange ex, Order o) throws IOException {
        var h = ex.getResponseHeaders();
        h.add("Content-Type", "text/event-stream; charset=utf-8"); h.add("Cache-Control", "no-cache, no-transform");
        h.add("Connection", "keep-alive"); h.add("X-Accel-Buffering", "no"); h.add("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, 0);   // length 0 = chunked streaming
        Sub s = new Sub(ex);
        s.raw("retry: 3000\n\n");
        CopyOnWriteArrayList<Sub> l = subs.computeIfAbsent(o.id, k -> new CopyOnWriteArrayList<>());
        l.add(s); subscribers.incrementAndGet();
        s.data(Json.write(snapshot(o, "snapshot")));
        if (terminal(o.status)) { s.close(); l.remove(s); }
    }
    public int subscriberCount() { return subs.values().stream().mapToInt(List::size).sum(); }
}

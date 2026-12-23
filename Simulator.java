package tomato;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Load simulator (G2). Creates orders over a time window and runs MOVING riders that ping every 5 s, accept offers, drive to the restaurant,
 * pick up, drive to the customer and deliver. It independently checks: no order assigned to two riders, no rider over capacity.
 *   java -cp out tomato.Simulator http://localhost:3000 [orders=200] [riders=100] [durationSec=120] [speedKmh=150]
 * The target server must run with ENABLE_EVAL=1.
 */
public final class Simulator {
    static String BASE; static final HttpClient HC = HttpClient.newBuilder().executor(Executors.newFixedThreadPool(128)).build();
    static Map<String, Object> call(String m, String path, String token, Object body, String... h) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASE + path)).method(m, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(Json.write(body))).header("content-type", "application/json");
        if (token != null) b.header("authorization", "Bearer " + token);
        for (int i = 0; i < h.length; i += 2) b.header(h[i], h[i + 1]);
        HttpResponse<String> r = HC.send(b.build(), HttpResponse.BodyHandlers.ofString());
        @SuppressWarnings("unchecked") Map<String, Object> out = r.body().isEmpty() ? new HashMap<>() : r.body().startsWith("{") ? (Map<String, Object>) Json.parse(r.body()) : new HashMap<>();
        out.put("_status", (double) r.statusCode()); return out;
    }
    static double km(double[] a, double[] b) { return Util.haversineKm(a[0], a[1], b[0], b[1]); }
    @SuppressWarnings("unchecked") static List<Map<String, Object>> L(Object o) { return (List<Map<String, Object>>) o; }
    @SuppressWarnings("unchecked") static double[] pt(Object o) { Map<String, Object> m = (Map<String, Object>) o; return new double[]{((Number) m.get("lat")).doubleValue(), ((Number) m.get("lng")).doubleValue()}; }

    public static void main(String[] a) throws Exception {
        BASE = a.length > 0 ? a[0] : "http://localhost:3000";
        int nOrders = a.length > 1 ? Integer.parseInt(a[1]) : 200, nRiders = a.length > 2 ? Integer.parseInt(a[2]) : 100, dur = a.length > 3 ? Integer.parseInt(a[3]) : 120;
        double speed = a.length > 4 ? Double.parseDouble(a[4]) : 150; int CAP = 2;
        Map<String, Object> actors = call("POST", "/api/eval/actors", null, Json.map("riders", nRiders, "restaurants", 10, "customers", 20, "near", Json.map("lat", 12.9716, "lng", 77.5946), "rider_capacity", CAP));
        if (actors.get("riders") == null) { System.err.println("eval actors failed (ENABLE_EVAL=1?) " + actors); System.exit(2); }
        AtomicInteger created = new AtomicInteger(), ready = new AtomicInteger(), accepted = new AtomicInteger(), delivered = new AtomicInteger(), errors = new AtomicInteger(), lost = new AtomicInteger();
        ConcurrentHashMap<String, String> assigned = new ConcurrentHashMap<>(); ConcurrentHashMap<String, Long> readyAt = new ConcurrentHashMap<>(); Queue<String> violations = new ConcurrentLinkedQueue<>(); List<Long> lat = Collections.synchronizedList(new ArrayList<>());
        long start = System.currentTimeMillis(), stopAt = start + (dur + 120) * 1000L;
        System.out.println("simulating " + nOrders + " orders / " + nRiders + " riders over " + dur + "s against " + BASE);

        ExecutorService pool = Executors.newCachedThreadPool(); List<Future<?>> riderFs = new ArrayList<>();
        for (Map<String, Object> r : L(actors.get("riders"))) riderFs.add(pool.submit(() -> { try {
            String tok = (String) r.get("token"), id = (String) r.get("id");
            Map<String, Object> me = call("GET", "/api/riders/" + id, tok, null); double[] pos = pt(me.get("location")); long lastPing = 0;
            Deque<Object[]> carry = new ArrayDeque<>();   // {orderId, phase, pickup, drop}
            while (System.currentTimeMillis() < stopAt && delivered.get() + errors.get() < nOrders) {
                long t0 = System.currentTimeMillis();
                if (t0 - lastPing >= 5000) { lastPing = t0; call("POST", "/api/riders/" + id + "/location", tok, Json.map("lat", pos[0], "lng", pos[1])); }
                for (Map<String, Object> of : L(call("GET", "/api/riders/" + id + "/offers", tok, null).get("offers"))) {
                    Map<String, Object> ac = call("POST", "/api/riders/" + id + "/offers/" + of.get("offer_id") + "/accept", tok, null);
                    if (((Number) ac.get("_status")).intValue() != 200) { lost.incrementAndGet(); continue; }
                    String oid = (String) of.get("order_id"); String prev = assigned.put(oid, id);
                    if (prev != null && !prev.equals(id)) violations.add("order " + oid + " accepted by " + prev + " and " + id);
                    accepted.incrementAndGet(); Long ra = readyAt.get(oid); if (ra != null) lat.add(System.currentTimeMillis() - ra);
                    carry.add(new Object[]{oid, "pickup", pt(of.get("pickup")), pt(of.get("dropoff"))});
                    if (carry.size() > CAP) violations.add("rider " + id + " carries " + carry.size() + " > " + CAP);
                }
                Object[] job = carry.peek();
                if (job != null) {
                    double[] target = job[1].equals("pickup") ? (double[]) job[2] : (double[]) job[3];
                    double d = km(pos, target), step = speed / 3600.0;
                    if (d <= step) { pos[0] = target[0]; pos[1] = target[1];
                        String s = job[1].equals("pickup") ? "PICKED_UP" : "DELIVERED";
                        if (((Number) call("POST", "/api/orders/" + job[0] + "/status", tok, Json.map("status", s)).get("_status")).intValue() != 200) errors.incrementAndGet();
                        if (s.equals("PICKED_UP")) job[1] = "drop"; else { carry.poll(); delivered.incrementAndGet(); }
                    } else { double f = step / d; pos[0] += (target[0] - pos[0]) * f; pos[1] += (target[1] - pos[1]) * f; }
                }
                Thread.sleep(Math.max(0, 1000 - (System.currentTimeMillis() - t0)));
            }
        } catch (Exception e) { e.printStackTrace(); } }));

        List<Future<?>> placers = new ArrayList<>(); List<Map<String, Object>> rs = L(actors.get("restaurants")), cs = L(actors.get("customers")); List<String> orderIds = Collections.synchronizedList(new ArrayList<>()); Map<String, String> custOf = new ConcurrentHashMap<>();
        for (int i = 0; i < nOrders; i++) {
            final int n = i; Map<String, Object> c = cs.get(i % cs.size()), r = rs.get(i % rs.size());
            placers.add(pool.submit(() -> { try {
                Map<String, Object> o = call("POST", "/api/orders", (String) c.get("token"), Json.map("restaurant_id", r.get("id"), "items", List.of(Json.map("name", "Meal", "price", 10 + n % 5, "quantity", 1 + n % 3))), "Idempotency-Key", UUID.randomUUID().toString());
                if (((Number) o.get("_status")).intValue() != 201) { errors.incrementAndGet(); return; }
                created.incrementAndGet(); String id = (String) o.get("id"); orderIds.add(id); custOf.put(id, (String) c.get("token"));
                if (((Number) call("POST", "/api/eval/mock-pay", null, Json.map("order_id", id)).get("_status")).intValue() != 200) { errors.incrementAndGet(); return; }
                Thread.sleep(500 + (long) (Math.random() * 2500));
                readyAt.put(id, System.currentTimeMillis());
                if (((Number) call("POST", "/api/orders/" + id + "/status", (String) r.get("token"), Json.map("status", "READY")).get("_status")).intValue() == 200) ready.incrementAndGet(); else errors.incrementAndGet();
            } catch (Exception e) { errors.incrementAndGet(); } }));
            Thread.sleep(dur * 1000L / nOrders);
        }
        for (Future<?> f : placers) f.get();
        System.out.println("all orders placed, waiting for deliveries...");
        while (delivered.get() + errors.get() < nOrders && System.currentTimeMillis() < stopAt) { Thread.sleep(10_000); System.out.println("created=" + created + " ready=" + ready + " accepted=" + accepted + " delivered=" + delivered + " errors=" + errors); }
        for (Future<?> f : riderFs) f.cancel(false);
        int notDelivered = 0, mismatch = 0;
        for (String id : orderIds) { Map<String, Object> g = call("GET", "/api/orders/" + id, custOf.get(id), null); if (!"DELIVERED".equals(g.get("status"))) notDelivered++; if (assigned.get(id) != null && !assigned.get(id).equals(g.get("rider_id"))) mismatch++; }
        List<Long> l = new ArrayList<>(lat); Collections.sort(l);
        System.out.println("\n=== RESULT ===\ncreated=" + created + " ready=" + ready + " accepted=" + accepted + " delivered=" + delivered + " errors=" + errors + " lateOrLostAccepts=" + lost);
        if (!l.isEmpty()) System.out.printf("ready->assigned latency p50=%.1fs p95=%.1fs max=%.1fs%n", l.get(l.size() / 2) / 1000.0, l.get((int) (l.size() * 0.95)) / 1000.0, l.get(l.size() - 1) / 1000.0);
        System.out.println("double assignments: " + (violations.stream().filter(v -> v.startsWith("order")).count() + mismatch) + "   capacity violations: " + violations.stream().filter(v -> v.contains("carries")).count() + "   not delivered: " + notDelivered);
        violations.forEach(v -> System.out.println("  VIOLATION " + v));
        System.exit(violations.isEmpty() && mismatch == 0 && notDelivered == 0 ? 0 : 1);
    }
}

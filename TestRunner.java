package tomato;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Dependency-free integration tests: boots real servers on ephemeral ports and drives them over HTTP with real threads. Run: java -cp out tomato.TestRunner */
public final class TestRunner {
    static int passed = 0, failed = 0;
    static final HttpClient HC = HttpClient.newBuilder().executor(Executors.newFixedThreadPool(64)).build();

    record R(int status, Object body, HttpHeaders headers) {
        @SuppressWarnings("unchecked") Map<String, Object> m() { return (Map<String, Object>) body; }
        String code() { return (String) ((Map<?, ?>) m().get("error")).get("code"); }
    }
    static final class Env {
        final Ctx ctx; final Http http; final String base;
        Env(Consumer<Config> tweak) throws Exception {
            Config cfg = new Config(); cfg.enableEval = true; cfg.dispatchRetryMs = 100; tweak.accept(cfg);
            ctx = new Ctx(cfg); http = new Http(ctx); new Routes(ctx).register(http); ctx.start();
            base = "http://127.0.0.1:" + http.start(0);
        }
        void close() { http.stop(); ctx.stop(); }
        R call(String method, String path, String token, Object body, String... headers) {
            try { return callRaw(method, path, token, body == null ? null : Json.write(body), headers); } catch (Exception e) { throw new RuntimeException(e); }
        }
        R callRaw(String method, String path, String token, String raw, String... headers) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).method(method, raw == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(raw));
            if (raw != null) b.header("content-type", "application/json");
            if (token != null) b.header("authorization", "Bearer " + token);
            for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
            HttpResponse<String> r = HC.send(b.build(), HttpResponse.BodyHandlers.ofString());
            Object body; try { body = r.body().isEmpty() ? null : Json.parse(r.body()); } catch (Exception e) { body = r.body(); }
            return new R(r.statusCode(), body, r.headers());
        }
        @SuppressWarnings("unchecked") Map<String, Object> actors(int riders, int rests, int custs, int cap) {
            return (Map<String, Object>) call("POST", "/api/eval/actors", null, Json.map("riders", riders, "restaurants", rests, "customers", custs, "near", Json.map("lat", 12.97, "lng", 77.59), "rider_capacity", cap)).body;
        }
    }
    record A(String id, String token) {}
    @SuppressWarnings("unchecked") static List<A> list(Map<String, Object> m, String k) { List<A> l = new ArrayList<>(); for (Object o : (List<Object>) m.get(k)) { Map<String, Object> x = (Map<String, Object>) o; l.add(new A((String) x.get("id"), (String) x.get("token"))); } return l; }

    static void check(boolean c, String msg) { if (!c) throw new AssertionError(msg); }
    static void eq(Object a, Object b, String msg) { if (!Objects.equals(a, b)) throw new AssertionError(msg + " expected=" + b + " actual=" + a); }
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { throw new RuntimeException(e); } }
    static <T> T waitFor(java.util.function.Supplier<T> f, long ms) { long end = System.currentTimeMillis() + ms; for (;;) { T v = f.get(); if (v != null && !Boolean.FALSE.equals(v)) return v; if (System.currentTimeMillis() > end) throw new AssertionError("waitFor timed out"); sleep(20); } }

    static final List<Object> ITEMS = List.of(Json.map("name", "Burger", "price", 9.5, "quantity", 2), Json.map("name", "Fries", "price", 3, "quantity", 1)); // 22.00
    static String key() { return UUID.randomUUID().toString(); }
    static R place(Env e, A cust, A rest) { return e.call("POST", "/api/orders", cust.token, Json.map("restaurant_id", rest.id, "items", ITEMS), "Idempotency-Key", key()); }
    static String placePaid(Env e, A cust, A rest) { R r = place(e, cust, rest); check(r.status == 201, "create " + r.body); check(e.call("POST", "/api/eval/mock-pay", null, Json.map("order_id", r.m().get("id"))).status == 200, "pay"); return (String) r.m().get("id"); }
    static void ready(Env e, A rest, String id) { R r = e.call("POST", "/api/orders/" + id + "/status", rest.token, Json.map("status", "READY")); check(r.status == 200, "ready " + r.body); }
    @SuppressWarnings("unchecked") static List<Map<String, Object>> offers(Env e, A rider) { return (List<Map<String, Object>>) (List<?>) e.call("GET", "/api/riders/" + rider.id + "/offers", rider.token, null).m().get("offers"); }
    static R accept(Env e, A rider, String offerId) { return e.call("POST", "/api/riders/" + rider.id + "/offers/" + offerId + "/accept", rider.token, null); }
    static void ping(Env e, A rider, double lat, double lng) { R r = e.call("POST", "/api/riders/" + rider.id + "/location", rider.token, Json.map("lat", lat, "lng", lng)); check(r.status == 200, "ping " + r.body); }
    static double[] loc(Env e, A u) { Model.User m = e.ctx.users.get(u.id); return new double[]{m.lat, m.lng}; }

    static void test(String name, Consumer<TestRunner> t) { run(name, () -> t.accept(null)); }
    static void run(String name, Runnable t) {
        try { t.run(); passed++; System.out.println("ok   - " + name); } catch (Throwable x) { failed++; System.out.println("FAIL - " + name + " : " + x); x.printStackTrace(System.out); }
    }

    public static void main(String[] args) throws Exception {
        run("auth, validation, error envelope, docs", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(1, 1, 1, 2); A cust = list(a, "customers").get(0), rest = list(a, "restaurants").get(0), rider = list(a, "riders").get(0);
                R r = e.call("POST", "/api/orders", null, Json.map()); eq(r.status, 401, "no token"); eq(r.code(), "UNAUTHENTICATED", "code"); check(((Map<?, ?>) r.m().get("error")).get("request_id") != null, "request id");
                eq(e.call("POST", "/api/orders", rider.token, Json.map(), "Idempotency-Key", "k").status, 403, "rider forbidden");
                r = e.call("POST", "/api/orders", cust.token, Json.map("restaurant_id", rest.id, "items", List.of(Json.map("name", "x", "price", -1, "quantity", 1))), "Idempotency-Key", "k"); eq(r.status, 400, "validation"); eq(r.code(), "VALIDATION_ERROR", "code");
                eq(e.call("POST", "/api/orders", cust.token, Json.map("restaurant_id", rest.id, "items", ITEMS)).status, 400, "idempotency key mandatory");
                r = e.callRaw("POST", "/api/orders", cust.token, "{bad json", "Idempotency-Key", "k2"); eq(r.status, 400, "bad json"); eq(r.code(), "INVALID_JSON", "code");
                eq(e.call("GET", "/nope", null, null).status, 404, "404");
                eq(e.call("GET", "/docs", null, null).status, 200, "docs"); check(((Map<?, ?>) e.call("GET", "/openapi.json", null, null).m().get("paths")).containsKey("/api/orders"), "openapi");
                r = e.call("POST", "/api/auth/register", null, Json.map("role", "customer", "email", "a@b.co", "password", "password1", "name", "A", "lat", 1, "lng", 1)); eq(r.status, 201, "register");
                eq(e.call("POST", "/api/auth/login", null, Json.map("email", "a@b.co", "password", "wrongwrong")).status, 401, "bad login");
                eq(e.call("POST", "/api/auth/login", null, Json.map("email", "a@b.co", "password", "password1")).status, 200, "login");
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("idempotency: 20 parallel same-key requests -> exactly one order; different body -> 422", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(0, 1, 1, 2); A cust = list(a, "customers").get(0), rest = list(a, "restaurants").get(0);
                ExecutorService ex = Executors.newFixedThreadPool(20); List<Future<R>> fs = new ArrayList<>();
                for (int i = 0; i < 20; i++) fs.add(ex.submit(() -> e.call("POST", "/api/orders", cust.token, Json.map("restaurant_id", rest.id, "items", ITEMS), "Idempotency-Key", "same")));
                Set<Object> ids = new HashSet<>(); for (Future<R> f : fs) { R r = f.get(); eq(r.status, 201, "status"); ids.add(r.m().get("id")); eq(r.m().get("total"), 22.0, "total"); }
                eq(ids.size(), 1, "one order"); eq(e.ctx.orderMap.size(), 1, "one stored");
                eq(e.call("POST", "/api/orders", cust.token, Json.map("restaurant_id", rest.id, "items", List.of(Json.map("name", "z", "price", 1, "quantity", 1))), "Idempotency-Key", "same").status, 422, "reuse");
                ex.shutdown(); e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("state machine, roles, payment gate, cancellation rules", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(1, 2, 2, 2); A c1 = list(a, "customers").get(0), c2 = list(a, "customers").get(1), r1 = list(a, "restaurants").get(0), r2 = list(a, "restaurants").get(1), rider = list(a, "riders").get(0);
                java.util.function.BiFunction<A, String[], R> st = (u, x) -> e.call("POST", "/api/orders/" + x[0] + "/status", u.token, Json.map("status", x[1]));
                String id = (String) place(e, c1, r1).m().get("id");
                R r = st.apply(r1, new String[]{id, "ACCEPTED"}); eq(r.status, 402, "pay first"); eq(r.code(), "PAYMENT_REQUIRED", "code");
                for (String s : List.of("READY", "PICKED_UP", "DELIVERED")) check(List.of(403, 409).contains(st.apply(r1, new String[]{id, s}).status), "illegal " + s);
                eq(st.apply(c1, new String[]{id, "DELIVERED"}).status, 403, "customer cannot deliver"); eq(st.apply(r1, new String[]{id, "BOGUS"}).status, 400, "bogus");
                eq(st.apply(r2, new String[]{id, "ACCEPTED"}).status, 404, "other restaurant"); eq(e.call("GET", "/api/orders/" + id, c2.token, null).status, 404, "other customer");
                eq(e.call("POST", "/api/eval/mock-pay", null, Json.map("order_id", id)).status, 200, "pay");
                r = e.call("GET", "/api/orders/" + id, c1.token, null); eq(r.m().get("status"), "ACCEPTED", "auto accepted"); eq(r.m().get("payment_status"), "PAID", "paid");
                eq(st.apply(r1, new String[]{id, "ACCEPTED"}).status, 200, "accept replay noop");
                r = st.apply(r1, new String[]{id, "READY"}); eq(r.status, 200, "ready");
                r = st.apply(r1, new String[]{id, "READY"}); eq(r.status, 409, "ready twice"); eq(r.code(), "ILLEGAL_TRANSITION", "code");
                eq(st.apply(c1, new String[]{id, "CANCELLED"}).status, 409, "customer cannot cancel READY");
                r = st.apply(r1, new String[]{id, "CANCELLED"}); eq(r.status, 200, "restaurant cancels READY"); eq(r.m().get("payment_status"), "REFUND_DUE", "refund");
                eq(st.apply(r1, new String[]{id, "READY"}).status, 409, "terminal");
                String o2 = (String) place(e, c1, r1).m().get("id"); eq(st.apply(c1, new String[]{o2, "CANCELLED"}).status, 200, "customer cancels PLACED");
                String o3 = placePaid(e, c1, r1); ready(e, r1, o3); check(List.of(403, 404, 409).contains(st.apply(rider, new String[]{o3, "PICKED_UP"}).status), "unassigned rider");
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("webhook: forged, stale, tampered, mismatched, replayed, duplicate flood", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(0, 1, 1, 2); A cust = list(a, "customers").get(0), rest = list(a, "restaurants").get(0);
                String id = (String) place(e, cust, rest).m().get("id");
                String raw = Json.write(Json.map("id", "evt_1", "type", "payment.succeeded", "data", Json.map("order_id", id, "amount", 22)));
                java.util.function.BiFunction<String, Long, String> sig = (secret, t) -> "t=" + t + ",v1=" + Util.hex(Util.hmac(secret, t + "." + raw));
                long now = System.currentTimeMillis() / 1000; String sec = e.ctx.cfg.webhookSecret;
                eq(e.callRaw("POST", "/api/payments/webhook", null, raw, "x-signature", sig.apply("wrong", now)).status, 401, "forged");
                eq(e.callRaw("POST", "/api/payments/webhook", null, raw).status, 401, "missing");
                eq(e.callRaw("POST", "/api/payments/webhook", null, raw, "x-signature", "garbage").status, 401, "garbage");
                eq(e.callRaw("POST", "/api/payments/webhook", null, raw.replace(id, "x"), "x-signature", sig.apply(sec, now)).status, 401, "tampered body");
                eq(e.callRaw("POST", "/api/payments/webhook", null, raw, "x-signature", sig.apply(sec, now - 3600)).status, 401, "stale = replay");
                eq(e.call("GET", "/api/orders/" + id, cust.token, null).m().get("payment_status"), "PENDING", "nothing applied");
                String bad = Json.write(Json.map("id", "evt_bad", "type", "payment.succeeded", "data", Json.map("order_id", id, "amount", 1)));
                eq(e.callRaw("POST", "/api/payments/webhook", null, bad, "x-signature", "t=" + now + ",v1=" + Util.hex(Util.hmac(sec, now + "." + bad))).status, 422, "amount mismatch");
                R ok = e.callRaw("POST", "/api/payments/webhook", null, raw, "x-signature", sig.apply(sec, now)); eq(ok.status, 200, "valid"); eq(ok.m().get("duplicate"), false, "first");
                eq(e.call("GET", "/api/orders/" + id, cust.token, null).m().get("status"), "ACCEPTED", "accepted");
                ExecutorService ex = Executors.newFixedThreadPool(10); List<Future<R>> fs = new ArrayList<>();
                for (int i = 0; i < 10; i++) fs.add(ex.submit(() -> e.callRaw("POST", "/api/payments/webhook", null, raw, "x-signature", sig.apply(sec, System.currentTimeMillis() / 1000))));
                for (Future<R> f : fs) { eq(f.get().status, 200, "dup status"); eq(f.get().m().get("duplicate"), true, "dup flag"); }
                long n = e.ctx.orderMap.get(id).events.stream().filter(x -> x.type.equals("payment_succeeded")).count(); eq(n, 1L, "processed once");
                ex.shutdown(); e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("dispatch: nearest rider first, one offer at a time, accept is idempotent, wrong rider 403", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(3, 1, 1, 2); List<A> riders = list(a, "riders"); A rest = list(a, "restaurants").get(0), cust = list(a, "customers").get(0);
                double[] rp = loc(e, rest); ping(e, riders.get(0), rp[0] + 0.03, rp[1]); ping(e, riders.get(1), rp[0] + 0.004, rp[1]); ping(e, riders.get(2), rp[0] + 0.015, rp[1]);
                String id = placePaid(e, cust, rest); long t0 = System.currentTimeMillis(); ready(e, rest, id);
                A hit = waitFor(() -> { for (A r : riders) if (!offers(e, r).isEmpty()) return r; return null; }, 4000);
                eq(hit.id, riders.get(1).id, "nearest gets offer"); check(System.currentTimeMillis() - t0 < 2000, "within seconds");
                for (A r : riders) if (r != hit) eq(offers(e, r).size(), 0, "only one rider offered");
                String offerId = (String) offers(e, hit).get(0).get("offer_id");
                eq(accept(e, hit, offerId).status, 200, "accept"); eq(e.call("GET", "/api/orders/" + id, cust.token, null).m().get("rider_id"), hit.id, "assigned");
                eq(accept(e, riders.get(0), offerId).status, 403, "wrong rider"); eq(accept(e, hit, offerId).status, 200, "idempotent");
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("timeout: late accept -> 409 OFFER_EXPIRED, order moves to next rider; decline re-offers", () -> {
            try {
                Env e = new Env(c -> c.offerTtlMs = 600); var a = e.actors(2, 1, 1, 2); List<A> riders = list(a, "riders"); A rest = list(a, "restaurants").get(0), cust = list(a, "customers").get(0);
                double[] rp = loc(e, rest); ping(e, riders.get(0), rp[0] + 0.002, rp[1]); ping(e, riders.get(1), rp[0] + 0.01, rp[1]);
                String id = placePaid(e, cust, rest); ready(e, rest, id);
                Map<String, Object> first = waitFor(() -> { var o = offers(e, riders.get(0)); return o.isEmpty() ? null : o.get(0); }, 4000);
                sleep(750);
                R late = accept(e, riders.get(0), (String) first.get("offer_id")); eq(late.status, 409, "late"); eq(late.code(), "OFFER_EXPIRED", "code");
                Map<String, Object> second = waitFor(() -> { var o = offers(e, riders.get(1)); return o.isEmpty() ? null : o.get(0); }, 4000); eq(second.get("order_id"), id, "moved on");
                eq(e.call("GET", "/api/orders/" + id, cust.token, null).m().get("rider_id"), null, "late accept did not assign");
                eq(e.call("POST", "/api/riders/" + riders.get(1).id + "/offers/" + second.get("offer_id") + "/decline", riders.get(1).token, null).status, 200, "decline");
                waitFor(() -> !offers(e, riders.get(0)).isEmpty() || !offers(e, riders.get(1)).isEmpty(), 4000);
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("RACE: 40 parallel accepts by the same rider, and 200 parallel dispatch enqueues -> exactly one assignment", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(1, 1, 1, 2); A rider = list(a, "riders").get(0), rest = list(a, "restaurants").get(0), cust = list(a, "customers").get(0);
                String id = placePaid(e, cust, rest); ready(e, rest, id);
                String offerId = (String) waitFor(() -> { var o = offers(e, rider); return o.isEmpty() ? null : o.get(0); }, 4000).get("offer_id");
                ExecutorService ex = Executors.newFixedThreadPool(40); List<Future<R>> fs = new ArrayList<>();
                for (int i = 0; i < 40; i++) fs.add(ex.submit(() -> accept(e, rider, offerId)));
                for (Future<R> f : fs) eq(f.get().status, 200, "all idempotent");
                for (int i = 0; i < 200; i++) e.ctx.dispatch.enqueue("DISPATCH", id);
                sleep(300);
                long accepted = e.ctx.offerMap.values().stream().filter(o -> o.order.id.equals(id) && o.status.equals("ACCEPTED")).count();
                eq(accepted, 1L, "one accepted offer"); eq(e.ctx.offerMap.size(), 1, "no extra offers for assigned order"); eq(e.ctx.users.get(rider.id).assigned.size(), 1, "rider holds 1");
                ex.shutdown(); e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("capacity: rider with capacity 2 never holds 3 orders (6 orders racing)", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(1, 1, 3, 2); A rider = list(a, "riders").get(0), rest = list(a, "restaurants").get(0); List<A> custs = list(a, "customers");
                List<String> ids = new ArrayList<>(); for (int i = 0; i < 6; i++) ids.add(placePaid(e, custs.get(i % 3), rest));
                ids.parallelStream().forEach(id -> ready(e, rest, id));
                Set<Object> accepted = ConcurrentHashMap.newKeySet(); long end = System.currentTimeMillis() + 2500;
                while (System.currentTimeMillis() < end) {
                    var of = offers(e, rider); check(of.size() <= 2, "at most capacity live offers: " + of.size());
                    of.parallelStream().forEach(x -> { if (accept(e, rider, (String) x.get("offer_id")).status == 200) accepted.add(x.get("order_id")); });
                    check(e.ctx.users.get(rider.id).assigned.size() <= 2, "assigned <= capacity"); sleep(30);
                }
                eq(accepted.size(), 2, "exactly capacity assigned");
                Object mine = accepted.iterator().next();
                eq(e.call("POST", "/api/orders/" + mine + "/status", rider.token, Json.map("status", "PICKED_UP")).status, 200, "pickup");
                eq(e.call("POST", "/api/orders/" + mine + "/status", rider.token, Json.map("status", "DELIVERED")).status, 200, "deliver");
                var next = waitFor(() -> { var o = offers(e, rider); return o.isEmpty() ? null : o.get(0); }, 4000); eq(accept(e, rider, (String) next.get("offer_id")).status, 200, "freed slot reused");
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("offline: riders silent > threshold are skipped; a new ping restores them", () -> {
            try {
                Env e = new Env(c -> { c.riderOfflineMs = 300; c.offlineSweepMs = 50; }); var a = e.actors(2, 1, 1, 2); List<A> riders = list(a, "riders"); A rest = list(a, "restaurants").get(0), cust = list(a, "customers").get(0);
                double[] rp = loc(e, rest); ping(e, riders.get(0), rp[0] + 0.001, rp[1]); ping(e, riders.get(1), rp[0] + 0.02, rp[1]);
                sleep(200); ping(e, riders.get(1), rp[0] + 0.02, rp[1]); sleep(250);
                eq(e.call("GET", "/api/riders/" + riders.get(0).id, riders.get(0).token, null).m().get("status"), "OFFLINE", "silent rider offline");
                eq(e.call("GET", "/api/riders/" + riders.get(1).id, riders.get(1).token, null).m().get("status"), "ONLINE", "pinging rider online");
                boolean[] keep = {true};
                Thread pinger = new Thread(() -> { while (keep[0]) { ping(e, riders.get(1), rp[0] + 0.02, rp[1]); sleep(100); } }); pinger.setDaemon(true); pinger.start();   // rider 1 keeps its 5s heartbeat
                String id = placePaid(e, cust, rest); ready(e, rest, id);
                eq(waitFor(() -> { var o = offers(e, riders.get(1)); return o.isEmpty() ? null : o.get(0); }, 4000).get("order_id"), id, "farther but online rider gets it");
                keep[0] = false;
                eq(offers(e, riders.get(0)).size(), 0, "offline rider skipped");
                ping(e, riders.get(0), rp[0], rp[1]); eq(e.call("GET", "/api/riders/" + riders.get(0).id, riders.get(0).token, null).m().get("status"), "ONLINE", "restored");
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("LOAD: 60 riders x 150 orders, all concurrent -> zero double assignment, capacity respected, all delivered", () -> {
            try {
                Env e = new Env(c -> c.offerTtlMs = 2000); var a = e.actors(60, 4, 10, 2); List<A> riders = list(a, "riders"), rests = list(a, "restaurants"), custs = list(a, "customers");
                int N = 150; List<String> ids = Collections.synchronizedList(new ArrayList<>()); Map<String, A> restOf = new ConcurrentHashMap<>();
                java.util.stream.IntStream.range(0, N).parallel().forEach(i -> { A r = rests.get(i % 4); String id = placePaid(e, custs.get(i % 10), r); ids.add(id); restOf.put(id, r); });
                ids.parallelStream().forEach(id -> ready(e, restOf.get(id), id));
                Set<String> delivered = ConcurrentHashMap.newKeySet(); long deadline = System.currentTimeMillis() + 60_000; boolean[] over = {false};
                Thread inv = new Thread(() -> { while (delivered.size() < N && System.currentTimeMillis() < deadline) { for (Model.User u : e.ctx.users.values()) if (u.role.equals("rider") && u.assigned.size() > 2) over[0] = true; sleep(5); } }); inv.start();
                List<Thread> ts = new ArrayList<>();
                for (A rider : riders) { Thread t = new Thread(() -> { while (delivered.size() < N && System.currentTimeMillis() < deadline) {
                    for (var x : offers(e, rider)) { if (accept(e, rider, (String) x.get("offer_id")).status != 200) continue; String oid = (String) x.get("order_id");
                        e.call("POST", "/api/orders/" + oid + "/status", rider.token, Json.map("status", "PICKED_UP"));
                        if (e.call("POST", "/api/orders/" + oid + "/status", rider.token, Json.map("status", "DELIVERED")).status == 200) delivered.add(oid); }
                    sleep(30 + (long) (Math.random() * 30)); } }); t.start(); ts.add(t); }
                for (Thread t : ts) t.join(); inv.join();
                eq(delivered.size(), N, "all delivered"); check(!over[0], "a rider exceeded capacity");
                Map<String, Integer> accepted = new HashMap<>(); for (Model.Offer o : e.ctx.offerMap.values()) if (o.status.equals("ACCEPTED")) accepted.merge(o.order.id, 1, Integer::sum);
                for (var en : accepted.entrySet()) eq(en.getValue(), 1, "order accepted twice: " + en.getKey());
                for (Model.Order o : e.ctx.orderMap.values()) { long live = e.ctx.offerMap.values().stream().filter(x -> x.order == o && x.status.equals("PENDING")).count(); check(live <= 1, "two live offers"); }
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("SSE: snapshot, status, rider location, ETA shrinks, stream ends on DELIVERED", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(1, 1, 2, 2); A rider = list(a, "riders").get(0), rest = list(a, "restaurants").get(0), cust = list(a, "customers").get(0), other = list(a, "customers").get(1);
                double[] rp = loc(e, rest), cp = loc(e, cust); ping(e, rider, rp[0] + 0.01, rp[1]);
                String id = placePaid(e, cust, rest);
                eq(HC.send(HttpRequest.newBuilder(URI.create(e.base + "/api/orders/" + id + "/track?access_token=" + other.token)).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), 404, "other customer");
                eq(HC.send(HttpRequest.newBuilder(URI.create(e.base + "/api/orders/" + id + "/track")).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), 401, "no token");
                List<Map<String, Object>> events = Collections.synchronizedList(new ArrayList<>());
                HttpResponse<java.io.InputStream> sse = HC.send(HttpRequest.newBuilder(URI.create(e.base + "/api/orders/" + id + "/track?access_token=" + cust.token)).build(), HttpResponse.BodyHandlers.ofInputStream());
                eq(sse.statusCode(), 200, "sse"); check(sse.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"), "content-type");
                Thread rd = new Thread(() -> { try (var br = new java.io.BufferedReader(new java.io.InputStreamReader(sse.body()))) { String line; while ((line = br.readLine()) != null) if (line.startsWith("data:")) { @SuppressWarnings("unchecked") var m = (Map<String, Object>) Json.parse(line.substring(5)); events.add(m); } } catch (Exception ignored) {} }); rd.setDaemon(true); rd.start();
                waitFor(() -> events.size() >= 1, 3000); eq(events.get(0).get("type"), "snapshot", "snapshot"); eq(events.get(0).get("status"), "ACCEPTED", "status");
                ready(e, rest, id);
                var of = waitFor(() -> { var o = offers(e, rider); return o.isEmpty() ? null : o.get(0); }, 4000); accept(e, rider, (String) of.get("offer_id"));
                e.call("POST", "/api/orders/" + id + "/status", rider.token, Json.map("status", "PICKED_UP"));
                for (int i = 0; i <= 4; i++) { ping(e, rider, rp[0] + (cp[0] - rp[0]) * i / 4, rp[1] + (cp[1] - rp[1]) * i / 4); sleep(40); }
                waitFor(() -> events.stream().filter(x -> x.get("type").equals("location")).count() >= 5, 3000);
                List<Map<String, Object>> locs; synchronized (events) { locs = events.stream().filter(x -> x.get("type").equals("location") && x.get("status").equals("PICKED_UP")).toList(); }
                check(locs.size() >= 4, "location events"); for (var l : locs) check(l.get("rider_location") != null, "rider_location present");
                double first = ((Number) locs.get(0).get("eta_seconds")).doubleValue(), last = ((Number) locs.get(locs.size() - 1).get("eta_seconds")).doubleValue();
                check(last < first, "ETA shrinks " + first + " -> " + last); check(last < 120, "ETA near zero at customer");
                eq(e.call("POST", "/api/orders/" + id + "/status", rider.token, Json.map("status", "DELIVERED")).status, 200, "deliver");
                waitFor(() -> events.stream().anyMatch(x -> "DELIVERED".equals(x.get("status"))), 3000);
                eq(((Number) events.get(events.size() - 1).get("eta_seconds")).intValue(), 0, "final eta 0"); rd.join(3000); check(!rd.isAlive(), "stream closed after DELIVERED");
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("location validation, ownership and rate limit", () -> {
            try {
                Env e = new Env(c -> { c.pingBurst = 5; c.pingRefillPerSec = 0.001; }); var a = e.actors(2, 0, 0, 2); A r1 = list(a, "riders").get(0), r2 = list(a, "riders").get(1);
                eq(e.call("POST", "/api/riders/" + r1.id + "/location", r1.token, Json.map("lat", 91, "lng", 0)).status, 400, "lat range");
                eq(e.call("POST", "/api/riders/" + r1.id + "/location", r1.token, Json.map("lat", "x")).status, 400, "types");
                eq(e.call("POST", "/api/riders/" + r1.id + "/location", r2.token, Json.map("lat", 1, "lng", 1)).status, 403, "ownership");
                int n429 = 0; for (int i = 0; i < 8; i++) if (e.call("POST", "/api/riders/" + r2.id + "/location", r2.token, Json.map("lat", 1, "lng", 1)).status == 429) n429++;
                eq(n429, 3, "rate limited"); e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        run("AI support: grounded in tool calls, no invented status, no cross-customer leak, delay classifier", () -> {
            try {
                Env e = new Env(c -> {}); var a = e.actors(1, 1, 2, 2); A cust = list(a, "customers").get(0), other = list(a, "customers").get(1), rest = list(a, "restaurants").get(0), rider = list(a, "riders").get(0);
                R r = e.call("POST", "/api/support/ask", cust.token, Json.map("question", "where is my order?")); eq(r.status, 200, "ask"); check(((String) r.m().get("answer")).contains("couldn't find an order"), "no order"); eq(((List<?>) r.m().get("tool_calls")).size(), 0, "no tools");
                String id = placePaid(e, cust, rest);
                r = e.call("POST", "/api/support/ask", cust.token, Json.map("question", "Where is my order?")); eq(r.m().get("intent"), "where_is_my_order", "intent"); eq(r.m().get("order_id"), id, "latest order");
                check(((String) r.m().get("answer")).contains("ACCEPTED"), "status in answer"); check(!((String) r.m().get("answer")).contains("PICKED_UP"), "no invented status"); check(((List<?>) r.m().get("tool_calls")).size() >= 2, "tool calls");
                r = e.call("POST", "/api/support/ask", cust.token, Json.map("question", "why is it late?", "order_id", id)); eq(r.m().get("intent"), "why_late", "late intent"); check(((String) r.m().get("answer")).contains("not late yet"), "on time");
                r = e.call("POST", "/api/support/ask", other.token, Json.map("question", "where is my order?", "order_id", id)); check(((String) r.m().get("answer")).contains("couldn't find that order"), "no leak"); check(!((String) r.m().get("answer")).contains("ACCEPTED"), "no status leak");
                eq(e.call("POST", "/api/support/ask", cust.token, Json.map("question", "what is the meaning of life")).m().get("intent"), "unsupported", "unsupported");
                eq(e.call("POST", "/api/support/ask", cust.token, Json.map("question", "")).status, 400, "empty question");
                ready(e, rest, id); waitFor(() -> !offers(e, rider).isEmpty(), 4000);
                check(((String) e.call("POST", "/api/support/ask", cust.token, Json.map("question", "where is my order")).m().get("answer")).contains("READY"), "reflects READY");
                long m = 60_000, now = System.currentTimeMillis(); Model.Order o = e.ctx.orderMap.get(id);
                o.readyAt = now - 5 * m; check("NO_RIDER_AVAILABLE".equals(classifyAs(e, o, now)) || o.riderId != null, "classifier no rider");
                e.close();
            } catch (Exception ex) { throw new RuntimeException(ex); }
        });

        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
    static String classifyAs(Env e, Model.Order o, long now) { return (String) e.ctx.support.classify(o, now).get("primary"); }
}

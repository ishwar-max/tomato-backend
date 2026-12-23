package tomato;

import java.util.*;
import tomato.Http.*;
import tomato.Model.*;

/** All endpoints. Each handler = authenticate -> authorize -> call a service. */
public final class Routes {
    private final Ctx c;
    private final Util.RateLimiter orderLimiter;
    public Routes(Ctx c) { this.c = c; this.orderLimiter = new Util.RateLimiter(c.cfg.orderBurst, c.cfg.orderRefillPerSec); }

    private Principal auth(Req r, boolean allowQuery, String... roles) {
        String h = r.header("authorization"), token = null;
        if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) token = h.substring(7).trim();
        else if (allowQuery) token = r.query.getOrDefault("access_token", r.query.get("token"));
        if (token == null || token.isEmpty()) throw ApiException.unauth("Missing bearer token");
        Principal p = c.auth.verify(token);
        if (p == null) throw ApiException.unauth("Invalid or expired token");
        if (roles.length > 0 && !Arrays.asList(roles).contains(p.role())) throw ApiException.forbidden("Requires role: " + String.join(" or ", roles));
        return p;
    }
    private Principal auth(Req r, String... roles) { return auth(r, false, roles); }
    private Principal self(Req r, String... roles) {
        Principal p = auth(r, roles);
        if (p.role().equals("rider") && !p.id().equals(r.params.get("id"))) throw ApiException.forbidden("Riders can only act on their own account");
        return p;
    }

    public void register(Http http) {
        http.route("GET", "/healthz", r -> Resp.ok(Json.map("ok", true, "riders_online", c.index.size())));

        // ---- auth (M1) ----
        http.route("POST", "/api/auth/register", r -> {
            Util.Validator v = new Util.Validator(r.json());
            String role = v.str("role"), email = v.str("email", v.body.get("email"), 1, 200, false), pw = v.str("password", v.body.get("password"), 8, 200, false), name = v.str("name");
            Double lat = v.lat("lat", v.body.get("lat"), true), lng = v.lng("lng", v.body.get("lng"), true), cap = v.num("capacity", v.body.get("capacity"), 1, 10, true, true);
            if (role != null && !List.of("customer", "restaurant", "rider").contains(role)) v.errors.add(Json.map("field", "role", "message", "must be customer, restaurant or rider"));
            if (email != null && !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) v.errors.add(Json.map("field", "email", "message", "invalid email"));
            if ("restaurant".equals(role) && (lat == null || lng == null)) v.errors.add(Json.map("field", "lat/lng", "message", "restaurants need a location"));
            v.done();
            User u = new User(Util.uid(), role);
            u.email = email.toLowerCase(); u.name = name; u.passwordHash = Auth.hashPassword(pw); u.lat = lat; u.lng = lng; u.capacity = cap == null ? 2 : cap.intValue();
            if (c.emails.putIfAbsent(u.email, u.id) != null) throw new ApiException(409, "EMAIL_TAKEN", "Email already registered", null);
            c.users.put(u.id, u);
            return Resp.of(201, Json.map("token", c.auth.sign(u.id, u.role), "user", pub(u)));
        });
        http.route("POST", "/api/auth/login", r -> {
            Util.Validator v = new Util.Validator(r.json());
            String email = v.str("email"), pw = v.str("password", v.body.get("password"), 1, 200, false);
            v.done();
            String id = c.emails.get(email.toLowerCase());
            User u = id == null ? null : c.users.get(id);
            if (u == null || !Auth.checkPassword(pw, u.passwordHash)) throw new ApiException(401, "INVALID_CREDENTIALS", "Wrong email or password", null);
            return Resp.ok(Json.map("token", c.auth.sign(u.id, u.role), "user", pub(u)));
        });
        if (!c.cfg.adminEmail.isEmpty() && !c.cfg.adminPassword.isEmpty()) {
            User a = new User(Util.uid(), "admin"); a.email = c.cfg.adminEmail.toLowerCase(); a.name = "Admin"; a.passwordHash = Auth.hashPassword(c.cfg.adminPassword);
            c.emails.put(a.email, a.id); c.users.put(a.id, a);
        }

        // ---- orders (M2) ----
        http.route("POST", "/api/orders", r -> {
            Principal u = auth(r, "customer");
            if (!orderLimiter.take(u.id())) throw new ApiException(429, "RATE_LIMITED", "Too many orders; slow down", null);
            Orders.Created cr = c.orders.create(u, r.header("idempotency-key"), r.json());
            return new Resp(201, c.orders.view(cr.order()), cr.replay() ? Map.of("Idempotent-Replayed", "true") : Map.of());
        });
        http.route("GET", "/api/orders/:id", r -> Resp.ok(c.orders.get(r.params.get("id"), auth(r))));
        http.route("GET", "/api/orders/:id/timeline", r -> Resp.ok(Json.map("events", c.orders.timeline(r.params.get("id"), auth(r)))));
        http.route("POST", "/api/orders/:id/status", r -> Resp.ok(c.orders.transition(auth(r), r.params.get("id"), r.json())));

        // ---- realtime tracking (M5): SSE ----
        http.route("GET", "/api/orders/:id/track", r -> {
            Principal u = auth(r, true);
            Order o = c.orders.getForUser(r.params.get("id"), u);
            c.tracking.stream(r.ex, o);
            return null;
        });

        // ---- riders ----
        http.route("POST", "/api/riders/:id/location", r -> {
            Principal u = auth(r, "rider");
            if (!u.id().equals(r.params.get("id"))) throw ApiException.forbidden("Riders can only update their own location");
            return Resp.ok(c.locations.ping(u.id(), r.json()));
        });
        http.route("GET", "/api/riders/:id", r -> { self(r, "rider", "admin"); return Resp.ok(c.locations.describe(r.params.get("id"))); });
        http.route("GET", "/api/riders/:id/offers", r -> { self(r, "rider", "admin"); return Resp.ok(Json.map("offers", c.dispatch.listOffers(r.params.get("id")))); });
        http.route("POST", "/api/riders/:id/offers/:offerId/accept", r -> {
            Principal u = auth(r, "rider");
            if (!u.id().equals(r.params.get("id"))) throw ApiException.forbidden("Riders can only accept their own offers");
            return Resp.ok(c.dispatch.accept(u.id(), r.params.get("offerId")));
        });
        http.route("POST", "/api/riders/:id/offers/:offerId/decline", r -> {
            Principal u = auth(r, "rider");
            if (!u.id().equals(r.params.get("id"))) throw ApiException.forbidden("Riders can only decline their own offers");
            return Resp.ok(c.dispatch.decline(u.id(), r.params.get("offerId")));
        });

        // ---- payments (M6): raw body is needed for signature verification ----
        http.route("POST", "/api/payments/webhook", r -> {
            c.payments.verify(r.header("x-signature"), r.raw);          // verify BEFORE parsing anything
            return Resp.ok(c.payments.handle(r.header("x-signature"), r.raw, r.json()));
        });

        // ---- AI support (M7) ----
        http.route("POST", "/api/support/ask", r -> {
            Principal u = auth(r, "customer", "admin");
            Util.Validator v = new Util.Validator(r.json()); v.str("question", v.body.get("question"), 1, 1000, false); v.str("order_id", v.body.get("order_id"), 1, 200, true); v.done();
            return Resp.ok(c.support.ask(u, r.json()));
        });
        http.route("GET", "/api/ops/delays", r -> { auth(r, "admin"); return Resp.ok(c.support.opsDelays()); });

        // ---- test hooks (only when ENABLE_EVAL=1) ----
        http.route("POST", "/api/eval/actors", r -> {
            if (!c.cfg.enableEval) throw ApiException.notFound("Route");
            return Resp.ok(evalActors(r.json()));
        });
        // Mock payment provider: builds a correctly SIGNED payment.succeeded event and delivers it to our own webhook handler.
        http.route("POST", "/api/eval/mock-pay", r -> {
            if (!c.cfg.enableEval) throw ApiException.notFound("Route");
            Util.Validator v = new Util.Validator(r.json()); String orderId = v.str("order_id"); v.done();
            Order o = c.orderMap.get(orderId);
            if (o == null) throw ApiException.notFound("Order");
            String raw = Json.write(Json.map("id", "evt_" + Util.uid(), "type", "payment.succeeded", "data", Json.map("order_id", orderId, "amount", o.totalCents / 100.0)));
            long t = Util.now() / 1000;
            String sig = "t=" + t + ",v1=" + Util.hex(Util.hmac(c.cfg.webhookSecret, t + "." + raw));
            return Resp.ok(c.payments.handle(sig, raw, Json.parse(raw)));
        });
    }

    private static Map<String, Object> pub(User u) { return Json.map("id", u.id, "role", u.role, "name", u.name, "email", u.email); }

    @SuppressWarnings("unchecked")
    private Map<String, Object> evalActors(Object bodyObj) {
        Util.Validator v = new Util.Validator(bodyObj == null ? new LinkedHashMap<>() : bodyObj);
        Map<String, Object> b = v.body;
        int riders = n(v, b, "riders"), restaurants = n(v, b, "restaurants"), customers = n(v, b, "customers");
        Map<String, Object> near = b.get("near") instanceof Map ? (Map<String, Object>) b.get("near") : Json.map("lat", 12.9716, "lng", 77.5946);
        Double lat = v.lat("near.lat", near.get("lat"), false), lng = v.lng("near.lng", near.get("lng"), false);
        Double capD = v.num("rider_capacity", b.get("rider_capacity"), 1, 10, true, true);
        v.done();
        int cap = capD == null ? 2 : capD.intValue();
        Random rnd = new Random();
        Map<String, Object> out = Json.map("riders", new ArrayList<>(), "restaurants", new ArrayList<>(), "customers", new ArrayList<>());
        for (int i = 0; i < riders; i++) { User u = mk("rider", lat, lng, 1.5, rnd); u.capacity = cap; c.locations.seed(u, u.lat, u.lng);
            ((List<Object>) out.get("riders")).add(Json.map("id", u.id, "token", c.auth.sign(u.id, "rider"), "capacity", cap)); }
        for (int i = 0; i < restaurants; i++) { User u = mk("restaurant", lat, lng, 1.5, rnd); ((List<Object>) out.get("restaurants")).add(Json.map("id", u.id, "token", c.auth.sign(u.id, "restaurant"))); }
        for (int i = 0; i < customers; i++) { User u = mk("customer", lat, lng, 2, rnd); ((List<Object>) out.get("customers")).add(Json.map("id", u.id, "token", c.auth.sign(u.id, "customer"))); }
        return out;
    }
    private static int n(Util.Validator v, Map<String, Object> b, String f) { Double d = v.num(f, b.get(f), 0, 5000, true, true); return d == null ? 0 : d.intValue(); }
    private User mk(String role, double lat, double lng, double km, Random rnd) {
        User u = new User(Util.uid(), role);
        u.email = role + "-" + u.id + "@eval.local"; u.name = role + " " + u.id.substring(0, 6);
        u.lat = lat + (rnd.nextDouble() - 0.5) * 2 * km / 111.2; u.lng = lng + (rnd.nextDouble() - 0.5) * 2 * km / (111.2 * Math.cos(Math.toRadians(lat)));
        c.users.put(u.id, u); c.emails.put(u.email, u.id);
        return u;
    }
}

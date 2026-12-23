package tomato;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import tomato.Model.*;

/** Order creation (idempotent) + the state machine (M2). */
public final class Orders {
    /** Legal edges. PICKED_UP can no longer be cancelled; DELIVERED/CANCELLED are terminal. */
    public static final Map<String, List<String>> TRANSITIONS = Map.of(
            "PLACED", List.of("ACCEPTED", "CANCELLED"), "ACCEPTED", List.of("READY", "CANCELLED"), "READY", List.of("PICKED_UP", "CANCELLED"),
            "PICKED_UP", List.of("DELIVERED"), "DELIVERED", List.of(), "CANCELLED", List.of());
    private final Ctx c;
    private final ConcurrentHashMap<String, Idem> idem = new ConcurrentHashMap<>();
    public Orders(Ctx c) { this.c = c; }

    private static final class Idem { String hash; Order order; }
    public record Created(Order order, boolean replay) {}

    // ---- views / access ----
    public Map<String, Object> view(Order o) {
        Map<String, Object> t = c.tracking.snapshot(o, "snapshot");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.id); m.put("status", o.status); m.put("total", o.totalCents / 100.0); m.put("currency", "USD");
        m.put("payment_status", o.paymentStatus); m.put("customer_id", o.customerId); m.put("restaurant_id", o.restaurantId); m.put("rider_id", o.riderId);
        m.put("items", o.items); m.put("pickup", Json.map("lat", o.pLat, "lng", o.pLng)); m.put("delivery", Json.map("lat", o.dLat, "lng", o.dLng));
        m.put("rider_location", t.get("rider_location")); m.put("eta_seconds", t.get("eta_seconds")); m.put("eta_at", t.get("eta_at"));
        m.put("created_at", Util.iso(o.createdAt)); m.put("updated_at", Util.iso(o.updatedAt));
        if (o.cancelReason != null) m.put("cancel_reason", o.cancelReason);
        return m;
    }

    private boolean canRead(Principal u, Order o) {
        return u.role().equals("admin") || (u.role().equals("customer") && o.customerId.equals(u.id())) ||
                (u.role().equals("restaurant") && o.restaurantId.equals(u.id())) || (u.role().equals("rider") && u.id().equals(o.riderId));
    }
    /** 404 (not 403) for other people's orders so ids cannot be probed. */
    public Order getForUser(String id, Principal u) {
        Order o = c.orderMap.get(id);
        if (o == null || !canRead(u, o)) throw ApiException.notFound("Order");
        return o;
    }
    public Map<String, Object> get(String id, Principal u) { return view(getForUser(id, u)); }
    public List<Object> timeline(String id, Principal u) {
        Order o = getForUser(id, u);
        List<Object> out = new ArrayList<>();
        synchronized (o.events) { for (Event e : o.events) out.add(Json.map("type", e.type, "data", e.data, "ts", Util.iso(e.ts))); }
        return out;
    }

    // ---- creation ----
    private record Parsed(String restaurantId, List<Object> items, long totalCents, double lat, double lng) {}

    @SuppressWarnings("unchecked")
    private Parsed parse(Object bodyObj, User customer) {
        Util.Validator v = new Util.Validator(bodyObj);
        Map<String, Object> b = v.body;
        String rid = v.str("restaurant_id", b.get("restaurant_id") != null ? b.get("restaurant_id") : b.get("restaurantId"), 1, 200, false);
        List<Object> items = null; long totalCents = 0;
        if (b.get("items") != null) {
            if (!(b.get("items") instanceof List<?> raw) || raw.isEmpty() || raw.size() > 100) v.errors.add(Json.map("field", "items", "message", "must be a non-empty array (max 100)"));
            else {
                items = new ArrayList<>(); int i = 0;
                for (Object it : raw) {
                    Map<String, Object> m = it instanceof Map ? (Map<String, Object>) it : Map.of();
                    Object name = m.get("name") != null ? m.get("name") : m.get("id") != null ? m.get("id") : "item";
                    Object price = m.get("price") != null ? m.get("price") : m.get("unit_price");
                    Object qty = m.get("quantity") != null ? m.get("quantity") : m.get("qty") != null ? m.get("qty") : (Object) 1.0;
                    String nm = v.str("items[" + i + "].name", name instanceof String ? name : String.valueOf(name), 1, 200, false);
                    Double p = v.num("items[" + i + "].price", price, 0, 100000, false, false);
                    Double q = v.num("items[" + i + "].quantity", qty, 1, 100, false, true);
                    if (nm != null && p != null && q != null) { items.add(Json.map("name", nm, "price", p, "quantity", q.intValue())); totalCents += Math.round(p * 100) * q.longValue(); }
                    i++;
                }
            }
        } else {
            Double total = v.num("total", b.get("total") != null ? b.get("total") : b.get("amount"), 0.01, 1e6, false, false);
            if (total != null) { totalCents = Math.round(total * 100); items = new ArrayList<>(List.of(Json.map("name", "Order", "price", total, "quantity", 1))); }
        }
        Object d = firstNonNull(b.get("delivery"), b.get("delivery_location"), b.get("delivery_address"), b.get("dropoff"), b.get("location"));
        Map<String, Object> dm = d instanceof Map ? (Map<String, Object>) d : b;
        Object lat = firstNonNull(dm.get("lat"), dm.get("latitude")), lng = firstNonNull(dm.get("lng"), dm.get("lon"), dm.get("longitude"));
        if (lat == null && lng == null) { lat = customer.lat; lng = customer.lng; }
        Double la = v.lat("delivery.lat", lat, false), lo = v.lng("delivery.lng", lng, false);
        v.done();
        return new Parsed(rid, items, totalCents, la, lo);
    }
    private static Object firstNonNull(Object... a) { for (Object x : a) if (x != null) return x; return null; }

    public Created create(Principal user, String key, Object body) {
        if (key == null || key.isEmpty() || key.length() > 200) throw ApiException.bad("Idempotency-Key header is required (max 200 chars)", List.of(Json.map("field", "Idempotency-Key", "message", "is required")));
        User customer = c.users.get(user.id());
        if (customer == null) throw ApiException.unauth("Unknown user");
        Idem e = idem.computeIfAbsent(customer.id + "\0" + key, k -> new Idem());
        synchronized (e) {   // concurrent requests with the same key serialize here; the 2nd one sees the 1st one's order
            String hash = Util.sha256Hex(Json.canonical(body == null ? Map.of() : body));
            if (e.order != null) {
                if (!e.hash.equals(hash)) throw new ApiException(422, "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was already used with a different request body", null);
                return new Created(e.order, true);
            }
            Parsed p = parse(body == null ? new LinkedHashMap<>() : body, customer);
            User rest = c.users.get(p.restaurantId());
            if (rest == null || !rest.role.equals("restaurant")) throw ApiException.bad("Unknown restaurant", List.of(Json.map("field", "restaurant_id", "message", "no such restaurant")));
            if (rest.lat == null) throw ApiException.conflict("RESTAURANT_NO_LOCATION", "Restaurant has no location configured", null);
            Order o = new Order(Util.uid(), customer.id, rest.id, p.totalCents(), p.items(), rest.lat, rest.lng, p.lat(), p.lng());
            o.event("order_placed", Json.map("total", p.totalCents() / 100.0));
            c.orderMap.put(o.id, o);
            c.lastOrderOf.put(customer.id, o.id);
            e.hash = hash; e.order = o;
            return new Created(o, false);
        }
    }

    // ---- state machine ----
    private void authorize(Principal u, Order o, String target) {
        boolean rest = u.role().equals("restaurant") && o.restaurantId.equals(u.id());
        boolean rider = u.role().equals("rider") && u.id().equals(o.riderId);
        boolean cust = u.role().equals("customer") && o.customerId.equals(u.id());
        if (u.role().equals("admin")) return;
        if (!canRead(u, o)) throw ApiException.notFound("Order");
        switch (target) {
            case "ACCEPTED", "READY" -> { if (!rest) throw ApiException.forbidden("Only the restaurant can do this"); }
            case "PICKED_UP", "DELIVERED" -> { if (!rider) throw ApiException.forbidden("Only the assigned rider can do this"); }
            case "CANCELLED" -> {
                if (cust && !(o.status.equals("PLACED") || o.status.equals("ACCEPTED"))) throw ApiException.conflict("CANCEL_NOT_ALLOWED", "Customers can only cancel before the food is ready", null);
                if (!cust && !rest) throw ApiException.forbidden("Only the customer, the restaurant or an admin can cancel");
            }
            default -> {}
        }
    }

    public Map<String, Object> transition(Principal user, String id, Object body) {
        Util.Validator v = new Util.Validator(body);
        String target = v.str("status", v.body.get("status"), 1, 50, false);
        String reason = v.str("reason", v.body.get("reason"), 1, 500, true);
        v.done();
        if (!TRANSITIONS.containsKey(target)) throw ApiException.bad("Unknown status", List.of(Json.map("field", "status", "message", "must be one of " + TRANSITIONS.keySet())));
        Order o = c.orderMap.get(id);
        if (o == null) throw ApiException.notFound("Order");
        boolean noop = false;
        o.lock.lock();
        try {
            authorize(user, o, target);
            if (target.equals("ACCEPTED") && o.status.equals("ACCEPTED")) noop = true; // payment may already have auto-accepted it
            else {
                if (!TRANSITIONS.get(o.status).contains(target))
                    throw ApiException.conflict("ILLEGAL_TRANSITION", "Cannot move order from " + o.status + " to " + target, Json.map("from", o.status, "to", target, "allowed", TRANSITIONS.get(o.status)));
                if (target.equals("ACCEPTED") && !o.paymentStatus.equals("PAID")) throw new ApiException(402, "PAYMENT_REQUIRED", "Order cannot be accepted until payment has succeeded", null);
                if (target.equals("PICKED_UP") && o.riderId == null) throw ApiException.conflict("NO_RIDER_ASSIGNED", "No rider is assigned to this order", null);
                String from = o.status; long t = Util.now();
                o.status = target; o.updatedAt = t;
                switch (target) {
                    case "ACCEPTED" -> o.acceptedAt = t; case "READY" -> o.readyAt = t; case "PICKED_UP" -> o.pickedUpAt = t;
                    case "DELIVERED" -> o.deliveredAt = t;
                    case "CANCELLED" -> { o.cancelledAt = t; o.cancelReason = reason; if (o.paymentStatus.equals("PAID")) o.paymentStatus = "REFUND_DUE"; }
                    default -> {}
                }
                if (target.equals("CANCELLED") && o.liveOffer != null) c.dispatch.resolveOffer(o, o.liveOffer, "CANCELLED"); // withdraw live offer
                if ((target.equals("DELIVERED") || target.equals("CANCELLED")) && o.riderId != null) { // free the rider's capacity (order -> rider lock order)
                    User r = c.users.get(o.riderId);
                    if (r != null) { r.lock.lock(); try { r.assigned.remove(o); } finally { r.lock.unlock(); } }
                }
                Map<String, Object> d = Json.map("by", user.role(), "by_id", user.id(), "from", from);
                if (reason != null) d.put("reason", reason);
                o.event("status_" + target.toLowerCase(), d);
            }
        } finally { o.lock.unlock(); }
        if (!noop) {
            if (target.equals("READY")) c.dispatch.enqueue("DISPATCH", o.id);   // async: the HTTP request only enqueues
            c.tracking.publish(o, "status");
        }
        return view(o);
    }

    /** Called by the verified webhook while holding o.lock. Marks PAID and moves PLACED -> ACCEPTED. */
    boolean applyPaymentLocked(Order o) {
        long t = Util.now();
        if (o.status.equals("CANCELLED")) { o.paymentStatus = "REFUND_DUE"; o.updatedAt = t; o.event("payment_after_cancel", null); return false; }
        o.paymentStatus = "PAID"; o.updatedAt = t;
        o.event("payment_succeeded", Json.map("amount", o.totalCents / 100.0));
        if (o.status.equals("PLACED")) { o.status = "ACCEPTED"; o.acceptedAt = t; o.event("status_accepted", Json.map("by", "system", "reason", "payment_succeeded")); return true; }
        return false;
    }
}

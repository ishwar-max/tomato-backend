package tomato;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.regex.Pattern;
import tomato.Model.*;

/**
 * AI support (M7). The assistant only learns about an order through TOOLS that read the real order data and enforce ownership.
 *  - With ANTHROPIC_API_KEY: Claude runs a tool-use loop over these tools (not exercised against the live API in this sandbox).
 *  - Otherwise (and as fallback): a deterministic intent router calls the SAME tools and templates the answer from their output.
 * Every call is returned in `tool_calls`, so each statement is traceable. Delay classification is rule-based on timestamps.
 */
public final class Support {
    private static final long MIN = 60_000;
    static final Map<String, String> REASONS = new LinkedHashMap<>();
    static {
        REASONS.put("PAYMENT_PENDING", "Payment has not been confirmed yet");
        REASONS.put("RESTAURANT_PREP_DELAY", "The restaurant is taking longer than usual to prepare the food");
        REASONS.put("NO_RIDER_AVAILABLE", "No rider has been assigned yet (offers are going unanswered or no rider is nearby)");
        REASONS.put("RIDER_OFFLINE", "The assigned rider has stopped sending location updates");
        REASONS.put("RIDER_PICKUP_DELAY", "The rider has been slow to collect the order from the restaurant");
        REASONS.put("TRANSIT_DELAY", "The delivery is taking longer than expected on the road");
        REASONS.put("ON_TIME", "The order is within its expected delivery window");
        REASONS.put("NONE", "The order is finished, so no delay applies");
    }
    private final Ctx c;
    public Support(Ctx c) { this.c = c; }

    /** Pure classifier: every applicable reason, most upstream first. */
    public Map<String, Object> classify(Order o, long now) {
        if (o.status.equals("DELIVERED") || o.status.equals("CANCELLED")) return Json.map("delayed", false, "primary", "NONE", "reasons", List.of(), "description", REASONS.get("NONE"));
        List<Object> reasons = new ArrayList<>();
        long age = now - o.createdAt;
        if (!o.paymentStatus.equals("PAID") && o.status.equals("PLACED") && age > 2 * MIN) add(reasons, "PAYMENT_PENDING", "waiting_minutes", age / MIN);
        if (o.status.equals("ACCEPTED") && now - (o.acceptedAt > 0 ? o.acceptedAt : o.createdAt) > c.cfg.prepSeconds * 1000L * 1.5) add(reasons, "RESTAURANT_PREP_DELAY", "minutes_since_accept", (now - o.acceptedAt) / MIN);
        if (o.status.equals("READY") && o.riderId == null && now - o.readyAt > 2 * MIN) add(reasons, "NO_RIDER_AVAILABLE", "minutes_waiting", (now - o.readyAt) / MIN);
        if (o.riderId != null && (o.status.equals("READY") || o.status.equals("PICKED_UP")) && c.index.get(o.riderId) == null) add(reasons, "RIDER_OFFLINE", "rider_id", o.riderId);
        if (o.status.equals("READY") && o.riderId != null && now - o.assignedAt > 10 * MIN) add(reasons, "RIDER_PICKUP_DELAY", "minutes_since_assigned", (now - o.assignedAt) / MIN);
        if (o.status.equals("PICKED_UP") && now - o.pickedUpAt > 30 * MIN) add(reasons, "TRANSIT_DELAY", "minutes_since_pickup", (now - o.pickedUpAt) / MIN);
        boolean late = age > c.cfg.slaSeconds * 1000;
        if (reasons.isEmpty() && !late) return Json.map("delayed", false, "primary", "ON_TIME", "reasons", List.of(), "description", REASONS.get("ON_TIME"));
        if (reasons.isEmpty()) add(reasons, "TRANSIT_DELAY", "note", "past SLA with no specific blocker found");
        String primary = (String) ((Map<?, ?>) reasons.get(0)).get("code");
        return Json.map("delayed", true, "primary", primary, "reasons", reasons, "description", REASONS.get(primary));
    }
    private static void add(List<Object> l, String code, String k, Object v) { l.add(Json.map("code", code, "description", REASONS.get(code), k, v)); }

    // ---- tools ----
    @SuppressWarnings("unchecked")
    private Map<String, Object> tool(Principal u, String name, String orderId) {
        Order o = c.orders.getForUser(orderId, u);
        switch (name) {
            case "get_order_status": return Json.map("order_id", o.id, "status", o.status, "payment_status", o.paymentStatus, "total", o.totalCents / 100.0, "placed_at", Util.iso(o.createdAt), "rider_assigned", o.riderId != null);
            case "get_live_tracking": {
                Map<String, Object> t = c.tracking.snapshot(o, "snapshot");
                LocationIndex.Pos p = o.riderId != null ? c.index.get(o.riderId) : null;
                long eta = ((Number) t.get("eta_seconds")).longValue();
                return Json.map("order_id", o.id, "status", o.status, "rider_assigned", o.riderId != null, "rider_online", p != null, "rider_location", t.get("rider_location"),
                        "seconds_since_last_rider_update", p == null ? null : (Util.now() - p.ts()) / 1000, "eta_seconds", eta, "eta_minutes", Math.round(eta / 60.0),
                        "rider_distance_to_customer_km", p == null ? null : Math.round(Util.haversineKm(p.lat(), p.lng(), o.dLat, o.dLng) * 100) / 100.0);
            }
            case "get_order_timeline": { List<Object> ev = new ArrayList<>(); for (Object e : c.orders.timeline(orderId, u)) ev.add(Json.map("type", ((Map<String, Object>) e).get("type"), "at", ((Map<String, Object>) e).get("ts"))); return Json.map("order_id", o.id, "events", ev); }
            case "classify_delay": { Map<String, Object> m = Json.map("order_id", o.id, "status", o.status); m.putAll(classify(o, Util.now())); return m; }
            default: return Json.map("error", "unknown tool " + name);
        }
    }
    private Map<String, Object> run(Principal u, List<Object> calls, String name, String orderId) {
        Map<String, Object> out;
        try { out = tool(u, name, orderId); } catch (ApiException e) { out = Json.map("error", e.code, "message", e.getMessage()); }
        calls.add(Json.map("name", name, "input", Json.map("order_id", orderId), "output", out));
        return out;
    }

    private static final Pattern LATE = Pattern.compile("\\b(late|delay|delayed|slow|taking (so |too )?long|why|still not|not here)\\b");
    private static final Pattern WHERE = Pattern.compile("\\b(where|status|track|eta|how long|when|arrive|arriving|location)\\b");
    private static final Pattern WHERE_MY = Pattern.compile("\\bwhere is my (order|food)\\b");
    private static final Map<String, String> STATUS_TEXT = Map.of(
            "PLACED", "has been placed and is waiting for payment confirmation", "ACCEPTED", "was accepted and the restaurant is preparing it",
            "READY", "is ready and waiting for a rider to collect it", "PICKED_UP", "has been picked up and is on its way to you",
            "DELIVERED", "has been delivered", "CANCELLED", "was cancelled");

    private Map<String, Object> ruleBased(Principal u, String orderId, String question, List<Object> calls) {
        String q = question.toLowerCase();
        boolean late = LATE.matcher(q).find() && !WHERE_MY.matcher(q).find(), where = WHERE.matcher(q).find();
        if (!late && !where) return Json.map("intent", "unsupported", "answer", "I can help with where your order is and why it might be late. Ask me something like \"Where is my order?\" or \"Why is it late?\".");
        String intent = late ? "why_late" : "where_is_my_order";
        Map<String, Object> st = run(u, calls, "get_order_status", orderId);
        if (st.containsKey("error")) return Json.map("intent", intent, "answer", "I couldn't find that order on your account, so I can't tell you its status.");
        Map<String, Object> tr = run(u, calls, "get_live_tracking", orderId);
        String status = (String) st.get("status");
        StringBuilder a = new StringBuilder("Your order (status: " + status + ") " + STATUS_TEXT.get(status) + ".");
        if (status.equals("PICKED_UP") || status.equals("READY")) {
            if (Boolean.TRUE.equals(tr.get("rider_assigned")) && tr.get("rider_location") != null) a.append(" Your rider is ").append(Json.write(tr.get("rider_distance_to_customer_km"))).append(" km from you (last update ").append(Json.write(tr.get("seconds_since_last_rider_update"))).append("s ago).");
            else if (Boolean.TRUE.equals(tr.get("rider_assigned"))) a.append(" Your rider has been assigned, but we have no recent location from them.");
            else a.append(" No rider has been assigned yet.");
        }
        if (!status.equals("DELIVERED") && !status.equals("CANCELLED")) { long s = ((Number) tr.get("eta_seconds")).longValue(); a.append(" Estimated arrival: ").append(s < 90 ? "under 2 minutes" : "about " + Math.round(s / 60.0) + " minutes").append("."); }
        Map<String, Object> res = Json.map("intent", intent);
        if (late) {
            Map<String, Object> d = run(u, calls, "classify_delay", orderId);
            res.put("delay", d);
            String desc = (String) d.get("description");
            if ("ON_TIME".equals(d.get("primary"))) a.append(" It is still within the expected delivery window, so it is not late yet.");
            else if (Boolean.TRUE.equals(d.get("delayed"))) a.append(" It looks delayed: ").append(Character.toLowerCase(desc.charAt(0))).append(desc.substring(1)).append(".");
            else a.append(" ").append(desc).append(".");
        }
        res.put("answer", a.toString());
        return res;
    }

    @SuppressWarnings("unchecked")
    private String claude(Principal u, String orderId, String question, List<Object> calls) throws Exception {
        String system = "You are Tomato's delivery support assistant. Answer ONLY using data returned by tools. Never guess or invent an order status, ETA, rider position or reason. If a tool returns an error or lacks the data, say you don't have it. The customer's order id is " + orderId + ". Be brief.";
        List<Object> tools = new ArrayList<>();
        for (String n : List.of("get_order_status", "get_live_tracking", "get_order_timeline", "classify_delay"))
            tools.add(Json.map("name", n, "description", "Read-only order lookup: " + n, "input_schema", Json.map("type", "object", "properties", Json.map("order_id", Json.map("type", "string")), "required", List.of("order_id"))));
        List<Object> messages = new ArrayList<>(List.of(Json.map("role", "user", "content", question)));
        HttpClient http = HttpClient.newHttpClient();
        for (int i = 0; i < 6; i++) {
            String body = Json.write(Json.map("model", c.cfg.supportModel, "max_tokens", 500, "system", system, "tools", tools, "messages", messages));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages")).header("content-type", "application/json")
                    .header("x-api-key", c.cfg.anthropicKey).header("anthropic-version", "2023-06-01").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new RuntimeException("anthropic " + r.statusCode());
            Map<String, Object> j = (Map<String, Object>) Json.parse(r.body());
            List<Object> content = (List<Object>) j.get("content");
            messages.add(Json.map("role", "assistant", "content", content));
            List<Object> results = new ArrayList<>(); StringBuilder text = new StringBuilder();
            for (Object b : content) {
                Map<String, Object> blk = (Map<String, Object>) b;
                if ("tool_use".equals(blk.get("type"))) {
                    Map<String, Object> out = run(u, calls, (String) blk.get("name"), orderId);   // order id is pinned server-side
                    results.add(Json.map("type", "tool_result", "tool_use_id", blk.get("id"), "content", Json.write(out)));
                } else if ("text".equals(blk.get("type"))) text.append(blk.get("text"));
            }
            if (results.isEmpty()) return text.toString();
            messages.add(Json.map("role", "user", "content", results));
        }
        throw new RuntimeException("tool loop limit");
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> ask(Principal u, Object bodyObj) {
        Map<String, Object> body = (Map<String, Object>) bodyObj;
        String question = ((String) body.get("question")).trim();
        String orderId = body.get("order_id") instanceof String s && !s.isEmpty() ? s : null;
        if (orderId == null && u.role().equals("customer")) orderId = c.lastOrderOf.get(u.id());   // "where is my order?" -> their latest
        List<Object> calls = new ArrayList<>();
        Map<String, Object> res;
        if (orderId == null) res = Json.map("intent", "needs_order", "answer", "I couldn't find an order to look up. Please tell me the order id.");
        else if (!c.cfg.anthropicKey.isEmpty()) {
            try { res = Json.map("intent", "llm", "answer", claude(u, orderId, question, calls)); }
            catch (Exception e) { calls.clear(); res = ruleBased(u, orderId, question, calls); res.put("note", "llm_unavailable"); }
        } else res = ruleBased(u, orderId, question, calls);
        Map<String, Object> out = Json.map("answer", res.get("answer"), "intent", res.get("intent"), "order_id", orderId, "grounded", true, "tool_calls", calls);
        if (res.get("delay") != null) out.put("delay", res.get("delay"));
        if (res.get("note") != null) out.put("note", res.get("note"));
        return out;
    }

    /** Ops view: classify every in-flight order and aggregate by reason. */
    public Map<String, Object> opsDelays() {
        Map<String, Object> by = new TreeMap<>(); List<Object> list = new ArrayList<>(); long now = Util.now();
        for (Order o : c.orderMap.values()) {
            if (o.status.equals("DELIVERED") || o.status.equals("CANCELLED")) continue;
            Map<String, Object> cl = classify(o, now);
            if (!Boolean.TRUE.equals(cl.get("delayed"))) continue;
            by.merge((String) cl.get("primary"), 1, (a, b) -> ((Integer) a) + 1);
            if (list.size() < 500) list.add(Json.map("order_id", o.id, "status", o.status, "primary", cl.get("primary")));
        }
        int n = 0; for (Object v : by.values()) n += (Integer) v;
        return Json.map("delayed_orders", n, "by_reason", by, "orders", list);
    }
}

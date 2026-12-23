package tomato;

import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import tomato.Model.Order;

/**
 * Payment webhook (M6).
 *  - Signature `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` over the RAW bytes, constant-time compare.
 *  - Forged/missing/malformed -> 401. Timestamp older than the tolerance -> 401 (replay of a captured request).
 *  - Idempotent: event id is claimed with putIfAbsent while holding the order lock, so a re-delivered event has no second effect.
 */
public final class Payments {
    private final Ctx c;
    private final ConcurrentHashMap<String, String> seen = new ConcurrentHashMap<>();
    public Payments(Ctx c) { this.c = c; }

    public void verify(String header, String raw) {
        if (header == null || header.isEmpty()) throw new ApiException(401, "INVALID_SIGNATURE", "Missing X-Signature header", null);
        String t = null, v1 = null;
        for (String part : header.split(",")) { int i = part.indexOf('='); if (i < 0) continue; String k = part.substring(0, i).trim(), val = part.substring(i + 1).trim(); if (k.equals("t")) t = val; else if (k.equals("v1")) v1 = val; }
        long ts;
        try { ts = Long.parseLong(t); } catch (Exception e) { throw new ApiException(401, "INVALID_SIGNATURE", "Malformed X-Signature header", null); }
        if (v1 == null) throw new ApiException(401, "INVALID_SIGNATURE", "Malformed X-Signature header", null);
        if (Math.abs(Util.now() / 1000.0 - ts) > c.cfg.webhookToleranceSec) throw new ApiException(401, "STALE_SIGNATURE", "Signature timestamp outside tolerance (possible replay)", null);
        byte[] want = Util.hmac(c.cfg.webhookSecret, t + "." + raw);
        byte[] got;
        try { got = new byte[v1.length() / 2]; for (int i = 0; i < got.length; i++) got[i] = (byte) Integer.parseInt(v1.substring(i * 2, i * 2 + 2), 16); } catch (Exception e) { got = new byte[0]; }
        if (!MessageDigest.isEqual(want, got)) throw new ApiException(401, "INVALID_SIGNATURE", "Signature does not match", null);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> handle(String sigHeader, String raw, Object bodyObj) {
        verify(sigHeader, raw);
        if (!(bodyObj instanceof Map<?, ?>)) throw ApiException.bad("Invalid event payload", null);
        Map<String, Object> body = (Map<String, Object>) bodyObj;
        if (!(body.get("id") instanceof String id) || !(body.get("type") instanceof String type)) throw ApiException.bad("Invalid event payload", null);
        if (!type.equals("payment.succeeded")) return Json.map("received", true, "ignored", true, "reason", "unhandled type " + type);
        if (!(body.get("data") instanceof Map<?, ?> dm) || !(((Map<String, Object>) dm).get("order_id") instanceof String orderId) || !(((Map<String, Object>) dm).get("amount") instanceof Number amount))
            throw ApiException.bad("Invalid payment.succeeded payload", List.of(Json.map("field", "data", "message", "needs order_id (string) and amount (number)")));
        Order o = c.orderMap.get(orderId);
        if (o == null) throw ApiException.notFound("Order");
        boolean duplicate = false, accepted = false;
        o.lock.lock();
        try {
            double amt = amount.doubleValue();
            // amount may be sent in currency units or minor units; either must match the order total exactly
            if (!(Math.abs(amt - o.totalCents / 100.0) < 0.005 || amt == o.totalCents))
                throw new ApiException(422, "AMOUNT_MISMATCH", "Payment amount does not match order total", Json.map("expected", o.totalCents / 100.0, "received", amt));
            if (seen.putIfAbsent(id, orderId) != null || o.paymentStatus.equals("PAID")) duplicate = true;
            else accepted = c.orders.applyPaymentLocked(o);
        } finally { o.lock.unlock(); }
        if (!duplicate) c.tracking.publish(o, "status");
        return Json.map("received", true, "duplicate", duplicate, "order_id", orderId, "status", o.status, "payment_status", o.paymentStatus);
    }
}

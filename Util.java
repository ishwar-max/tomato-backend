package tomato;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class Util {
    private Util() {}

    public static String uid() { return UUID.randomUUID().toString(); }
    public static long now() { return System.currentTimeMillis(); }
    public static String iso(long ms) { return java.time.Instant.ofEpochMilli(ms).toString(); }

    public static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }
    public static String sha256Hex(String s) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); } catch (Exception e) { throw new RuntimeException(e); }
    }
    public static byte[] hmac(String secret, String msg) {
        try { Mac m = Mac.getInstance("HmacSHA256"); m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256")); return m.doFinal(msg.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double rad = Math.PI / 180, dLat = (lat2 - lat1) * rad, dLng = (lng2 - lng1) * rad;
        double a = Math.pow(Math.sin(dLat / 2), 2) + Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.pow(Math.sin(dLng / 2), 2);
        return 2 * 6371.0088 * Math.asin(Math.sqrt(a));
    }

    /** Token bucket (bonus: rate limiting). */
    public static final class RateLimiter {
        private final double burst, refillPerSec;
        private final ConcurrentHashMap<String, double[]> buckets = new ConcurrentHashMap<>();
        public RateLimiter(double burst, double refillPerSec) { this.burst = burst; this.refillPerSec = refillPerSec; }
        public boolean take(String key) {
            double[] b = buckets.computeIfAbsent(key, k -> new double[]{burst, now()});
            synchronized (b) {
                long t = now();
                b[0] = Math.min(burst, b[0] + (t - b[1]) / 1000.0 * refillPerSec);
                b[1] = t;
                if (b[0] >= 1) { b[0] -= 1; return true; }
                return false;
            }
        }
    }

    /** Collects ALL field errors then throws one VALIDATION_ERROR. */
    public static final class Validator {
        public final List<Object> errors = new ArrayList<>();
        public final Map<String, Object> body;
        @SuppressWarnings("unchecked")
        public Validator(Object b) {
            if (!(b instanceof Map)) throw ApiException.bad("Body must be a JSON object", null);
            body = (Map<String, Object>) b;
        }
        private void err(String f, String m) { errors.add(Json.map("field", f, "message", m)); }
        public String str(String field, Object v, int min, int max, boolean optional) {
            if (v == null) { if (!optional) err(field, "is required"); return null; }
            if (!(v instanceof String s) || s.length() < min || s.length() > max) { err(field, "must be a string of " + min + "-" + max + " chars"); return null; }
            return s;
        }
        public String str(String field) { return str(field, body.get(field), 1, 200, false); }
        public Double num(String field, Object v, double min, double max, boolean optional, boolean integer) {
            if (v == null) { if (!optional) err(field, "is required"); return null; }
            if (!(v instanceof Number n) || Double.isNaN(n.doubleValue()) || n.doubleValue() < min || n.doubleValue() > max
                    || (integer && n.doubleValue() != Math.rint(n.doubleValue()))) {
                err(field, "must be a " + (integer ? "integer" : "number") + " between " + min + " and " + max); return null;
            }
            return n.doubleValue();
        }
        public Double lat(String f, Object v, boolean opt) { return num(f, v, -90, 90, opt, false); }
        public Double lng(String f, Object v, boolean opt) { return num(f, v, -180, 180, opt, false); }
        public void done() { if (!errors.isEmpty()) throw ApiException.bad("Request validation failed", errors); }
    }
}

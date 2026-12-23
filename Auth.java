package tomato;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/** HS256 JWT + PBKDF2 passwords, implemented with the JDK only. */
public final class Auth {
    public static final Set<String> ROLES = Set.of("customer", "restaurant", "rider", "admin");
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder D64 = Base64.getUrlDecoder();
    private final Config cfg;
    public Auth(Config cfg) { this.cfg = cfg; }

    public String sign(String sub, String role) {
        long now = System.currentTimeMillis() / 1000;
        String head = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String body = B64.encodeToString(Json.write(Json.map("sub", sub, "role", role, "iat", now, "exp", now + cfg.jwtTtlSeconds)).getBytes(StandardCharsets.UTF_8));
        return head + "." + body + "." + B64.encodeToString(Util.hmac(cfg.jwtSecret, head + "." + body));
    }

    /** Returns the principal or null if invalid/expired. */
    @SuppressWarnings("unchecked")
    public Model.Principal verify(String token) {
        try {
            String[] p = token.split("\\.");
            if (p.length != 3) return null;
            byte[] want = Util.hmac(cfg.jwtSecret, p[0] + "." + p[1]);
            if (!MessageDigest.isEqual(want, D64.decode(p[2]))) return null;
            Map<String, Object> hdr = (Map<String, Object>) Json.parse(new String(D64.decode(p[0]), StandardCharsets.UTF_8));
            if (!"HS256".equals(hdr.get("alg"))) return null;
            Map<String, Object> c = (Map<String, Object>) Json.parse(new String(D64.decode(p[1]), StandardCharsets.UTF_8));
            if (!(c.get("exp") instanceof Number e) || e.doubleValue() < System.currentTimeMillis() / 1000.0) return null;
            String role = (String) c.get("role");
            if (!ROLES.contains(role)) return null;
            return new Model.Principal((String) c.get("sub"), role);
        } catch (Exception e) { return null; }
    }

    public static String hashPassword(String pw) {
        byte[] salt = new byte[16]; new SecureRandom().nextBytes(salt);
        return Util.hex(salt) + ":" + Util.hex(pbkdf2(pw, salt));
    }
    public static boolean checkPassword(String pw, String stored) {
        if (stored == null) return false;
        String[] p = stored.split(":");
        byte[] salt = new byte[16];
        for (int i = 0; i < 16; i++) salt[i] = (byte) Integer.parseInt(p[0].substring(i * 2, i * 2 + 2), 16);
        return MessageDigest.isEqual(pbkdf2(pw, salt), hexToBytes(p[1]));
    }
    private static byte[] hexToBytes(String h) { byte[] b = new byte[h.length() / 2]; for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16); return b; }
    private static byte[] pbkdf2(String pw, byte[] salt) {
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(pw.toCharArray(), salt, 60_000, 256)).getEncoded(); }
        catch (Exception e) { throw new RuntimeException(e); }
    }
}

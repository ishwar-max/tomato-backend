package tomato;

/** All tunables. Every value can be overridden by an environment variable; tests override fields directly. */
public final class Config {
    public int port = envInt("PORT", 3000);
    public String jwtSecret = env("JWT_SECRET", "dev-only-change-me");
    public long jwtTtlSeconds = envInt("JWT_TTL_SECONDS", 12 * 3600);
    public String webhookSecret = env("WEBHOOK_SECRET", "whsec_aiopen_r2_test");
    public long webhookToleranceSec = envInt("WEBHOOK_TOLERANCE_SEC", 300);
    public boolean enableEval = envBool("ENABLE_EVAL", false);
    public String adminEmail = env("ADMIN_EMAIL", "");
    public String adminPassword = env("ADMIN_PASSWORD", "");

    // dispatch
    public long offerTtlMs = envInt("OFFER_TTL_MS", 30_000);
    public double dispatchRadiusKm = envInt("DISPATCH_RADIUS_KM", 5);
    public double dispatchMaxRadiusKm = envInt("DISPATCH_MAX_RADIUS_KM", 25);
    public long dispatchRetryMs = envInt("DISPATCH_RETRY_MS", 1000);
    public int dispatchWorkers = envInt("DISPATCH_WORKERS", 4);
    public double batchDetourKm = 2;
    public double loadPenaltyKm = 0.8;

    // locations
    public long riderOfflineMs = envInt("RIDER_OFFLINE_MS", 60_000);
    public long offlineSweepMs = envInt("OFFLINE_SWEEP_MS", 5_000);
    public int pingBurst = envInt("PING_BURST", 30);
    public double pingRefillPerSec = envInt("PING_REFILL_PER_SEC", 2);
    public int orderBurst = envInt("ORDER_BURST", 200);
    public double orderRefillPerSec = envInt("ORDER_REFILL_PER_SEC", 10);

    // ETA / support
    public double riderSpeedKmh = envInt("RIDER_SPEED_KMH", 22);
    public double roadFactor = 1.3;
    public int prepSeconds = envInt("PREP_SECONDS", 600);
    public long slaSeconds = envInt("SLA_SECONDS", 45 * 60);
    public String anthropicKey = env("ANTHROPIC_API_KEY", "");
    public String supportModel = env("SUPPORT_MODEL", "claude-haiku-5-5");

    static String env(String k, String d) { String v = System.getenv(k); return v == null || v.isEmpty() ? d : v; }
    static int envInt(String k, int d) { try { return Integer.parseInt(env(k, "")); } catch (NumberFormatException e) { return d; } }
    static boolean envBool(String k, boolean d) { String v = System.getenv(k); return v == null ? d : v.equals("1") || v.equalsIgnoreCase("true"); }
}

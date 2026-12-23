package tomato;

/** Entry point. Run this class from Eclipse (Run As > Java Application) or `java -cp out tomato.Main`. */
public final class Main {
    public static void main(String[] args) throws Exception {
        Config cfg = new Config();
        Ctx ctx = new Ctx(cfg);
        Http http = new Http(ctx);
        new Routes(ctx).register(http);
        ctx.start();
        int port = http.start(cfg.port);
        System.out.println("Tomato listening on :" + port + "   UI: http://localhost:" + port + "/app/   docs: /docs   eval hooks: " + (cfg.enableEval ? "ON" : "off"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { http.stop(); ctx.stop(); }));
        Thread.currentThread().join();
    }
}

package tomato;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import tomato.Model.Principal;

/** Minimal router on top of the JDK's com.sun.net.httpserver (no frameworks). One consistent error envelope. */
public final class Http {
    public static final class Req {
        public final HttpExchange ex; public final String method, path, raw;
        public final Map<String, String> query = new HashMap<>(), headers = new HashMap<>(), params = new HashMap<>();
        public final String id = Util.uid();
        private Object parsed; private boolean didParse;
        Req(HttpExchange ex, String raw) {
            this.ex = ex; this.method = ex.getRequestMethod(); this.path = ex.getRequestURI().getPath(); this.raw = raw;
            ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.get(0)));
            String q = ex.getRequestURI().getRawQuery();
            if (q != null) for (String kv : q.split("&")) { int i = kv.indexOf('='); if (i > 0) query.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8), URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8)); }
        }
        /** Parsed JSON body ({} when empty). Malformed -> 400 INVALID_JSON. */
        public Object json() {
            if (!didParse) {
                didParse = true;
                if (raw.isBlank()) parsed = new LinkedHashMap<String, Object>();
                else try { parsed = Json.parse(raw); } catch (RuntimeException e) { throw new ApiException(400, "INVALID_JSON", "Malformed JSON body", null); }
            }
            return parsed;
        }
        public String header(String k) { return headers.get(k.toLowerCase()); }
    }
    public record Resp(int status, Object body, Map<String, String> headers) {
        public static Resp ok(Object b) { return new Resp(200, b, Map.of()); }
        public static Resp of(int s, Object b) { return new Resp(s, b, Map.of()); }
    }
    public interface Handler { Resp handle(Req r) throws Exception; }
    private record Route(String method, Pattern pattern, List<String> names, Handler h) {}

    private final List<Route> routes = new ArrayList<>();
    private HttpServer server;
    private final Ctx ctx;
    public Http(Ctx ctx) { this.ctx = ctx; }

    public void route(String method, String pattern, Handler h) {
        List<String> names = new ArrayList<>();
        Matcher m = Pattern.compile(":(\\w+)").matcher(pattern);
        StringBuilder sb = new StringBuilder();
        while (m.find()) { names.add(m.group(1)); m.appendReplacement(sb, "([^/]+)"); }
        m.appendTail(sb);
        routes.add(new Route(method, Pattern.compile("^" + sb + "$"), names, h));
    }

    /** Starts the server on `port` (0 = ephemeral) and returns the bound port. */
    public int start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 1024);
        server.createContext("/", this::dispatch);
        server.setExecutor(Executors.newFixedThreadPool(64, r -> { Thread t = new Thread(r, "http"); t.setDaemon(true); return t; }));
        server.start();
        return server.getAddress().getPort();
    }
    public void stop() { if (server != null) server.stop(0); }

    private void dispatch(HttpExchange ex) throws IOException {
        Req req = null;
        try {
            String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            req = new Req(ex, raw);
            if (req.method.equals("OPTIONS")) { cors(ex); ex.sendResponseHeaders(204, -1); ex.close(); return; }
            if (req.method.equals("GET") && staticFile(req)) return;
            boolean pathMatched = false;
            for (Route r : routes) {
                Matcher m = r.pattern().matcher(req.path);
                if (!m.matches()) continue;
                pathMatched = true;
                if (!r.method().equals(req.method)) continue;
                for (int i = 0; i < r.names().size(); i++) req.params.put(r.names().get(i), URLDecoder.decode(m.group(i + 1), StandardCharsets.UTF_8));
                Resp resp = r.h().handle(req);
                if (resp != null) send(ex, resp.status(), Json.write(resp.body()), "application/json; charset=utf-8", resp.headers());
                return;     // resp == null: handler took over the exchange (SSE)
            }
            throw new ApiException(pathMatched ? 405 : 404, pathMatched ? "METHOD_NOT_ALLOWED" : "NOT_FOUND", "Route " + req.method + " " + req.path + (pathMatched ? " not allowed" : " not found"), null);
        } catch (ApiException e) {
            error(ex, req, e);
        } catch (Throwable t) {
            t.printStackTrace();
            error(ex, req, new ApiException(500, "INTERNAL", "Internal server error", null));
        }
    }

    private void error(HttpExchange ex, Req req, ApiException e) throws IOException {
        Map<String, Object> err = Json.map("code", e.code, "message", e.getMessage());
        if (e.details != null) err.put("details", e.details);
        err.put("request_id", req == null ? Util.uid() : req.id);
        try { send(ex, e.status, Json.write(Json.map("error", err)), "application/json; charset=utf-8", Map.of()); } catch (IOException ignored) {}
    }

    private static void cors(HttpExchange ex) {
        var h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*"); h.set("Access-Control-Allow-Headers", "authorization,content-type,idempotency-key,x-signature"); h.set("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
    }
    private static void send(HttpExchange ex, int status, String body, String type, Map<String, String> headers) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        cors(ex);
        ex.getResponseHeaders().set("Content-Type", type);
        headers.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        ex.close();
    }

    /** Serves the React UI from the classpath (/app/...), plus /docs and /openapi.json. */
    private boolean staticFile(Req req) throws IOException {
        String p = req.path, res = null, type = "text/html; charset=utf-8";
        if (p.equals("/")) { req.ex.getResponseHeaders().set("Location", "/app/"); req.ex.sendResponseHeaders(302, -1); req.ex.close(); return true; }
        if (p.equals("/docs")) res = "/docs.html";
        else if (p.equals("/openapi.json")) { res = "/openapi.json"; type = "application/json"; }
        else if (p.startsWith("/app")) {
            String f = p.equals("/app") || p.equals("/app/") ? "index.html" : p.substring(5);
            if (f.contains("..")) return false;
            res = "/web/" + f;
            type = f.endsWith(".js") ? "text/javascript" : f.endsWith(".css") ? "text/css" : "text/html; charset=utf-8";
        }
        if (res == null) return false;
        try (InputStream in = Http.class.getResourceAsStream(res)) {
            if (in == null) throw new ApiException(404, "NOT_FOUND", "Not found", null);
            byte[] b = in.readAllBytes();
            send(req.ex, 200, new String(b, StandardCharsets.UTF_8), type, Map.of());
        }
        return true;
    }
}

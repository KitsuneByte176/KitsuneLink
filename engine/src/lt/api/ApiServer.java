package lt.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lt.Engine;
import lt.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * Local HTTP API for the desktop window. Listens on 127.0.0.1 only.
 * Every request needs the secret token (header X-Token, or ?t= for media players),
 * and the Host header must be the loopback address (blocks DNS-rebinding from web pages).
 */
public final class ApiServer {
    private final Engine e;
    private HttpServer server;
    private int port;

    public ApiServer(Engine e) { this.e = e; }

    public void start(int port) throws IOException {
        this.port = port;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port), 64);
        server.createContext("/", this::handle);
        server.setExecutor(e.pool);
        server.start();
        Engine.log("Window API on 127.0.0.1:" + port);
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange ex) {
        try {
            String host = ex.getRequestHeaders().getFirst("Host");
            if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))) {
                sendJson(ex, 403, Json.map("error", "Forbidden"));
                return;
            }
            URI uri = ex.getRequestURI();
            Map<String, String> q = parseQuery(uri.getRawQuery());
            String tok = ex.getRequestHeaders().getFirst("X-Token");
            if (tok == null) tok = q.get("t");
            if (tok == null || !MessageDigest.isEqual(tok.getBytes(StandardCharsets.UTF_8), e.apiToken.getBytes(StandardCharsets.UTF_8))) {
                sendJson(ex, 401, Json.map("error", "Unauthorized"));
                return;
            }

            Engine.Req r = new Engine.Req();
            r.method = ex.getRequestMethod();
            r.path = uri.getPath();
            r.query = q;
            if (r.method.equals("POST")) {
                byte[] body = readLimited(ex.getRequestBody(), 1 << 20);
                if (body.length > 0) {
                    try {
                        r.body = Json.parseObject(new String(body, StandardCharsets.UTF_8));
                    } catch (IllegalArgumentException bad) {
                        sendJson(ex, 400, Json.map("error", "Bad JSON"));
                        return;
                    }
                }
            }

            String key = r.method + " " + r.path;
            Engine.RawRoute raw = e.raws.get(key);
            if (raw != null) {
                raw.handle(r, ex);
                return;
            }
            Engine.Route route = e.routes.get(key);
            if (route == null) {
                sendJson(ex, 404, Json.map("error", "No such endpoint"));
                return;
            }
            sendJson(ex, 200, route.handle(r));
        } catch (Engine.ApiError a) {
            fail(ex, a.status, a.getMessage());
        } catch (Exception x) {
            if (!(x instanceof IOException)) Engine.log("API error: " + x);
            fail(ex, 500, String.valueOf(x.getMessage()));
        } finally {
            ex.close();
        }
    }

    private void fail(HttpExchange ex, int status, String msg) {
        if (ex.getResponseCode() != -1) return; // streaming already started; nothing more we can say
        try { sendJson(ex, status, Json.map("error", msg)); } catch (IOException ignored) { }
    }

    private static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] b = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            b.write(buf, 0, n);
            if (b.size() > max) throw new IOException("Request too large");
        }
        return b.toByteArray();
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String part : raw.split("&")) {
            int i = part.indexOf('=');
            String k = i < 0 ? part : part.substring(0, i);
            String v = i < 0 ? "" : part.substring(i + 1);
            m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }
}

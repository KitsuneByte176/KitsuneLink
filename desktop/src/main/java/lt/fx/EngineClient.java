package lt.fx;

import lt.Json;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Token-authenticated client for the engine's loopback-only HTTP API. */
public final class EngineClient {
    private final int port;
    private final String token;
    private final HttpClient http;
    private final String base;

    public EngineClient(int port, String token) {
        this.port = port;
        this.token = Objects.requireNonNull(token);
        this.base = "http://127.0.0.1:" + port;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(new ProxySelector() {
                    @Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
                    @Override public void connectFailed(URI uri, SocketAddress address, IOException error) { }
                })
                .build();
    }

    public Map<String, Object> get(String endpoint) throws IOException, InterruptedException {
        return get(endpoint, Map.of());
    }

    public Map<String, Object> get(String endpoint, Map<String, ?> query) throws IOException, InterruptedException {
        String suffix = query.isEmpty() ? "" : "?" + encodeQuery(query);
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + endpoint + suffix))
                .timeout(Duration.ofSeconds(30)).header("X-Token", token).GET().build();
        return sendJson(request);
    }

    public Map<String, Object> post(String endpoint, Map<String, ?> body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + endpoint))
                .timeout(Duration.ofSeconds(30)).header("X-Token", token)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8)).build();
        return sendJson(request);
    }

    public Map<String, Object> state() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/api/state"))
                .timeout(Duration.ofSeconds(5)).header("X-Token", token).GET().build();
        return sendJson(request);
    }

    public byte[] fetchBytes(String peer, String share, String path, int limit) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(fileUrl(peer, share, path)))
                .timeout(Duration.ofSeconds(120)).header("X-Token", token)
                .header("Range", "bytes=0-" + Math.max(0, limit - 1)).GET().build();
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        checkStatus(response.statusCode(), response.body());
        byte[] bytes = response.body();
        if (bytes.length > limit) return Arrays.copyOf(bytes, limit);
        return bytes;
    }

    public void downloadTo(String peer, String share, String path, Path destination,
                           java.util.function.BiConsumer<Long, Long> progress) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(fileUrl(peer, share, path)))
                .timeout(Duration.ofSeconds(180)).header("X-Token", token).GET().build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            byte[] err;
            try (InputStream in = response.body()) { err = in.readAllBytes(); }
            checkStatus(response.statusCode(), err);
        }
        long total = response.headers().firstValueAsLong("Content-Length").orElse(0L);
        Path absolute = destination.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = absolute.resolveSibling(absolute.getFileName() + ".part");
        long done = 0;
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buffer = new byte[256 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                if (n == 0) continue;
                out.write(buffer, 0, n);
                done += n;
                if (progress != null) progress.accept(done, total);
            }
        } catch (Exception ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
        try {
            Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public String fileUrl(String peer, String share, String path) {
        return base + "/api/remote/file?" + encodeQuery(Map.of(
                "peer", peer, "share", share, "path", path, "t", token));
    }

    private Map<String, Object> sendJson(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        checkStatus(response.statusCode(), response.body());
        if (response.body().length == 0) return new LinkedHashMap<>();
        try {
            return Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException ex) {
            throw new IOException("The engine returned an invalid response.", ex);
        }
    }

    private static void checkStatus(int status, byte[] body) throws IOException {
        if (status >= 200 && status < 300) return;
        String message = "HTTP " + status;
        try {
            Map<String, Object> parsed = Json.parseObject(new String(body, StandardCharsets.UTF_8));
            Object error = parsed.get("error");
            if (error != null) message = String.valueOf(error);
        } catch (Exception ignored) {
            if (body.length > 0) message = new String(body, StandardCharsets.UTF_8);
        }
        throw new ApiException(status, message);
    }

    private static String encodeQuery(Map<String, ?> query) {
        StringJoiner joiner = new StringJoiner("&");
        query.forEach((k, v) -> joiner.add(encode(k) + "=" + encode(String.valueOf(v))));
        return joiner.toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public static final class ApiException extends IOException {
        private final int status;
        public ApiException(int status, String message) { super(message); this.status = status; }
        public int status() { return status; }
    }
}

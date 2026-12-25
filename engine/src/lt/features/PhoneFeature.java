package lt.features;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lt.Engine;
import lt.Feature;
import lt.Json;
import lt.Platform;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

/**
 * Optional phone page: a small web page served on the local network so a phone can send files and text to this PC
 * and download files the PC has put in the "to phone" folder. No app is needed on the phone.
 *
 * Off by default. The window turns it on (POST /api/phone/start) and shows a QR code holding a one-time link that
 * is valid for 10 minutes. Opening the link on the phone trades it for a session cookie (valid for 2 hours and
 * bound to the phone's address). Every other request needs that cookie, state-changing requests also need the
 * custom header X-KL (so other web pages cannot make the browser send them), and only addresses on the local
 * network (private, link-local, loopback) are served. The server stops by itself after 30 idle minutes.
 */
public final class PhoneFeature implements Feature {
    static final long PAIRING_MS = 10 * 60_000L;
    static final long SESSION_MS = 2 * 60 * 60_000L;
    static final long IDLE_STOP_MS = 30 * 60_000L;
    static final long MAX_UPLOAD = 20L << 30;
    static final int MAX_TEXT = 200_000;
    static final int MAX_SESSIONS = 8;
    private static final SecureRandom RNG = new SecureRandom();
    private static final int UPLOAD_CHUNK = 1 << 20;
    private static final long UPLOAD_TTL_MS = 24L * 60 * 60 * 1000;
    private static final class ResumableUpload {
        final String id, ip, name;
        final long size;
        final Path part;
        volatile long received, touched;
        ResumableUpload(String id, String ip, String name, long size, Path part) {
            this.id=id; this.ip=ip; this.name=name; this.size=size; this.part=part;
            this.touched=System.currentTimeMillis();
        }
    }

    private record Session(String id, String ip, long expires) {}

    private Engine e;
    private final BiConsumer<String, String> textSink;
    private HttpServer http;
    private ExecutorService httpPool;
    private int boundPort;
    private final Map<String, Long> pairing = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Semaphore uploads = new Semaphore(4);
    private final Map<String, ResumableUpload> resumableUploads = new ConcurrentHashMap<>();
    private boolean resumeRecordsLoaded;
    private volatile long lastActivity = System.currentTimeMillis();

    public PhoneFeature(BiConsumer<String, String> textSink) { this.textSink = textSink; }

    @Override public String id() { return "phone"; }
    @Override public String description() { return "Send files between a phone and this PC from a web page (off until turned on)"; }

    @Override
    public void start(Engine engine) throws Exception {
        this.e = engine;
        e.registerRoute("POST", "/api/phone/start", r -> start());
        e.registerRoute("POST", "/api/phone/stop", r -> { stopServer(); return status(); });
        e.registerRoute("GET", "/api/phone/status", r -> status());
        e.registerRoute("POST", "/api/phone/send-files", this::apiSendFiles);
        e.registerRoute("POST", "/api/phone/open-share", r -> { Files.createDirectories(shareDir()); Platform.open(shareDir()); return Json.map("ok", true); });
        e.registerRoute("POST", "/api/phone/open-uploads", r -> { Path d = uploadDir(); Files.createDirectories(d); Platform.open(d); return Json.map("ok", true); });
        e.registerRoute("POST", "/api/phone/clear-share", r -> {
            int n = 0;
            if (Files.isDirectory(shareDir())) try (DirectoryStream<Path> ds = Files.newDirectoryStream(shareDir())) {
                for (Path p : ds) if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Files.deleteIfExists(p)) n++;
            }
            return Json.map("ok", true, "removed", n);
        });
        e.registerState("phone", this::status);
        e.scheduler.scheduleWithFixedDelay(this::idleCheck, 1, 1, TimeUnit.MINUTES);
    }

    @Override public void stop() { stopServer(); }

    // ---------------------------------------------------------------- folders

    Path shareDir() { return e.cfg.home.resolve("phone-share"); }
    Path uploadDir() { return e.cfg.downloadDir().resolve("Phone"); }

    // ---------------------------------------------------------------- window API

    private synchronized Map<String, Object> status() {
        prune();
        return Json.map("running", http != null, "port", http == null ? 0 : boundPort, "sessions", sessions.size(),
                "pendingLinks", pairing.size(), "shareDir", shareDir().toString(), "uploadDir", uploadDir().toString());
    }

    private synchronized Map<String, Object> start() throws IOException {
        loadResumableUploads();
        prune();
        if (http == null) {
            int port = 45460;
            String opt = e.options.get("phone-port");
            if (opt != null) try { port = Integer.parseInt(opt); } catch (NumberFormatException ignored) { }
            try {
                http = HttpServer.create(new InetSocketAddress(port), 32);
            } catch (BindException busy) {
                throw new Engine.ApiError(409, "Port " + port + " is already in use, so the phone page could not start");
            }
            boundPort = http.getAddress().getPort();
            ThreadFactory tf = r -> { Thread t = new Thread(r, "lt-phone"); t.setDaemon(true); return t; };
            httpPool = Executors.newFixedThreadPool(8, tf);
            http.setExecutor(httpPool);
            http.createContext("/", this::handle);
            http.start();
            Engine.log("Phone page listening on port " + boundPort);
        }
        while (pairing.size() >= 5) { // keep at most five unused links
            pairing.entrySet().stream().min(Map.Entry.comparingByValue()).ifPresent(x -> pairing.remove(x.getKey()));
        }
        String token = randomHex(16);
        pairing.put(token, System.currentTimeMillis() + PAIRING_MS);
        lastActivity = System.currentTimeMillis();
        List<Object> urls = new ArrayList<>();
        for (String ip : localAddresses()) urls.add("http://" + ip + ":" + boundPort + "/?k=" + token);
        Map<String, Object> out = new LinkedHashMap<>(status());
        out.put("token", token);
        out.put("urls", urls);
        out.put("expiresInSeconds", PAIRING_MS / 1000);
        return out;
    }

    /** Test hook: the actual port the server is bound to. */
    public synchronized int port() { return http == null ? 0 : boundPort; }

    private synchronized void stopServer() {
        if (http != null) {
            http.stop(0);
            http = null;
            Engine.log("Phone page stopped");
        }
        if (httpPool != null) { httpPool.shutdownNow(); httpPool = null; }
        pairing.clear();
        sessions.clear();
    }

    private void idleCheck() {
        boolean running;
        synchronized (this) { running = http != null; }
        if (running && System.currentTimeMillis() - lastActivity > IDLE_STOP_MS) stopServer();
    }

    private Object apiSendFiles(Engine.Req r) throws IOException {
        Object raw = r.body.get("paths");
        if (!(raw instanceof List<?> list) || list.isEmpty()) throw new Engine.ApiError(400, "Choose at least one file");
        Files.createDirectories(shareDir());
        int copied = 0, skipped = 0;
        for (Object o : list) {
            Path src = Paths.get(String.valueOf(o));
            if (!Files.isRegularFile(src)) { skipped++; continue; }
            String name = PathSafe.unique(shareDir(), PathSafe.sanitize(src.getFileName().toString()));
            Files.copy(src, shareDir().resolve(name));
            copied++;
        }
        return Json.map("ok", true, "copied", copied, "skipped", skipped);
    }

    // ---------------------------------------------------------------- http

    private void prune() {
        long now = System.currentTimeMillis();
        pairing.values().removeIf(t -> t < now);
        sessions.values().removeIf(s -> s.expires < now);
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    static boolean localNetwork(InetAddress a) {
        if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()) return true;
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xFE) == 0xFC; // IPv6 unique local fc00::/7
    }

    private static List<String> localAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add(a.getHostAddress());
            }
        } catch (SocketException ignored) { }
        return out.stream().distinct().toList();
    }

    private void handle(HttpExchange ex) {
        try {
            lastActivity = System.currentTimeMillis();
            String ip = ex.getRemoteAddress().getAddress().getHostAddress();
            if (!localNetwork(ex.getRemoteAddress().getAddress())) { text(ex, 403, "Forbidden"); return; }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            var h = ex.getResponseHeaders();
            h.set("Cache-Control", "no-store");
            h.set("X-Content-Type-Options", "nosniff");
            h.set("Referrer-Policy", "no-referrer");

            if (method.equals("GET") && path.equals("/")) {
                String k = query(ex, "k");
                if (k != null) { pair(ex, k, ip); return; }
                if (session(ex, ip) == null) { text(ex, 401, "Open the link or QR code shown in KitsuneLink on your PC to connect this phone."); return; }
                page(ex);
                return;
            }
            Session s = session(ex, ip);
            if (s == null) { text(ex, 401, "This phone is not connected. Scan the code in KitsuneLink again."); return; }
            if (!method.equals("GET") && !"1".equals(ex.getRequestHeaders().getFirst("X-KL"))) { text(ex, 403, "Forbidden"); return; }

            if (method.equals("GET") && path.equals("/api/files")) { listFiles(ex); return; }
            if (method.equals("GET") && path.startsWith("/dl/")) { download(ex, path.substring(4)); return; }
            if (method.equals("POST") && path.equals("/up/init")) { initResumableUpload(ex, ip, s); return; }
            if (method.equals("GET") && path.equals("/up/status")) { resumableUploadStatus(ex, ip); return; }
            if (method.equals("POST") && path.equals("/up/chunk")) { writeUploadChunk(ex, ip); return; }
            if (method.equals("POST") && path.equals("/up/finish")) { finishResumableUpload(ex, ip); return; }
            if (method.equals("POST") && path.equals("/up")) { upload(ex, ip); return; }
            if (method.equals("POST") && path.equals("/text")) { receiveText(ex, ip); return; }
            text(ex, 404, "Not found");
        } catch (Exception err) {
            try { text(ex, 500, "Something went wrong"); } catch (Exception ignored) { }
        } finally {
            ex.close();
        }
    }

    private static String query(HttpExchange ex, String key) {
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return null;
        for (String part : raw.split("&")) {
            int i = part.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? part : part.substring(0, i), StandardCharsets.UTF_8);
            if (k.equals(key)) return URLDecoder.decode(i < 0 ? "" : part.substring(i + 1), StandardCharsets.UTF_8);
        }
        return null;
    }

    private void pair(HttpExchange ex, String token, String ip) throws IOException {
        Long expiry = pairing.remove(token); // single use, whatever happens next
        if (expiry == null || expiry < System.currentTimeMillis()) {
            text(ex, 403, "This link has expired or was already used. Choose Start phone access in KitsuneLink to get a new code.");
            return;
        }
        prune();
        if (sessions.size() >= MAX_SESSIONS) { text(ex, 503, "Too many phones are connected."); return; }
        String id = randomHex(32);
        sessions.put(id, new Session(id, ip, System.currentTimeMillis() + SESSION_MS));
        e.notifyUser("Phone connected", "A phone at " + ip + " connected to KitsuneLink.", false);
        ex.getResponseHeaders().set("Set-Cookie", "klsess=" + id + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + (SESSION_MS / 1000));
        ex.getResponseHeaders().set("Location", "/");
        ex.sendResponseHeaders(302, -1);
    }

    private Session session(HttpExchange ex, String ip) {
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        if (cookie == null) return null;
        for (String part : cookie.split(";")) {
            String p = part.trim();
            if (!p.startsWith("klsess=")) continue;
            Session s = sessions.get(p.substring(7));
            if (s != null && s.expires > System.currentTimeMillis()
                    && MessageDigest.isEqual(s.ip.getBytes(StandardCharsets.UTF_8), ip.getBytes(StandardCharsets.UTF_8))) return s;
        }
        return null;
    }

    private void listFiles(HttpExchange ex) throws IOException {
        List<Object> files = new ArrayList<>();
        if (Files.isDirectory(shareDir())) try (DirectoryStream<Path> ds = Files.newDirectoryStream(shareDir())) {
            for (Path p : ds) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || p.getFileName().toString().startsWith(".")) continue;
                files.add(Json.map("name", p.getFileName().toString(), "size", Files.size(p)));
            }
        }
        json(ex, 200, Json.map("files", files));
    }

    private void download(HttpExchange ex, String name) throws IOException {
        if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.startsWith(".") || name.indexOf('\0') >= 0) {
            text(ex, 400, "Bad file name");
            return;
        }
        Path file = shareDir().resolve(name).normalize();
        if (!file.getParent().equals(shareDir().normalize()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            text(ex, 404, "Not found");
            return;
        }
        long size = Files.size(file);
        var h = ex.getResponseHeaders();
        h.set("Content-Type", "application/octet-stream");
        h.set("Content-Disposition", "attachment; filename*=UTF-8''" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"));
        ex.sendResponseHeaders(200, size == 0 ? -1 : size);
        if (size == 0) return;
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS); OutputStream out = ex.getResponseBody()) {
            in.transferTo(out);
        }
    }


    private Path resumeIndex() { return uploadDir().resolve(".phone-resume.json"); }

    /** Restore interrupted phone uploads without trusting paths stored in the metadata file. */
    private void loadResumableUploads() throws IOException {
        synchronized (resumableUploads) {
            if (resumeRecordsLoaded) return;
            Path dir = uploadDir();
            if (Files.isSymbolicLink(dir)) throw new IOException("Phone upload directory is a symbolic link");
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) { resumeRecordsLoaded = true; return; }
            Path index = resumeIndex();
            if (Files.isSymbolicLink(index)) throw new IOException("Phone resume index is a symbolic link");
            if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) { resumeRecordsLoaded = true; return; }
            boolean changed = false;
            try {
                Map<String, Object> root = Json.parseObject(Files.readString(index, StandardCharsets.UTF_8));
                for (Object raw : Json.list(root, "uploads")) {
                    if (!(raw instanceof Map<?, ?> item)) { changed = true; continue; }
                    String id = String.valueOf(item.get("id"));
                    String ip = String.valueOf(item.get("ip"));
                    String name = String.valueOf(item.get("name"));
                    long size = item.get("size") instanceof Number n ? n.longValue() : -1;
                    long received = item.get("received") instanceof Number n ? n.longValue() : -1;
                    long touched = item.get("touched") instanceof Number n ? n.longValue() : 0;
                    if (!id.matches("[a-f0-9]{48}") || ip.isBlank() || ip.length() > 64 || name.isBlank()
                            || name.length() > 1024 || size < 0 || size > MAX_UPLOAD
                            || received < 0 || received > size || touched < System.currentTimeMillis() - UPLOAD_TTL_MS
                            || resumableUploads.size() >= 32) { changed = true; continue; }
                    Path part = dir.resolve(".phone-resume-" + id + ".part");
                    if (Files.isSymbolicLink(part) || !Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS)) {
                        changed = true; continue;
                    }
                    long actual = Files.size(part);
                    long recovered = Math.min(received, Math.min(size, actual));
                    if (actual != recovered) {
                        try (var channel = java.nio.channels.FileChannel.open(part, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                            channel.truncate(recovered);
                        }
                        changed = true;
                    }
                    ResumableUpload upload = new ResumableUpload(id, ip, name, size, part);
                    upload.received = recovered;
                    upload.touched = touched;
                    resumableUploads.put(id, upload);
                    if (recovered != received) changed = true;
                }
            } catch (RuntimeException malformed) {
                Path backup = index.resolveSibling(".phone-resume-corrupt-" + System.currentTimeMillis() + ".bak");
                Files.copy(index, backup, StandardCopyOption.COPY_ATTRIBUTES);
                Engine.log("Phone resume metadata was invalid; preserved a backup: " + malformed.getMessage());
                resumableUploads.clear();
                changed = true;
            }
            if (changed) persistResumableUploads();
            resumeRecordsLoaded = true;
        }
    }

    /** Atomically persist only opaque IDs and validated metadata; part paths are always reconstructed. */
    private void persistResumableUploads() throws IOException {
        synchronized (resumableUploads) {
            Path dir = uploadDir();
            if (Files.isSymbolicLink(dir)) throw new IOException("Phone upload directory is a symbolic link");
            Files.createDirectories(dir);
            Path index = resumeIndex();
            if (Files.isSymbolicLink(index)) throw new IOException("Phone resume index is a symbolic link");
            List<Object> entries = new ArrayList<>();
            for (ResumableUpload u : resumableUploads.values()) {
                entries.add(Json.map("id", u.id, "ip", u.ip, "name", u.name, "size", u.size,
                        "received", u.received, "touched", u.touched));
            }
            Path temporary = Files.createTempFile(dir, ".phone-resume-index-", ".tmp");
            try {
                Files.writeString(temporary, Json.write(Json.map("uploads", entries)), StandardCharsets.UTF_8,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                try { Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
                catch (UnsupportedOperationException ignored) { }
                try { Files.move(temporary, index, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, index, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            try { Files.setPosixFilePermissions(index, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) { }
        }
    }

    private void initResumableUpload(HttpExchange ex, String ip, Session session) throws IOException {
        String name = query(ex, "name");
        String rawSize = query(ex, "size");
        String resumeId = query(ex, "resume");
        long size;
        try { size = Long.parseLong(rawSize == null ? "" : rawSize); }
        catch (NumberFormatException bad) { json(ex, 400, Json.map("ok", false, "error", "Invalid file size")); return; }
        if (name == null || name.isBlank() || name.length() > 1024 || size < 0 || size > MAX_UPLOAD) {
            json(ex, 400, Json.map("ok", false, "error", "Invalid file name or size")); return;
        }
        Path dir = uploadDir();
        if (Files.isSymbolicLink(dir)) { json(ex, 500, Json.map("ok", false, "error", "The receive folder is not safe to use")); return; }
        Files.createDirectories(dir);
        synchronized (resumableUploads) {
            pruneResumableUploads();
            ResumableUpload existing = resumeId == null ? null : resumableUploads.get(resumeId);
            if (existing != null) {
                if (!existing.ip.equals(ip) || !existing.name.equals(name) || existing.size != size) {
                    json(ex, 409, Json.map("ok", false, "error", "That resume record does not match this file")); return;
                }
                existing.touched = System.currentTimeMillis();
                persistResumableUploads();
                json(ex, 200, Json.map("ok", true, "uploadId", existing.id, "offset", existing.received, "chunkSize", UPLOAD_CHUNK));
                return;
            }
            if (Files.getFileStore(dir).getUsableSpace() < size + (100L << 20)) {
                json(ex, 507, Json.map("ok", false, "error", "Not enough free space on the PC")); return;
            }
            if (resumableUploads.size() >= 32) {
                json(ex, 503, Json.map("ok", false, "error", "Too many paused phone uploads; finish or retry one first")); return;
            }
            String id = randomHex(24);
            Path part = dir.resolve(".phone-resume-" + id + ".part");
            Files.createFile(part);
            ResumableUpload upload = new ResumableUpload(id, ip, name, size, part);
            resumableUploads.put(id, upload);
            persistResumableUploads();
            json(ex, 200, Json.map("ok", true, "uploadId", id, "offset", 0, "chunkSize", UPLOAD_CHUNK));
        }
    }

    private void resumableUploadStatus(HttpExchange ex, String ip) throws IOException {
        String id = query(ex, "id");
        ResumableUpload u = id == null ? null : resumableUploads.get(id);
        if (u == null || !u.ip.equals(ip) || expireIfStale(u)) { json(ex, 404, Json.map("ok", false, "error", "Resume record not found")); return; }
        synchronized (u) {
            u.touched = System.currentTimeMillis();
            persistResumableUploads();
            json(ex, 200, Json.map("ok", true, "offset", u.received, "size", u.size, "name", u.name));
        }
    }

    private void writeUploadChunk(HttpExchange ex, String ip) throws IOException {
        String id = query(ex, "id");
        long offset;
        try { offset = Long.parseLong(query(ex, "offset")); }
        catch (Exception bad) { json(ex, 400, Json.map("ok", false, "error", "Invalid upload offset")); return; }
        ResumableUpload u = id == null ? null : resumableUploads.get(id);
        if (u == null || !u.ip.equals(ip) || expireIfStale(u)) { json(ex, 404, Json.map("ok", false, "error", "Resume record not found")); return; }
        String cl = ex.getRequestHeaders().getFirst("Content-Length");
        long declared = -1;
        if (cl != null) try { declared = Long.parseLong(cl); } catch (NumberFormatException ignored) { }
        if (declared < 0 || declared > UPLOAD_CHUNK || offset < 0) {
            json(ex, 413, Json.map("ok", false, "error", "Invalid chunk size")); return;
        }
        byte[] data;
        try (InputStream in = ex.getRequestBody()) { data = in.readNBytes(UPLOAD_CHUNK + 1); }
        if (data.length != declared || data.length == 0 || data.length > UPLOAD_CHUNK) {
            json(ex, 400, Json.map("ok", false, "error", "Incomplete or oversized chunk")); return;
        }
        synchronized (u) {
            if (offset != u.received) {
                json(ex, 409, Json.map("ok", false, "error", "Offset mismatch", "offset", u.received)); return;
            }
            if (u.received > u.size - data.length) {
                json(ex, 413, Json.map("ok", false, "error", "Chunk exceeds declared file size")); return;
            }
            if (Files.isSymbolicLink(u.part)) { json(ex, 500, Json.map("ok", false, "error", "Upload temporary file is unsafe")); return; }
            try (OutputStream out = Files.newOutputStream(u.part, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                out.write(data);
            }
            u.received += data.length;
            u.touched = System.currentTimeMillis();
            lastActivity = u.touched;
            persistResumableUploads();
            json(ex, 200, Json.map("ok", true, "offset", u.received));
        }
    }

    private void finishResumableUpload(HttpExchange ex, String ip) throws IOException {
        String id = query(ex, "id");
        ResumableUpload u = id == null ? null : resumableUploads.get(id);
        if (u == null || !u.ip.equals(ip) || expireIfStale(u)) { json(ex, 404, Json.map("ok", false, "error", "Resume record not found")); return; }
        synchronized (u) {
            if (u.received != u.size || Files.size(u.part) != u.size) {
                json(ex, 409, Json.map("ok", false, "error", "Upload is incomplete", "offset", u.received)); return;
            }
            Path dir = uploadDir();
            String finalName = null;
            for (int attempt=0; attempt<5 && finalName==null; attempt++) {
                String candidate = PathSafe.unique(dir, PathSafe.sanitize(u.name));
                try { Files.move(u.part, dir.resolve(candidate), StandardCopyOption.ATOMIC_MOVE); finalName=candidate; }
                catch (FileAlreadyExistsException raced) { }
                catch (AtomicMoveNotSupportedException unsupported) {
                    if (Files.exists(dir.resolve(candidate))) continue;
                    Files.move(u.part, dir.resolve(candidate)); finalName=candidate;
                }
            }
            if (finalName == null) { json(ex, 500, Json.map("ok", false, "error", "Could not safely name the received file")); return; }
            resumableUploads.remove(u.id, u);
            persistResumableUploads();
            long now=System.currentTimeMillis();
            e.history.add(Json.map("id", "phone-" + randomHex(4), "direction", "receive", "peerId", "phone", "peerName", "Phone (" + ip + ")",
                    "label", finalName, "status", "done", "error", "", "files", 1, "filesDone", 1, "total", u.size, "done", u.size,
                    "created", now, "finished", now, "encrypted", false, "savedTo", dir.toString()));
            e.notifyUser("Received from phone", finalName, false);
            json(ex, 200, Json.map("ok", true, "name", finalName, "size", u.size));
        }
    }

    private boolean expireIfStale(ResumableUpload u) {
        synchronized (u) {
            if (u.touched >= System.currentTimeMillis() - UPLOAD_TTL_MS) return false;
            if (resumableUploads.remove(u.id, u)) {
                try { Files.deleteIfExists(u.part); } catch (IOException ignored) { }
                try { persistResumableUploads(); } catch (IOException failed) { Engine.log("Could not persist phone resume cleanup: " + failed); }
            }
            return true;
        }
    }

    private void pruneResumableUploads() {
        long cutoff=System.currentTimeMillis()-UPLOAD_TTL_MS;
        boolean changed = false;
        for (ResumableUpload u : resumableUploads.values()) {
            if (u.touched < cutoff && resumableUploads.remove(u.id, u)) {
                try { Files.deleteIfExists(u.part); } catch (IOException ignored) { }
                changed = true;
            }
        }
        if (changed) try { persistResumableUploads(); }
        catch (IOException failed) { Engine.log("Could not persist phone resume cleanup: " + failed); }
    }

    private void upload(HttpExchange ex, String ip) throws IOException {
        String requested = query(ex, "name");
        if (requested == null || requested.isBlank()) { text(ex, 400, "Missing file name"); return; }
        long declared = -1;
        String cl = ex.getRequestHeaders().getFirst("Content-Length");
        if (cl != null) try { declared = Long.parseLong(cl.trim()); } catch (NumberFormatException ignored) { }
        if (declared > MAX_UPLOAD) { text(ex, 413, "That file is too large"); return; }
        if (!uploads.tryAcquire()) { text(ex, 503, "Busy: too many uploads at once"); return; }
        Path tmp = null;
        try {
            Path dir = uploadDir();
            if (Files.isSymbolicLink(dir)) { text(ex, 500, "The receive folder is not safe to use"); return; }
            Files.createDirectories(dir);
            if (declared >= 0 && Files.getFileStore(dir).getUsableSpace() < declared + (100L << 20)) { text(ex, 507, "Not enough free space on the PC"); return; }
            tmp = Files.createTempFile(dir, ".phone-", ".part");
            long total = 0;
            try (InputStream in = ex.getRequestBody(); OutputStream out = Files.newOutputStream(tmp)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > MAX_UPLOAD) throw new IOException("too large");
                    out.write(buf, 0, n);
                    lastActivity = System.currentTimeMillis();
                }
            }
            if (declared >= 0 && total != declared) throw new IOException("incomplete upload");
            String finalName = null;
            for (int attempt = 0; attempt < 5 && finalName == null; attempt++) {
                String candidate = PathSafe.unique(dir, PathSafe.sanitize(requested));
                try { Files.move(tmp, dir.resolve(candidate), StandardCopyOption.ATOMIC_MOVE); finalName = candidate; }
                catch (FileAlreadyExistsException raced) { /* pick another name */ }
                catch (AtomicMoveNotSupportedException na) {
                    if (Files.exists(dir.resolve(candidate))) continue;
                    Files.move(tmp, dir.resolve(candidate)); finalName = candidate;
                }
            }
            if (finalName == null) throw new IOException("could not name the file");
            tmp = null;
            long now = System.currentTimeMillis();
            e.history.add(Json.map("id", "phone-" + randomHex(4), "direction", "receive", "peerId", "phone", "peerName", "Phone (" + ip + ")",
                    "label", finalName, "status", "done", "error", "", "files", 1, "filesDone", 1, "total", total, "done", total,
                    "created", now, "finished", now, "encrypted", false, "savedTo", dir.toString()));
            e.notifyUser("Received from phone", finalName, false);
            json(ex, 200, Json.map("ok", true, "name", finalName, "size", total));
        } catch (IOException failed) {
            json(ex, 400, Json.map("ok", false, "error", "The upload did not finish"));
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            uploads.release();
        }
    }

    private void receiveText(HttpExchange ex, String ip) throws IOException {
        byte[] body;
        try (InputStream in = ex.getRequestBody()) { body = in.readNBytes(MAX_TEXT * 4 + 1); }
        String t = new String(body, StandardCharsets.UTF_8);
        if (t.isBlank() || t.length() > MAX_TEXT) { json(ex, 400, Json.map("ok", false, "error", "The text is empty or too long")); return; }
        textSink.accept("Phone (" + ip + ")", t);
        e.notifyUser("Text from phone", t.length() > 80 ? t.substring(0, 77) + "…" : t, false);
        json(ex, 200, Json.map("ok", true));
    }

    // ---------------------------------------------------------------- responses

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        byte[] b = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static void text(HttpExchange ex, int status, String message) throws IOException {
        byte[] b = message.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static void page(HttpExchange ex) throws IOException {
        byte[] b = PAGE.getBytes(StandardCharsets.UTF_8);
        var h = ex.getResponseHeaders();
        h.set("Content-Type", "text/html; charset=utf-8");
        h.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'");
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private static final String PAGE = """
            <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>KitsuneLink</title>
            <style>
            :root{color-scheme:light dark;--bg:#f6f7f8;--fg:#15181c;--card:#fff;--line:#d9dde1;--acc:#168F83;--mut:#5d6670}
            @media(prefers-color-scheme:dark){:root{--bg:#101316;--fg:#e8ebee;--card:#1a1f24;--line:#2c333a;--mut:#97a1ab}}
            *{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:16px system-ui,sans-serif;padding:16px;max-width:640px;margin:auto}
            h1{font-size:20px;margin:4px 0 14px}h2{font-size:16px;margin:0 0 10px}
            .card{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:14px;margin-bottom:14px}
            button,.btn{background:var(--acc);color:#fff;border:0;border-radius:10px;padding:12px 16px;font:inherit;width:100%;text-align:center;display:block;text-decoration:none}
            textarea{width:100%;min-height:90px;border-radius:10px;border:1px solid var(--line);background:var(--bg);color:var(--fg);padding:10px;font:inherit;margin-bottom:10px}
            .row{display:flex;justify-content:space-between;gap:10px;padding:9px 0;border-top:1px solid var(--line);word-break:break-all}
            .row:first-of-type{border-top:0}.mut{color:var(--mut);font-size:14px}
            progress{width:100%;height:8px}.ok{color:var(--acc)}.bad{color:#c0392b}
            #draw{width:100%;height:auto;border:1px solid var(--line);border-radius:10px;background:#fff;touch-action:none;display:block;margin:8px 0}
            .tools{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-top:8px}
            .tools button{width:100%}
            </style></head><body>
            <h1>KitsuneLink</h1>
            <div class="card"><h2>Send files to the PC</h2>
            <input id="pick" type="file" multiple hidden><button id="pickBtn">Choose files…</button><div id="ups"></div></div>
            <div class="card"><h2>Send a drawing</h2><p class="mut">Draw with your finger or mouse. Your sketch is sent as a PNG image.</p>
            <canvas id="draw" width="900" height="420"></canvas><div class="tools"><button id="clearDraw" type="button">Clear</button><button id="sendDraw" type="button">Send drawing</button></div><div id="drawMsg" class="mut"></div></div>
            <div class="card"><h2>Send a voice note</h2><p class="mut">Record a short voice note and send it to this PC as an audio file. Your browser will ask for microphone permission.</p>
            <input id="voicePick" type="file" accept="audio/*" capture="user" hidden><button id="recordVoice" type="button">Record or choose an audio note…</button><div id="voiceMsg" class="mut"></div></div>
            <div class="card"><h2>Send text to the PC</h2><textarea id="txt" placeholder="Paste a link or a note"></textarea><button id="sendTxt">Send text</button><div id="txtMsg" class="mut"></div></div>
            <div class="card"><h2>Files from the PC</h2><div id="files" class="mut">Loading…</div></div>
            <script>
            const H={'X-KL':'1'};
            const $=id=>document.getElementById(id);
            function size(n){if(n<1e3)return n+' B';if(n<1e6)return (n/1e3).toFixed(1)+' KB';if(n<1e9)return (n/1e6).toFixed(1)+' MB';return (n/1e9).toFixed(2)+' GB'}
            async function load(){
              try{const r=await fetch('/api/files');if(!r.ok)throw 0;const d=await r.json();const box=$('files');box.textContent='';
              if(!d.files.length){box.textContent='Nothing here yet. Use "Send to phone" in KitsuneLink on the PC.';return}
              for(const f of d.files){const row=document.createElement('div');row.className='row';
                const a=document.createElement('a');a.href='/dl/'+encodeURIComponent(f.name);a.textContent=f.name;a.style.color='var(--acc)';
                const s=document.createElement('span');s.className='mut';s.textContent=size(f.size);row.append(a,s);box.append(row)}
              }catch(e){$('files').textContent='Could not load the list. Is KitsuneLink still running?'}}
            $('pickBtn').onclick=()=>$('pick').click();
            $('pick').onchange=()=>{for(const f of $('pick').files)up(f);$('pick').value=''};
            async function up(f){const box=document.createElement('div');box.className='row';box.style.display='block';
              const t=document.createElement('div');t.textContent=f.name+' ('+size(f.size)+')';const p=document.createElement('progress');p.max=100;p.value=0;const m=document.createElement('div');m.className='mut';
              box.append(t,p,m);$('ups').append(box);
              const key='kl-upload:'+f.name+':'+f.size+':'+f.lastModified;let id=null;
              try{id=localStorage.getItem(key)}catch(e){}
              const request=async(url,opts={})=>{opts.headers=Object.assign({},H,opts.headers||{});const r=await fetch(url,opts);let d={};try{d=await r.json()}catch(e){}if(!r.ok)throw new Error(d.error||'Upload request failed');return d};
              try{
                let init=await request('/up/init?name='+encodeURIComponent(f.name)+'&size='+f.size+(id?'&resume='+encodeURIComponent(id):''),{method:'POST'});
                id=init.uploadId;try{localStorage.setItem(key,id)}catch(e){}
                let offset=init.offset;p.value=f.size?100*offset/f.size:100;
                while(offset<f.size){
                  const end=Math.min(offset+init.chunkSize,f.size),chunk=f.slice(offset,end);
                  try{const d=await request('/up/chunk?id='+encodeURIComponent(id)+'&offset='+offset,{method:'POST',body:chunk,headers:{'Content-Type':'application/octet-stream'}});offset=d.offset}
                  catch(err){const st=await request('/up/status?id='+encodeURIComponent(id));offset=st.offset;if(offset===end){}else throw err}
                  p.value=f.size?100*offset/f.size:100;m.textContent='Uploading… '+size(offset)+' / '+size(f.size);
                }
                const done=await request('/up/finish?id='+encodeURIComponent(id),{method:'POST'});
                try{localStorage.removeItem(key)}catch(e){}
                p.value=100;m.textContent='Sent — '+done.name;m.className='ok';
              }catch(err){m.textContent='Paused. Re-select the same file to resume.';m.className='bad'}
            }
            const canvas=$('draw'),ctx=canvas.getContext('2d');ctx.fillStyle='#fff';ctx.fillRect(0,0,canvas.width,canvas.height);ctx.strokeStyle='#17202a';ctx.lineWidth=7;ctx.lineCap='round';ctx.lineJoin='round';
            let drawing=false;
            function drawPoint(e){const r=canvas.getBoundingClientRect();return{x:(e.clientX-r.left)*canvas.width/r.width,y:(e.clientY-r.top)*canvas.height/r.height}}
            canvas.addEventListener('pointerdown',e=>{drawing=true;canvas.setPointerCapture(e.pointerId);const p=drawPoint(e);ctx.beginPath();ctx.moveTo(p.x,p.y)});
            canvas.addEventListener('pointermove',e=>{if(!drawing)return;const p=drawPoint(e);ctx.lineTo(p.x,p.y);ctx.stroke()});
            canvas.addEventListener('pointerup',()=>drawing=false);canvas.addEventListener('pointercancel',()=>drawing=false);
            $('clearDraw').onclick=()=>{ctx.fillStyle='#fff';ctx.fillRect(0,0,canvas.width,canvas.height)};
            async function uploadBlob(blob,name,msg){msg.textContent='Sending '+name+'…';try{const r=await fetch('/up?name='+encodeURIComponent(name),{method:'POST',headers:H,body:blob});if(!r.ok)throw new Error('Upload failed');msg.textContent='Sent — '+name;msg.className='mut ok'}catch(e){msg.textContent='Could not send. Check the connection and try again.';msg.className='mut bad'}}
            $('sendDraw').onclick=()=>canvas.toBlob(blob=>{if(blob)uploadBlob(blob,'drawing-'+Date.now()+'.png',$('drawMsg'))},'image/png');
            $('recordVoice').onclick=()=>$('voicePick').click();
            $('voicePick').onchange=()=>{const file=$('voicePick').files[0];if(file){const safe=file.name.replace(/[^a-zA-Z0-9._-]/g,'_');uploadBlob(file,'voice-note-'+Date.now()+'-'+safe,$('voiceMsg'))}$('voicePick').value=''};
            $('sendTxt').onclick=async()=>{const v=$('txt').value;if(!v.trim())return;
              const r=await fetch('/text',{method:'POST',headers:H,body:v});$('txtMsg').textContent=r.ok?'Sent':'Could not send';if(r.ok)$('txt').value=''};
            load();setInterval(load,15000);
            </script></body></html>
            """;
}

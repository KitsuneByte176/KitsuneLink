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

    private record Session(String id, String ip, long expires) {}

    private Engine e;
    private final BiConsumer<String, String> textSink;
    private HttpServer http;
    private ExecutorService httpPool;
    private int boundPort;
    private final Map<String, Long> pairing = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Semaphore uploads = new Semaphore(4);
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
            </style></head><body>
            <h1>KitsuneLink</h1>
            <div class="card"><h2>Send files to the PC</h2>
            <input id="pick" type="file" multiple hidden><button id="pickBtn">Choose files…</button><div id="ups"></div></div>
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
            function up(f){const box=document.createElement('div');box.className='row';box.style.display='block';
              const t=document.createElement('div');t.textContent=f.name+' ('+size(f.size)+')';const p=document.createElement('progress');p.max=100;p.value=0;const m=document.createElement('div');m.className='mut';
              box.append(t,p,m);$('ups').append(box);
              const x=new XMLHttpRequest();x.open('POST','/up?name='+encodeURIComponent(f.name));x.setRequestHeader('X-KL','1');
              x.upload.onprogress=e=>{if(e.lengthComputable)p.value=100*e.loaded/e.total};
              x.onload=()=>{if(x.status==200){p.value=100;m.textContent='Sent';m.className='ok'}else{m.textContent='Failed';m.className='bad'}};
              x.onerror=()=>{m.textContent='Failed';m.className='bad'};x.send(f)}
            $('sendTxt').onclick=async()=>{const v=$('txt').value;if(!v.trim())return;
              const r=await fetch('/text',{method:'POST',headers:H,body:v});$('txtMsg').textContent=r.ok?'Sent':'Could not send';if(r.ok)$('txt').value=''};
            load();setInterval(load,15000);
            </script></body></html>
            """;
}

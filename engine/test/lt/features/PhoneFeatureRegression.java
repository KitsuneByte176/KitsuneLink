package lt.features;

import lt.Config;
import lt.Engine;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** The phone page: one-time pairing, session and header checks, upload/download confinement, text, stop. */
public final class PhoneFeatureRegression {
    static int port;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitsunelink-phone-");
        try {
            Config cfg = new Config(root.resolve("home"));
            cfg.setDownloadDir(root.resolve("downloads"));
            List<String> texts = new ArrayList<>();
            PhoneFeature phone = new PhoneFeature((who, t) -> texts.add(who + ":" + t));
            Engine engine = new Engine(cfg, 0, 0, 0, Map.of("phone-port", "0"));
            engine.start(List.of(phone));
            try {
                Engine.Req none = new Engine.Req(); none.method = "POST";
                @SuppressWarnings("unchecked") Map<String, Object> started = (Map<String, Object>) engine.routes.get("POST /api/phone/start").handle(none);
                String token = (String) started.get("token");
                port = phone.port();
                check(port > 0 && token.length() == 32, "server started with a random one-time token");

                check(get("/", null, null).code == 401, "no cookie: refused");
                check(get("/?k=wrong", null, null).code == 403, "wrong token: refused");
                Resp paired = get("/?k=" + token, null, null);
                check(paired.code == 302, "valid token: redirected");
                String setCookie = paired.headers.get("Set-Cookie");
                check(setCookie != null && setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict"), "cookie flags");
                String cookie = setCookie.split(";")[0];
                check(get("/?k=" + token, null, null).code == 403, "token cannot be used twice");
                Resp page = get("/", cookie, null);
                check(page.code == 200 && page.body.contains("KitsuneLink") && page.headers.get("Content-Security-Policy") != null, "page served with a CSP");
                check(page.body.contains("id=\\"draw\\"") && page.body.contains("voicePick") && page.body.contains("sendDraw"), "phone drawing pad and voice-note recorder are available");
                check(get("/api/files", "klsess=forged", null).code == 401, "forged cookie refused");

                // upload: confined to downloads/Phone, names sanitised, never overwrites
                Resp up = post("/up?name=" + enc("../../evil.txt"), cookie, "1", "hello".getBytes(StandardCharsets.UTF_8));
                check(up.code == 200, "upload accepted: " + up.body);
                Path phoneDir = root.resolve("downloads/Phone");
                List<String> saved = names(phoneDir);
                check(saved.size() == 1 && !saved.get(0).contains("/") && !saved.get(0).contains("\\"), "one safely named file: " + saved);
                check(!Files.exists(root.resolve("evil.txt")) && !Files.exists(root.resolve("downloads/evil.txt")), "no file escaped the phone folder");
                check(Files.readString(phoneDir.resolve(saved.get(0))).equals("hello"), "content intact");
                check(post("/up?name=" + enc("../../evil.txt"), cookie, "1", "again".getBytes(StandardCharsets.UTF_8)).code == 200, "second upload with same name");
                check(names(phoneDir).size() == 2, "same name never overwrites");
                check(post("/up?name=x.txt", cookie, null, "no header".getBytes(StandardCharsets.UTF_8)).code == 403, "missing X-KL header refused");
                check(post("/up?name=x.txt", null, "1", "no cookie".getBytes(StandardCharsets.UTF_8)).code == 401, "upload without session refused");
                check(names(phoneDir).stream().noneMatch(n -> n.endsWith(".part")), "no partial files left behind");

                // resumable upload: a disconnected/reselected file resumes at the server-confirmed byte offset
                Resp init = post("/up/init?name=" + enc("resumable.bin") + "&size=10", cookie, "1", new byte[0]);
                check(init.code == 200 && init.body.contains("\"offset\":0"), "resumable upload initialized: " + init.body);
                int idStart = init.body.indexOf("uploadId") + 11;
                String uploadId = init.body.substring(idStart, init.body.indexOf('"', idStart));
                check(uploadId.matches("[a-f0-9]{48}"), "opaque resume id returned");
                Resp firstChunk = post("/up/chunk?id=" + uploadId + "&offset=0", cookie, "1", "1234".getBytes(StandardCharsets.UTF_8));
                check(firstChunk.code == 200 && firstChunk.body.contains("\"offset\":4"), "first chunk accepted");
                Resp resumed = post("/up/init?name=" + enc("resumable.bin") + "&size=10&resume=" + uploadId, cookie, "1", new byte[0]);
                check(resumed.code == 200 && resumed.body.contains("\"offset\":4"), "reselect resumes from saved offset");
                check(get("/up/status?id=" + uploadId, cookie, null).body.contains("\"offset\":4"), "resume status reports durable offset");
                check(Files.exists(phoneDir.resolve(".phone-resume.json")), "resume metadata is persisted beside the partial upload");

                // Restart the engine and phone server: the same upload ID must recover from disk.
                engine.stop();
                phone = new PhoneFeature((who, t) -> texts.add(who + ":" + t));
                engine = new Engine(cfg, 0, 0, 0, Map.of("phone-port", "0"));
                engine.start(List.of(phone));
                Engine.Req restartedReq = new Engine.Req(); restartedReq.method = "POST";
                @SuppressWarnings("unchecked") Map<String, Object> restarted = (Map<String, Object>) engine.routes.get("POST /api/phone/start").handle(restartedReq);
                String restartedToken = (String) restarted.get("token");
                port = phone.port();
                Resp rePaired = get("/?k=" + restartedToken, null, null);
                check(rePaired.code == 302, "phone can pair again after engine restart");
                cookie = rePaired.headers.get("Set-Cookie").split(";")[0];
                Resp afterRestart = post("/up/init?name=" + enc("resumable.bin") + "&size=10&resume=" + uploadId, cookie, "1", new byte[0]);
                check(afterRestart.code == 200 && afterRestart.body.contains("\"offset\":4"), "partial phone upload survives engine restart");

                check(post("/up/chunk?id=" + uploadId + "&offset=0", cookie, "1", "wrong".getBytes(StandardCharsets.UTF_8)).code == 409, "stale offset is rejected");
                Resp lastChunk = post("/up/chunk?id=" + uploadId + "&offset=4", cookie, "1", "567890".getBytes(StandardCharsets.UTF_8));
                check(lastChunk.code == 200 && lastChunk.body.contains("\"offset\":10"), "remaining bytes accepted");
                Resp finished = post("/up/finish?id=" + uploadId, cookie, "1", new byte[0]);
                check(finished.code == 200 && finished.body.contains("\"name\":\"resumable.bin\""), "resumable upload finalized");
                check(Files.readString(phoneDir.resolve("resumable.bin")).equals("1234567890"), "resumed content intact");
                check(get("/up/status?id=" + uploadId, cookie, null).code == 404, "finished resume token invalidated");

                // text
                check(post("/text", cookie, "1", "https://example.org".getBytes(StandardCharsets.UTF_8)).code == 200 && texts.size() == 1, "text delivered");

                // downloads: only regular files directly inside the share folder
                Path share = root.resolve("home/phone-share");
                Files.createDirectories(share);
                Files.writeString(share.resolve("song.txt"), "from the pc");
                Files.writeString(root.resolve("home/secret.txt"), "top secret");
                Resp files = get("/api/files", cookie, null);
                check(files.code == 200 && files.body.contains("song.txt"), "file listed");
                Resp dl = get("/dl/song.txt", cookie, null);
                check(dl.code == 200 && dl.body.equals("from the pc"), "file downloads");
                check(get("/dl/..%2fsecret.txt", cookie, null).code == 400, "encoded traversal refused");
                check(get("/dl/..%5csecret.txt", cookie, null).code == 400, "backslash traversal refused");
                check(get("/dl/missing.txt", cookie, null).code == 404, "missing file");
                try {
                    Files.createSymbolicLink(share.resolve("link.txt"), root.resolve("home/secret.txt"));
                    check(get("/dl/link.txt", cookie, null).code == 404, "symlink out of the share is not served");
                } catch (UnsupportedOperationException | IOException noSymlinks) { /* e.g. Windows without privilege */ }

                @SuppressWarnings("unchecked") Map<String, Object> st = (Map<String, Object>) engine.routes.get("GET /api/phone/status").handle(none);
                check(Boolean.TRUE.equals(st.get("running")) && ((Number) st.get("sessions")).intValue() == 1, "status reports one session");

                engine.routes.get("POST /api/phone/stop").handle(none);
                boolean refused;
                try { get("/", cookie, null); refused = false; } catch (IOException expected) { refused = true; }
                check(refused, "server is closed after stop");
                System.out.println("PhoneFeatureRegression: PASS");
            } finally {
                engine.stop();
            }
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }

    record Resp(int code, String body, Map<String, String> headers) {}

    static Resp get(String path, String cookie, String ignored) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setInstanceFollowRedirects(false);
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        return read(c);
    }

    static Resp post(String path, String cookie, String xkl, byte[] body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(body.length);
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        if (xkl != null) c.setRequestProperty("X-KL", xkl);
        try (OutputStream o = c.getOutputStream()) { o.write(body); }
        return read(c);
    }

    static Resp read(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> h = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        c.getHeaderFields().forEach((k, v) -> { if (k != null && !v.isEmpty()) h.put(k, v.get(0)); });
        return new Resp(code, body, h);
    }

    static String enc(String s) { return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8); }

    static List<String> names(Path dir) throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) { for (Path p : ds) out.add(p.getFileName().toString()); }
        return out;
    }

    static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }
}

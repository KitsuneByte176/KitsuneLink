package lt.features;

import com.sun.net.httpserver.HttpExchange;
import lt.Engine;
import lt.Feature;
import lt.Json;
import lt.net.SecureChannel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Share folders or single files read-only, so other devices can browse them and view/stream
 * their contents without copying them first.
 *
 * Ops other devices can call: shares, list, stat, read.
 * Window API: manage my shares, and browse/stream a remote device's shares
 * (/api/remote/file supports HTTP Range requests so video players can seek).
 */
public final class SharingFeature implements Feature {
    private static final int CHUNK = 256 * 1024;
    private static final int MAX_LIST = 5000;
    private Engine e;

    @Override public String id() { return "sharing"; }

    @Override public String description() { return "Share folders/files read-only so other devices can view or stream them without copying"; }

    @Override
    public void start(Engine engine) {
        this.e = engine;
        e.registerOp("shares", this::opShares);
        e.registerOp("list", this::opList);
        e.registerOp("stat", this::opStat);
        e.registerOp("read", this::opRead);

        e.registerRoute("POST", "/api/shares/add", this::apiAdd);
        e.registerRoute("POST", "/api/shares/permissions", this::apiPermissions);
        e.registerRoute("POST", "/api/shares/remove", r -> {
            if (!e.cfg.removeShare(Json.str(r.body, "name", ""))) throw new Engine.ApiError(404, "No such share");
            return Json.map("ok", true);
        });
        e.registerState("shares", this::myShares);

        e.registerRoute("GET", "/api/remote/shares", r -> remote("shares", r));
        e.registerRoute("GET", "/api/remote/list", r -> remote("list", r));
        e.registerRaw("GET", "/api/remote/file", this::apiFile);
    }

    // ================= my shares =================

    private List<Object> myShares() {
        List<Object> l = new ArrayList<>();
        for (Map<String, Object> s : e.cfg.shares()) {
            Path p = Paths.get(Json.str(s, "path", ""));
            l.add(Json.map("name", s.get("name"), "path", p.toString(),
                    "kind", Files.isDirectory(p) ? "folder" : "file", "exists", Files.exists(p),
                    "allowedPeers", s.getOrDefault("allowedPeers", List.of()),
                    "expiresAt", s.getOrDefault("expiresAt", 0L),
                    "expired", e.cfg.shareExpired(Json.str(s, "name", "")),
                    "peerAllowlistRestricted", Boolean.TRUE.equals(s.get("peerAllowlistRestricted"))));
        }
        return l;
    }

    private Object apiAdd(Engine.Req r) {
        String path = Json.str(r.body, "path", "");
        if (path.isBlank()) throw new Engine.ApiError(400, "Choose a folder or file to share");
        Path p = Paths.get(path).toAbsolutePath().normalize();
        if (!Files.exists(p)) throw new Engine.ApiError(400, "Not found: " + p);
        String name = Json.str(r.body, "name", "");
        if (name.isBlank()) name = p.getFileName() == null ? p.toString().replaceAll("[:\\\\/]", "") : p.getFileName().toString();
        long duration = Json.num(r.body, "expiresInSeconds", 0L);
        if (duration < 0 || duration > 30L * 24 * 60 * 60)
            throw new Engine.ApiError(400, "Share duration must be between 0 and 30 days");
        long expiresAt = duration == 0 ? 0L : System.currentTimeMillis() + duration * 1000L;
        try {
            String added = e.cfg.addShare(name, p, expiresAt);
            e.cfg.securityEvent("share_created", "", "Created shared item " + added + (expiresAt == 0 ? " without expiry" : " with expiry"));
            return Json.map("ok", true, "name", added, "expiresAt", expiresAt);
        } catch (IllegalArgumentException ex) { throw new Engine.ApiError(400, ex.getMessage()); }
    }

    private Object apiPermissions(Engine.Req r) {
        String name = Json.str(r.body, "name", "");
        Object raw = r.body.get("allowedPeers");
        if (!(raw instanceof List<?> values)) throw new Engine.ApiError(400, "allowedPeers must be a list of device IDs");
        List<String> ids = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof String id) || id.isBlank() || id.length() > 128)
                throw new Engine.ApiError(400, "Invalid device ID in share allowlist");
            ids.add(id);
        }
        if (!e.cfg.updateShareAllowedPeers(name, ids)) throw new Engine.ApiError(404, "No such share");
        e.cfg.securityEvent("share_permissions_changed", "", "Updated access list for share " + name);
        return Json.map("ok", true, "name", name, "allowedPeers", ids,
                "peerAllowlistRestricted", !ids.isEmpty());
    }

    // ================= serving to other devices =================

    private Path shareRoot(String name) throws IOException {
        for (Map<String, Object> s : e.cfg.shares()) {
            if (name.equals(Json.str(s, "name", ""))) {
                Path p = Paths.get(Json.str(s, "path", ""));
                if (e.cfg.shareExpired(name)) throw new IOException("This share has expired");
                if (!Files.exists(p)) throw new IOException("This shared item is no longer available");
                return p.toRealPath();
            }
        }
        throw new IOException("No such share");
    }

    /** Resolve a path inside a share, refusing anything that escapes it (including via symlinks). */
    private Path resolve(String peerId, String share, String rel) throws IOException {
        if (!e.cfg.shareAllowsPeer(share, peerId)) throw new AccessDeniedException("This device is not allowed to access this share");
        Path root = shareRoot(share);
        List<String> segs = PathSafe.shareSegments(rel);
        if (Files.isRegularFile(root)) {
            if (segs.isEmpty() || (segs.size() == 1 && segs.get(0).equals(root.getFileName().toString()))) return root;
            throw new IOException("Not found");
        }
        Path p = root;
        for (String s : segs) p = p.resolve(s);
        Path real = p.toRealPath();
        if (!real.startsWith(root)) throw new IOException("Access denied");
        return real;
    }

    private static Map<String, Object> entry(Path p) {
        try {
            boolean dir = Files.isDirectory(p);
            return Json.map("name", p.getFileName().toString(), "dir", dir,
                    "size", dir ? 0L : Files.size(p), "mtime", Files.getLastModifiedTime(p).toMillis());
        } catch (IOException ex) {
            return null;
        }
    }

    private void opShares(Engine.Session s, Map<String, Object> req) throws IOException {
        if (!e.cfg.peerPermission(s.ch.peerId, "allowBrowse")) {
            s.ch.sendJson(Json.map("ok", false, "error", "This device is not permitted to browse shares"));
            return;
        }
        List<Object> l = new ArrayList<>();
        for (Map<String, Object> sh : e.cfg.shares()) {
            Path p = Paths.get(Json.str(sh, "path", ""));
            String shareName = Json.str(sh, "name", "");
            if (Files.exists(p) && e.cfg.shareAllowsPeer(shareName, s.ch.peerId))
                l.add(Json.map("name", shareName, "kind", Files.isDirectory(p) ? "folder" : "file"));
        }
        s.ch.sendJson(Json.map("ok", true, "shares", l));
    }

    static Map<String, Object> listPage(Path p, int offset, int limit) throws IOException {
        List<Map<String, Object>> items = new ArrayList<>();
        boolean hasMore = false;
        int safeOffset = Math.max(0, Math.min(1_000_000_000, offset));
        int safeLimit = Math.max(1, Math.min(MAX_LIST, limit));
        if (Files.isDirectory(p)) {
            List<Path> children;
            try (Stream<Path> st = Files.list(p)) { children = new ArrayList<>(st.toList()); }
            children.sort((a, b) -> {
                boolean da = Files.isDirectory(a), db = Files.isDirectory(b);
                if (da != db) return da ? -1 : 1;
                return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
            });
            int end = Math.min(children.size(), safeOffset + safeLimit);
            for (int i = Math.min(safeOffset, children.size()); i < end; i++) {
                Map<String, Object> en = entry(children.get(i));
                if (en != null) items.add(en);
            }
            hasMore = end < children.size();
        } else {
            Map<String, Object> en = entry(p);
            if (en != null && safeOffset == 0) items.add(en);
        }
        return Json.map("items", items, "truncated", hasMore, "hasMore", hasMore, "offset", safeOffset);
    }

    private void opList(Engine.Session s, Map<String, Object> req) throws IOException {
        if (!e.cfg.peerPermission(s.ch.peerId, "allowBrowse")) {
            s.ch.sendJson(Json.map("ok", false, "error", "This device is not permitted to browse shares"));
            return;
        }
        try {
            Path p = resolve(s.ch.peerId, Json.str(req, "share", ""), Json.str(req, "path", ""));
            int offset = (int) Math.max(0, Math.min(1_000_000_000L, Json.num(req, "offset", 0)));
            int limit = (int) Math.max(1, Math.min(MAX_LIST, Json.num(req, "limit", MAX_LIST)));
            Map<String, Object> page = listPage(p, offset, limit);
            page.put("ok", true);
            s.ch.sendJson(page);
        } catch (IOException ex) {
            s.ch.sendJson(Json.map("ok", false, "error", message(ex)));
        }
    }

    private void opStat(Engine.Session s, Map<String, Object> req) throws IOException {
        if (!e.cfg.peerPermission(s.ch.peerId, "allowBrowse")) {
            s.ch.sendJson(Json.map("ok", false, "error", "This device is not permitted to browse shares"));
            return;
        }
        try {
            Path p = resolve(s.ch.peerId, Json.str(req, "share", ""), Json.str(req, "path", ""));
            Map<String, Object> en = entry(p);
            if (en == null) throw new IOException("Not found");
            en.put("ok", true);
            s.ch.sendJson(en);
        } catch (IOException ex) {
            s.ch.sendJson(Json.map("ok", false, "error", message(ex)));
        }
    }

    private void opRead(Engine.Session s, Map<String, Object> req) throws IOException {
        if (!e.cfg.peerPermission(s.ch.peerId, "allowDownload")) {
            s.ch.sendJson(Json.map("ok", false, "error", "This device is not permitted to download shared files"));
            return;
        }
        Path p;
        long size, off, len;
        try {
            p = resolve(s.ch.peerId, Json.str(req, "share", ""), Json.str(req, "path", ""));
            if (!Files.isRegularFile(p)) throw new IOException("That is not a file");
            size = Files.size(p);
            off = Json.num(req, "offset", 0);
            len = Json.num(req, "length", -1);
            if (off < 0 || off > size) throw new IOException("Bad range");
            if (len < 0 || off + len > size) len = size - off;
        } catch (IOException ex) {
            s.ch.sendJson(Json.map("ok", false, "error", message(ex)));
            return;
        }
        String sha256;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(p)) {
                byte[] block = new byte[CHUNK]; int n;
                while ((n = in.read(block)) >= 0) if (n > 0) digest.update(block, 0, n);
            }
            sha256 = HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IOException(impossible); }
        s.ch.sendJson(Json.map("ok", true, "total", size, "offset", off, "length", len, "sha256", sha256));
        byte[] buf = new byte[CHUNK];
        ByteBuffer bb = ByteBuffer.wrap(buf);
        long left = len;
        try (FileChannel fc = FileChannel.open(p, StandardOpenOption.READ)) {
            fc.position(off);
            while (left > 0) {
                bb.clear();
                bb.limit((int) Math.min(buf.length, left));
                int n = fc.read(bb);
                if (n <= 0) break; // file shrank; the reader checks the length it got
                s.ch.send(SecureChannel.T_DATA, buf, 0, n);
                left -= n;
            }
        }
        s.ch.send(SecureChannel.T_END, buf, 0, 0);
    }

    private static String message(IOException ex) {
        if (ex instanceof NoSuchFileException) return "Not found";
        if (ex instanceof AccessDeniedException) return "Access denied";
        return ex.getMessage() == null ? "Error" : ex.getMessage();
    }

    // ================= browsing another device =================

    private Object remote(String op, Engine.Req r) throws Exception {
        try (SecureChannel ch = e.open(r.q("peer"))) {
            ch.sendJson(Json.map("op", op, "share", r.q("share"), "path", r.q("path")));
            Map<String, Object> resp = ch.recvJson();
            if (!Json.bool(resp, "ok", false)) throw new Engine.ApiError(404, Json.str(resp, "error", "Error"));
            return resp;
        }
    }

    private static final Map<String, String> MIME = Map.ofEntries(
            Map.entry("mp4", "video/mp4"), Map.entry("m4v", "video/mp4"), Map.entry("mkv", "video/x-matroska"),
            Map.entry("webm", "video/webm"), Map.entry("mov", "video/quicktime"), Map.entry("avi", "video/x-msvideo"),
            Map.entry("mp3", "audio/mpeg"), Map.entry("wav", "audio/wav"), Map.entry("flac", "audio/flac"),
            Map.entry("ogg", "audio/ogg"), Map.entry("m4a", "audio/mp4"),
            Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"), Map.entry("png", "image/png"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("bmp", "image/bmp"),
            Map.entry("pdf", "application/pdf"), Map.entry("txt", "text/plain; charset=utf-8"),
            Map.entry("html", "text/plain; charset=utf-8"), // never let the browser run shared pages
            Map.entry("json", "application/json"));

    static String mime(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MIME.getOrDefault(ext, "application/octet-stream");
    }

    /** Streams a file from another device to the window / a media player, honouring Range requests. */
    private void apiFile(Engine.Req r, HttpExchange ex) throws Exception {
        String share = r.q("share"), path = r.q("path");
        try (SecureChannel ch = e.open(r.q("peer"))) {
            ch.sendJson(Json.map("op", "stat", "share", share, "path", path));
            Map<String, Object> st = ch.recvJson();
            if (!Json.bool(st, "ok", false)) throw new Engine.ApiError(404, Json.str(st, "error", "Not found"));
            if (Json.bool(st, "dir", false)) throw new Engine.ApiError(400, "That is a folder");
            long size = Json.num(st, "size", 0);
            String name = Json.str(st, "name", "file");

            long start = 0, end = size - 1;
            boolean partial = false;
            String range = ex.getRequestHeaders().getFirst("Range");
            if (range != null && range.startsWith("bytes=") && size > 0) {
                String spec = range.substring(6).split(",")[0].trim();
                int dash = spec.indexOf('-');
                try {
                    if (dash == 0) {
                        start = Math.max(0, size - Long.parseLong(spec.substring(1)));
                    } else if (dash > 0) {
                        start = Long.parseLong(spec.substring(0, dash));
                        if (dash < spec.length() - 1) end = Math.min(end, Long.parseLong(spec.substring(dash + 1)));
                    }
                    partial = dash >= 0;
                } catch (NumberFormatException bad) {
                    partial = false;
                    start = 0;
                    end = size - 1;
                }
                if (partial && (start >= size || start > end)) {
                    ex.getResponseHeaders().set("Content-Range", "bytes */" + size);
                    ex.sendResponseHeaders(416, -1);
                    return;
                }
            }
            long length = size == 0 ? 0 : end - start + 1;

            ch.sendJson(Json.map("op", "read", "share", share, "path", path, "offset", start, "length", length));
            Map<String, Object> rr = ch.recvJson();
            if (!Json.bool(rr, "ok", false)) throw new Engine.ApiError(404, Json.str(rr, "error", "Could not read"));

            var h = ex.getResponseHeaders();
            h.set("Content-Type", mime(name));
            h.set("Accept-Ranges", "bytes");
            h.set("X-Content-Type-Options", "nosniff");
            h.set("Content-Disposition", "inline");
            if (partial) h.set("Content-Range", "bytes " + start + "-" + end + "/" + size);
            ex.sendResponseHeaders(partial ? 206 : 200, length == 0 ? -1 : length);
            if (length == 0) return;

            long got = 0;
            try (OutputStream os = ex.getResponseBody()) {
                while (true) {
                    SecureChannel.Frame f = ch.recv();
                    if (f.type() == SecureChannel.T_END) break;
                    if (f.type() != SecureChannel.T_DATA) throw new IOException("Protocol error");
                    os.write(f.body());
                    got += f.body().length;
                }
                if (got != length) throw new IOException("File changed while reading");
            }
        }
    }
}

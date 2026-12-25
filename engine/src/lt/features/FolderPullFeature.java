package lt.features;

import lt.Engine;
import lt.Feature;
import lt.Json;
import lt.Peers;
import lt.net.SecureChannel;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Download a whole shared folder (or share) from another device in one go.
 * Uses only the existing "list" and "read" ops, so the other device needs no change.
 *
 * Window API: POST /api/remote/pull, POST /api/pulls/cancel, POST /api/pulls/clear; state key "pulls".
 */
public final class FolderPullFeature implements Feature {
    private static final int MAX_FILES = 100_000, MAX_DEPTH = 64;
    private Engine e;
    private final Map<String, Pull> pulls = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    private static final class Pull {
        final String id, peerId, peerName, share, path, label, identity;
        final long started = System.currentTimeMillis();
        volatile Path root, parent;
        volatile String status = "Scanning", error = "", dest = "";
        volatile long files, doneFiles, bytes, doneBytes;
        volatile boolean cancel, finished;
        final Map<String, String> pathMap = new HashMap<>();
        final Map<String, String> partialHashes = new HashMap<>();

        Pull(String id, String peerId, String peerName, String share, String path, String label, String identity) {
            this.id = id; this.peerId = peerId; this.peerName = peerName;
            this.share = share; this.path = path; this.label = label; this.identity = identity;
        }
    }

    private record Item(String rel, long size) {}

    @Override public String id() { return "folderpull"; }

    @Override public String description() { return "Download a whole shared folder from another device"; }

    @Override
    public void start(Engine engine) {
        this.e = engine;
        e.registerRoute("POST", "/api/remote/pull", this::apiPull);
        e.registerRoute("POST", "/api/pulls/cancel", r -> {
            Pull p = pulls.get(Json.str(r.body, "id", ""));
            if (p == null) throw new Engine.ApiError(404, "No such download");
            p.cancel = true;
            return Json.map("ok", true);
        });
        e.registerRoute("POST", "/api/pulls/clear", r -> {
            pulls.values().removeIf(p -> p.finished);
            return Json.map("ok", true);
        });
        e.registerState("pulls", this::state);
    }

    private List<Object> state() {
        List<Pull> l = new ArrayList<>(pulls.values());
        l.sort(Comparator.comparingLong(p -> -p.started));
        List<Object> out = new ArrayList<>();
        for (Pull p : l) {
            out.add(Json.map("id", p.id, "peer", p.peerName, "name", p.label, "status", p.status, "error", p.error,
                    "dest", p.dest, "files", p.files, "doneFiles", p.doneFiles, "bytes", p.bytes,
                    "doneBytes", p.doneBytes, "finished", p.finished));
        }
        return out;
    }

    private Object apiPull(Engine.Req r) {
        String peerId = Json.str(r.body, "peerId", "");
        String share = Json.str(r.body, "share", "");
        String path = Json.str(r.body, "path", "");
        String destDir = Json.str(r.body, "dest", "");
        Peers.Peer peer = e.peers.get(peerId);
        if (peer == null) throw new Engine.ApiError(404, "Unknown device");
        if (share.isEmpty()) throw new Engine.ApiError(400, "Choose a shared folder");
        Path parent = destDir.isBlank()
                ? e.cfg.downloadDir().resolve(PathSafe.sanitize(peer.name))
                : Paths.get(destDir).toAbsolutePath().normalize();
        String label = path.isEmpty() ? share : path.substring(path.lastIndexOf('/') + 1);
        String identity = identity(peerId, share, path, parent);
        Pull p = new Pull("pull" + seq.incrementAndGet(), peerId, peer.name, share, path, label, identity);
        p.parent = parent.toAbsolutePath().normalize();
        restore(p);
        pulls.put(p.id, p);
        e.pool.submit(() -> run(p, parent));
        return Json.map("ok", true, "id", p.id);
    }

    private void run(Pull p, Path parent) {
        Path root = null;
        int[] retryDelay = {2, 5, 10};
        try {
            for (int attempt = 0; attempt <= retryDelay.length; attempt++) {
                try (SecureChannel ch = e.open(p.peerId)) {
                    if (root == null) {
                        Files.createDirectories(parent);
                        root = p.root;
                        if (root == null) root = parent.resolve(PathSafe.unique(parent, PathSafe.sanitize(p.label)));
                        root = root.toAbsolutePath().normalize();
                        if (!root.getParent().equals(parent.toAbsolutePath().normalize()) || Files.isSymbolicLink(root))
                            throw new IOException("Saved folder recovery destination is unsafe");
                        p.root = root;
                        p.dest = root.toString();
                        persist(p);
                    }
                    Files.createDirectories(root);
                    List<Item> items = new ArrayList<>();
                    List<String> emptyDirs = new ArrayList<>();
                    scan(ch, p, p.path, "", 0, items, emptyDirs);
                    p.files = items.size();
                    persist(p);
                    p.bytes = 0;
                    for (Item it : items) p.bytes += it.size();
                    for (String d : emptyDirs) Files.createDirectories(safeTarget(root, p, d));
                    p.status = attempt == 0 ? "Downloading" : "Resuming folder download";
                    p.doneFiles = 0;
                    p.doneBytes = 0;
                    for (Item it : items) {
                        if (p.cancel) throw new IOException("Cancelled");
                        fetch(ch, p, root, it);
                    }
                    p.status = "Done";
                    return;
                } catch (Exception ex) {
                    if (p.cancel) { p.status = "Cancelled"; break; }
                    if (!retryable(ex) || attempt >= retryDelay.length) throw ex;
                    p.status = "Reconnecting (attempt " + (attempt + 2) + " of " + (retryDelay.length + 1) + ")";
                    p.error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                    for (int i = 0; i < retryDelay[attempt] * 10 && !p.cancel; i++) Thread.sleep(100);
                    if (p.cancel) { p.status = "Cancelled"; break; }
                }
            }
        } catch (Exception ex) {
            if (p.cancel) p.status = "Cancelled";
            else {
                p.status = "Failed";
                p.error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                Engine.log("Folder download failed: " + p.error);
            }
        } finally {
            p.finished = true;
            if ("Done".equals(p.status) || "Cancelled".equals(p.status)) removePersisted(p);
            else persist(p);
        }
    }

    private static final long RECOVERY_TTL_MS = 7L * 24 * 60 * 60 * 1000;
    private Path recoveryFile() { return e.cfg.home.resolve("folder-pull-resumes.json"); }

    private static String identity(String peer, String share, String path, Path parent) {
        String raw = peer + "\n" + share + "\n" + path + "\n" + parent.toAbsolutePath().normalize();
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    @SuppressWarnings("unchecked")
    private synchronized void restore(Pull p) {
        Path file = recoveryFile();
        if (!Files.isRegularFile(file)) return;
        try {
            Map<String,Object> doc = Json.parseObject(Files.readString(file));
            for (Object value : Json.list(doc, "records")) {
                if (!(value instanceof Map<?,?> raw)) continue;
                Map<String,Object> m = (Map<String,Object>) raw;
                if (!p.identity.equals(Json.str(m, "identity", ""))) continue;
                if (System.currentTimeMillis() - Json.num(m, "saved", 0) > RECOVERY_TTL_MS) break;
                Path root = Paths.get(Json.str(m, "root", "")).toAbsolutePath().normalize();
                if (p.parent == null || !root.getParent().equals(p.parent) || Files.isSymbolicLink(root)) break;
                p.root = root;
                p.dest = root.toString();
                Object paths = m.get("pathMap");
                if (paths instanceof Map<?,?> map) for (var en : map.entrySet()) {
                    if (en.getKey() instanceof String k && en.getValue() instanceof String v
                            && !v.isBlank() && !v.contains("/") && !v.contains("\\")) p.pathMap.put(k, v);
                }
                Object hashes = m.get("partialHashes");
                if (hashes instanceof Map<?,?> map) for (var en : map.entrySet()) {
                    if (en.getKey() instanceof String k && en.getValue() instanceof String v && v.matches("[0-9a-fA-F]{64}")) p.partialHashes.put(k, v);
                }
                return;
            }
        } catch (Exception ex) { Engine.log("Ignoring invalid folder recovery manifest: " + ex.getMessage()); }
    }

    private synchronized void persist(Pull p) {
        if (p.root == null || p.parent == null) return;
        try {
            Path file = recoveryFile();
            List<Object> records = new ArrayList<>();
            if (Files.isRegularFile(file)) {
                try { records.addAll(Json.list(Json.parseObject(Files.readString(file)), "records")); }
                catch (Exception ignored) { }
            }
            records.removeIf(o -> o instanceof Map<?,?> m && p.identity.equals(m.get("identity")));
            records.add(Json.map("identity", p.identity, "saved", System.currentTimeMillis(), "root", p.root.toString(),
                    "pathMap", new LinkedHashMap<>(p.pathMap), "partialHashes", new LinkedHashMap<>(p.partialHashes)));
            if (records.size() > 100) records = new ArrayList<>(records.subList(records.size() - 100, records.size()));
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, Json.write(Json.map("version", 1, "records", records)), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } catch (Exception ex) { Engine.log("Could not save folder recovery state: " + ex.getMessage()); }
    }

    private synchronized void removePersisted(Pull p) {
        try {
            Path file = recoveryFile();
            if (!Files.isRegularFile(file)) return;
            List<Object> records = new ArrayList<>(Json.list(Json.parseObject(Files.readString(file)), "records"));
            records.removeIf(o -> o instanceof Map<?,?> m && p.identity.equals(m.get("identity")));
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, Json.write(Json.map("version", 1, "records", records)), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } catch (Exception ex) { Engine.log("Could not clear folder recovery state: " + ex.getMessage()); }
    }

    private static boolean retryable(Exception ex) {
        return ex instanceof java.net.SocketException || ex instanceof java.io.EOFException
                || ex instanceof java.net.SocketTimeoutException;
    }

    private static String join(String a, String b) { return a.isEmpty() ? b : a + "/" + b; }

    @SuppressWarnings("unchecked")
    private void scan(SecureChannel ch, Pull p, String remote, String rel, int depth,
                      List<Item> items, List<String> emptyDirs) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("Folder is nested too deeply");
        if (p.cancel) throw new IOException("Cancelled");
        List<Object> list = new ArrayList<>();
        int offset = 0;
        boolean hasMore;
        do {
            ch.sendJson(Json.map("op", "list", "share", p.share, "path", remote, "offset", offset, "limit", 5000));
            Map<String, Object> resp = ch.recvJson();
            if (!Json.bool(resp, "ok", false)) throw new IOException(Json.str(resp, "error", "Could not list folder"));
            List<Object> page = Json.list(resp, "items");
            list.addAll(page);
            if (!resp.containsKey("hasMore") && Json.bool(resp, "truncated", false))
                throw new IOException("The remote device needs an updated KitsuneLink version for large-folder downloads");
            hasMore = Json.bool(resp, "hasMore", false);
            if (page.isEmpty() && hasMore) throw new IOException("Remote folder pagination made no progress");
            offset += page.size();
            if (offset > 1_000_000) throw new IOException("Folder listing exceeds the safety limit");
        } while (hasMore);
        if (list.isEmpty() && !rel.isEmpty()) emptyDirs.add(rel);
        for (Object o : list) {
            Map<String, Object> m = (Map<String, Object>) o;
            String name = Json.str(m, "name", "");
            if (name.isBlank() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\"))
                throw new IOException("Remote folder contains an unsafe filename");
            String childRel = join(rel, name);
            String childRemote = join(remote, name);
            if (Json.bool(m, "dir", false)) {
                scan(ch, p, childRemote, childRel, depth + 1, items, emptyDirs);
            } else {
                if (items.size() >= MAX_FILES) throw new IOException("Too many files (limit " + MAX_FILES + ")");
                items.add(new Item(childRel, Json.num(m, "size", 0)));
                p.files = items.size();
            }
        }
    }

    private static Path safeTarget(Path root, Pull pull, String rel) throws IOException {
        return PathSafe.target(root, pull.pathMap, rel);
    }

    private static String sha256(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(path)) {
                byte[] b = new byte[1 << 16]; int n;
                while ((n = in.read(b)) >= 0) if (n > 0) md.update(b, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IOException(impossible); }
    }

    private void fetch(SecureChannel ch, Pull p, Path root, Item it) throws IOException {
        Path target = safeTarget(root, p, it.rel());
        Files.createDirectories(target.getParent());
        Path part = target.resolveSibling(target.getFileName() + ".part");

        // Ask for metadata without transferring bytes, so we can safely decide whether to skip/resume.
        ch.sendJson(Json.map("op", "read", "share", p.share, "path", join(p.path, it.rel()), "offset", 0L, "length", 0L));
        Map<String, Object> meta = ch.recvJson();
        if (!Json.bool(meta, "ok", false)) throw new IOException(it.rel() + ": " + Json.str(meta, "error", "Could not read"));
        long total = Json.num(meta, "total", -1);
        String expectedHash = Json.str(meta, "sha256", "").toLowerCase(Locale.ROOT);
        if (total < 0 || total != it.size() || !expectedHash.matches("[0-9a-f]{64}"))
            throw new IOException(it.rel() + ": remote file changed after folder scan or metadata is invalid");
        // The metadata-only read still sends an end frame.
        SecureChannel.Frame metaEnd = ch.recv();
        if (metaEnd.type() != SecureChannel.T_END) throw new IOException("Protocol error while reading file metadata");

        if (Files.exists(target)) {
            if (Files.isRegularFile(target) && Files.size(target) == total
                    && expectedHash.equalsIgnoreCase(sha256(target))) {
                p.doneFiles++;
                p.doneBytes += total;
                return;
            }
            throw new IOException(it.rel() + ": destination conflict; existing data was left untouched");
        }

        long offset = 0;
        if (Files.exists(part)) {
            if (expectedHash.equals(p.partialHashes.get(it.rel())) && Files.isRegularFile(part)
                    && Files.size(part) <= total) offset = Files.size(part);
            else Files.deleteIfExists(part);
        }
        p.partialHashes.put(it.rel(), expectedHash);
        persist(p);
        ch.sendJson(Json.map("op", "read", "share", p.share, "path", join(p.path, it.rel()), "offset", offset));
        Map<String, Object> rr = ch.recvJson();
        if (!Json.bool(rr, "ok", false)) throw new IOException(it.rel() + ": " + Json.str(rr, "error", "Could not read"));
        long expect = Json.num(rr, "length", -1);
        if (Json.num(rr, "total", -1) != total || !expectedHash.equalsIgnoreCase(Json.str(rr, "sha256", ""))
                || Json.num(rr, "offset", -1) != offset || expect != total - offset)
            throw new IOException(it.rel() + ": remote file changed during download");

        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IOException(impossible); }
        if (offset > 0) {
            try (var in = Files.newInputStream(part)) {
                byte[] b = new byte[1 << 16]; int n;
                while ((n = in.read(b)) >= 0) if (n > 0) digest.update(b, 0, n);
            }
            p.doneBytes += offset;
        }
        long got = offset;
        boolean discard = false;
        OpenOption[] opts = offset > 0
                ? new OpenOption[]{StandardOpenOption.WRITE, StandardOpenOption.APPEND}
                : new OpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE};
        try (OutputStream os = Files.newOutputStream(part, opts)) {
            while (true) {
                SecureChannel.Frame f = ch.recv();
                if (f.type() == SecureChannel.T_END) break;
                if (f.type() != SecureChannel.T_DATA) { discard = true; throw new IOException("Protocol error"); }
                got += f.body().length;
                if (got > total) { discard = true; throw new IOException("Remote file sent too much data"); }
                e.throttle.acquire(f.body().length, () -> p.cancel);
                os.write(f.body());
                digest.update(f.body());
                p.doneBytes += f.body().length;
                if (p.cancel) throw new IOException("Cancelled");
            }
        } catch (IOException ex) {
            if (discard) { Files.deleteIfExists(part); p.partialHashes.remove(it.rel()); }
            persist(p);
            throw ex; // retain a verified-identity partial file after a connection interruption
        }
        String actualHash = HexFormat.of().formatHex(digest.digest());
        if (got != total || !actualHash.equalsIgnoreCase(expectedHash)) {
            Files.deleteIfExists(part);
            p.partialHashes.remove(it.rel());
            persist(p);
            throw new IOException(it.rel() + ": SHA-256 verification failed; file was not saved");
        }
        try { Files.move(part, target); }
        catch (FileAlreadyExistsException ex) { throw new IOException(it.rel() + ": destination appeared during download; existing data was left untouched", ex); }
        p.partialHashes.remove(it.rel());
        p.doneFiles++;
        persist(p);
    }
}

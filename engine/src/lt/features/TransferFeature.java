package lt.features;

import lt.Engine;
import lt.Feature;
import lt.Json;
import lt.Peers;
import lt.Platform;
import lt.net.SecureChannel;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;

/**
 * Sending and receiving files and folders.
 *
 * Wire protocol (inside an authenticated SecureChannel):
 *   sender  -> {op:"offer", label, count, total, top:[names]}
 *   receiver-> {ok, accept:true|false, reason}          (receiver's person decides)
 *   then, per item:  {t:"dir", path}   or   {t:"file", path, size, sha256} + DATA frames + {t:"end", sha256}
 *   sender  -> {t:"done"}
 *   receiver-> {ok:true, files, bytes}
 *
 * Resume (v0.2): if a transfer breaks, the receiver keeps what it got for a while (RESUME_TTL_MS). When the sender
 * offers the same thing again (automatic retry, the "Retry" button, or just sending it again) the receiver answers
 * accept + {resume:true} without asking, and then answers every {t:"file"} with {t:"skip"} (already complete) or
 * {t:"start", offset} (continue the .part file from there). The SHA-256 at the end still covers the whole file.
 */
public final class TransferFeature implements Feature {
    static final int CHUNK = 256 * 1024;
    // Bound metadata supplied by a remote peer before creating files or retaining state.
    static final int MAX_OFFER_FILES = 100_000;
    static final int MAX_TRANSFER_ENTRIES = 200_000; // files plus directory records
    static final long MAX_OFFER_BYTES = 1L << 50; // 1 PiB; far above ordinary device transfers.
    static final int MAX_RELATIVE_PATH_BYTES = 4096;

    static void validateOffer(long count, long total) throws IOException {
        if (count < 0 || count > MAX_OFFER_FILES || total < 0 || total > MAX_OFFER_BYTES)
            throw new IOException("Protocol error: invalid transfer offer limits");
    }

    static void validateIncomingPath(String rel) throws IOException {
        if (rel == null || rel.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_RELATIVE_PATH_BYTES)
            throw new IOException("Protocol error: invalid relative path metadata");
    }

    static void validateIncomingFileMetadata(String rel, long size, long total, String hash) throws IOException {
        validateIncomingPath(rel);
        if (size < 0 || size > total || hash == null || !hash.matches("(?i)[0-9a-f]{64}"))
            throw new IOException("Protocol error: invalid file metadata");
    }

    static void validateReceivedTotals(int files, long bytes, int expectedFiles, long expectedBytes) throws IOException {
        if (files != expectedFiles || bytes != expectedBytes)
            throw new IOException("Protocol error: received file count or byte total does not match the offer");
    }

    static final long RESUME_TTL_MS = 60 * 60 * 1000L;   // how long a broken transfer can be continued
    static final int MAX_ATTEMPTS = 5;                   // 1 try + 4 automatic retries
    static final int[] RETRY_DELAY_S = {3, 6, 10, 15};

    /** An error that retrying will not fix (the other side said no, protocol problem, unreadable file...). */
    static final class Fatal extends IOException {
        Fatal(String m) { super(m); }
    }

    private Engine e;
    private SendQueue queue;
    private final List<Transfer> transfers = new CopyOnWriteArrayList<>();
    private final Map<String, Incoming> incoming = new ConcurrentHashMap<>();
    private final Map<String, Resume> resumes = new ConcurrentHashMap<>();

    @Override public String id() { return "transfer"; }

    @Override public String description() { return "Send and receive files and folders"; }

    @Override public void stop() {
        long expiry = System.currentTimeMillis() + RESUME_TTL_MS;
        for (Resume r : resumes.values()) if (r.active != null && r.active.active()) r.expires = expiry;
        persistResumes();
    }

    @Override
    public void start(Engine engine) {
        this.e = engine;
        this.queue = new SendQueue(e.cfg);
        loadResumes();
        e.registerOp("offer", this::handleOffer);
        e.registerRoute("POST", "/api/send", this::apiSend);
        e.registerRoute("POST", "/api/send/all", this::apiSendAll);
        e.registerRoute("POST", "/api/incoming/decide", this::apiDecide);
        e.registerRoute("POST", "/api/transfers/cancel", this::apiCancel);
        e.registerRoute("POST", "/api/transfers/first", r -> {
            if (!queue.toFront(Json.str(r.body, "id", ""))) throw new Engine.ApiError(400, "That transfer isn't waiting in the queue");
            return Json.map("ok", true);
        });
        e.registerRoute("POST", "/api/transfers/retry", this::apiRetry);
        e.scheduler.scheduleWithFixedDelay(this::cleanupResumes, 5, 5, TimeUnit.MINUTES);
        e.registerRoute("POST", "/api/transfers/clear", r -> {
            transfers.removeIf(t -> t.finished > 0);
            return Json.map("ok", true);
        });
        e.registerState("transfers", () -> {
            List<Object> l = new ArrayList<>();
            for (Transfer t : transfers) l.add(t.toMap());
            return l;
        });
        e.registerState("incoming", () -> {
            List<Object> l = new ArrayList<>();
            for (Incoming i : incoming.values()) l.add(i.toMap());
            return l;
        });
    }

    // ================= data =================

    static final class Transfer {
        final String id = UUID.randomUUID().toString().substring(0, 8);
        final String direction, peerId, peerName;
        final long created = System.currentTimeMillis();
        volatile String label = "", status = "pending", error = "", current = "", savedTo = "";
        volatile long total, done, finished;
        volatile int files, filesDone, duplicates;
        volatile double speed;
        volatile boolean cancelled, encrypted;
        volatile SecureChannel ch;
        volatile List<Path> sendPaths;
        volatile int attempt = 1;
        volatile int queuePos;
        private long lastT, lastB;

        Transfer(String direction, String peerId, String peerName) {
            this.direction = direction;
            this.peerId = peerId;
            this.peerName = peerName;
        }

        synchronized void add(long n) {
            done += n;
            long now = System.nanoTime();
            if (lastT == 0) { lastT = now; lastB = done - n; }
            long dt = now - lastT;
            if (dt >= 300_000_000L) {
                double inst = (done - lastB) * 1e9 / dt;
                speed = speed == 0 ? inst : speed * 0.6 + inst * 0.4;
                lastT = now;
                lastB = done;
            }
        }

        /** Count bytes that did not need to be sent again (already on the other side). */
        synchronized void credit(long n) {
            done += n;
            lastT = 0;
        }

        synchronized void resetProgress() {
            done = 0;
            filesDone = 0;
            speed = 0;
            lastT = 0;
            lastB = 0;
        }

        void finish() {
            speed = 0;
            finished = System.currentTimeMillis();
        }

        void cancel() {
            cancelled = true;
            SecureChannel c = ch;
            if (c != null) c.close();
        }

        boolean active() { return finished == 0; }

        Map<String, Object> toMap() {
            long end = finished > 0 ? finished : System.currentTimeMillis();
            long elapsed = Math.max(1, end - created);
            return Json.map(
                    "id", id, "direction", direction, "peerId", peerId, "peerName", peerName,
                    "label", label, "status", status, "error", error, "current", current,
                    "total", total, "done", done, "files", files, "filesDone", filesDone, "duplicates", duplicates,
                    "speed", speed, "avgSpeed", done * 1000.0 / elapsed,
                    "encrypted", encrypted, "created", created, "finished", finished, "attempt", attempt, "queuePos", queuePos,
                    "canRetry", direction.equals("send") && finished > 0 && sendPaths != null
                            && (status.equals("failed") || status.equals("cancelled")));
        }
    }

    static final class Incoming {
        final String id, peerId, peerName, host, label;
        final int count;
        final long total;
        final List<Object> top;
        final CompletableFuture<Boolean> decision = new CompletableFuture<>();

        Incoming(String id, String peerId, String peerName, String host, String label, int count, long total, List<Object> top) {
            this.id = id; this.peerId = peerId; this.peerName = peerName; this.host = host;
            this.label = label; this.count = count; this.total = total; this.top = top;
        }

        Map<String, Object> toMap() {
            return Json.map("id", id, "peerId", peerId, "peerName", peerName, "host", host,
                    "label", label, "count", count, "total", total, "top", top);
        }
    }

    /** What the receiver remembers about a transfer that broke, so it can be continued. */
    static final class Resume {
        final Path base;
        final String organization;
        final Map<String, String> topMap = new HashMap<>();   // top-level names chosen on the first try
        final Map<String, Long> done = new HashMap<>();       // files that arrived complete (path -> size)
        final Map<String, String> doneHashes = new HashMap<>(); // verified content identity for completed files
        final Map<String, String> partialHashes = new HashMap<>(); // expected identity for resumable .part files
        final Set<Path> parts = ConcurrentHashMap.newKeySet(); // .part files that may be left over
        volatile Transfer active;
        volatile long expires = Long.MAX_VALUE;

        Resume(Path base) { this(base, "sender"); }
        Resume(Path base, String organization) {
            this.base = base;
            this.organization = Set.of("sender", "type", "flat").contains(organization) ? organization : "sender";
        }

        boolean canReuseCompleted(String rel, long size, String expectedHash, Path destination) throws IOException, NoSuchAlgorithmException {
            Long oldSize = done.get(rel);
            return expectedHash != null && expectedHash.matches("[0-9a-fA-F]{64}")
                    && oldSize != null && oldSize == size
                    && expectedHash.equalsIgnoreCase(doneHashes.get(rel))
                    && Files.isRegularFile(destination) && Files.size(destination) == size
                    && expectedHash.equalsIgnoreCase(sha256(destination));
        }

        long resumableOffset(String rel, long size, String expectedHash, Path partial) throws IOException {
            if (expectedHash == null || !expectedHash.matches("[0-9a-fA-F]{64}")
                    || !expectedHash.equalsIgnoreCase(partialHashes.get(rel)) || !Files.isRegularFile(partial)) {
                Files.deleteIfExists(partial);
                return 0;
            }
            long have = Files.size(partial);
            if (have > size) {
                Files.deleteIfExists(partial);
                return 0;
            }
            return have;
        }
    }

    private void cleanupResumes() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Resume> en : resumes.entrySet()) {
            Resume ri = en.getValue();
            Transfer a = ri.active;
            if ((a != null && a.active()) || now < ri.expires) continue;
            dropResume(en.getKey(), ri);
        }
    }

    private void dropResume(String key, Resume ri) {
        resumes.remove(key, ri);
        for (Path p : ri.parts) {
            try { Files.deleteIfExists(p); } catch (IOException ignored) { }
        }
        persistResumes();
    }

    /** Resume metadata is stored separately from settings and contains only receiver-owned paths. */
    private Path resumeFile() { return e.cfg.home.resolve("transfer-resumes.json"); }

    private synchronized void persistResumes() {
        if (e == null) return;
        List<Object> saved = new ArrayList<>();
        for (Map.Entry<String, Resume> entry : resumes.entrySet()) {
            Resume r = entry.getValue();
            long savedExpiry = r.active != null && r.active.active()
                    ? System.currentTimeMillis() + RESUME_TTL_MS : r.expires;
            saved.add(Json.map("key", entry.getKey(), "base", r.base.toString(), "organization", r.organization, "expires", savedExpiry,
                    "topMap", new LinkedHashMap<>(r.topMap), "done", new LinkedHashMap<>(r.done),
                    "doneHashes", new LinkedHashMap<>(r.doneHashes),
                    "partialHashes", new LinkedHashMap<>(r.partialHashes)));
        }
        Path file = resumeFile();
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(tmp, Json.write(Json.map("version", 1, "items", saved)), java.nio.charset.StandardCharsets.UTF_8);
            try { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } catch (Exception ex) {
            Engine.log("Could not persist transfer recovery state: " + ex);
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }

    @SuppressWarnings("unchecked")
    private void loadResumes() {
        Path file = resumeFile();
        if (!Files.isRegularFile(file)) return;
        try {
            Map<String, Object> root = Json.parseObject(Files.readString(file, java.nio.charset.StandardCharsets.UTF_8));
            if (Json.num(root, "version", 0) != 1) throw new IOException("Unsupported recovery manifest version");
            Path downloads = e.cfg.downloadDir().toAbsolutePath().normalize();
            long now = System.currentTimeMillis();
            for (Object item : Json.list(root, "items")) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                Map<String, Object> m = (Map<String, Object>) raw;
                String key = Json.str(m, "key", "");
                Path base = Paths.get(Json.str(m, "base", "")).toAbsolutePath().normalize();
                long expires = Json.num(m, "expires", 0);
                // Restrict recovery roots to direct children of the configured download directory.
                if (key.isBlank() || expires <= now || !downloads.equals(base.getParent())) continue;
                Resume r = new Resume(base, Json.str(m, "organization", "sender"));
                r.expires = expires;
                copyStringMap(m.get("topMap"), r.topMap);
                copyLongMap(m.get("done"), r.done);
                copyStringMap(m.get("doneHashes"), r.doneHashes);
                copyStringMap(m.get("partialHashes"), r.partialHashes);
                // Rebuild partial-file references from validated relative paths; never trust saved absolute paths.
                for (String rel : new ArrayList<>(r.partialHashes.keySet())) {
                    try {
                        Path target = PathSafe.target(base, r.topMap, rel);
                        Path part = target.resolveSibling(target.getFileName() + ".part");
                        if (part.normalize().startsWith(base) && Files.isRegularFile(part)
                                && r.partialHashes.get(rel).matches("[0-9a-fA-F]{64}")) r.parts.add(part);
                        else r.partialHashes.remove(rel);
                    } catch (Exception ignored) { r.partialHashes.remove(rel); }
                }
                resumes.putIfAbsent(key, r);
            }
            persistResumes(); // rewrite a clean manifest, dropping expired or invalid entries
            Engine.log("Loaded " + resumes.size() + " recoverable transfer record(s)");
        } catch (Exception ex) {
            Engine.log("Ignoring unreadable transfer recovery manifest: " + ex);
        }
    }

    private static void copyStringMap(Object value, Map<String, String> target) {
        if (value instanceof Map<?, ?> map) for (Map.Entry<?, ?> en : map.entrySet())
            if (en.getKey() instanceof String k && en.getValue() instanceof String v && k.length() <= 4096 && v.length() <= 200 && !v.contains("/") && !v.contains("\\")) target.put(k, v);
    }

    private static void copyLongMap(Object value, Map<String, Long> target) {
        if (value instanceof Map<?, ?> map) for (Map.Entry<?, ?> en : map.entrySet())
            if (en.getKey() instanceof String k && en.getValue() instanceof Number n && k.length() <= 4096 && n.longValue() >= 0) target.put(k, n.longValue());
    }

    /** A transfer reached its end (done, failed, declined or cancelled): save it to the history and tell the person. */
    private void finished(Transfer t) {
        try {
            if (!t.status.equals("done") && !t.status.equals("failed") && !t.status.equals("declined") && !t.status.equals("cancelled"))
                return;
            e.history.add(Json.map(
                    "id", t.id, "direction", t.direction, "peerId", t.peerId, "peerName", t.peerName,
                    "label", t.label, "status", t.status, "error", t.error,
                    "files", t.files, "filesDone", t.filesDone, "total", t.total, "done", t.done,
                    "created", t.created, "finished", t.finished, "encrypted", t.encrypted, "savedTo", t.savedTo));
            boolean send = t.direction.equals("send");
            String what = t.label.isEmpty() ? "files" : t.label;
            switch (t.status) {
                case "done" -> e.notifyUser(send ? "Sent to " + t.peerName : "Received from " + t.peerName,
                        what + " (" + t.files + (t.files == 1 ? " file, " : " files, ") + Platform.fmtBytes(t.total) + ")", false);
                case "declined" -> { if (send) e.notifyUser(t.peerName + " declined", what, true); }
                case "failed" -> { // the sender retries by itself, so only the sending side reports a final failure
                    if (send) e.notifyUser("Could not send to " + t.peerName, what + ": " + t.error, true);
                }
                default -> { }
            }
        } catch (Throwable ex) {
            Engine.log("Could not record history: " + ex);
        }
    }

    private void remember(Transfer t) {
        transfers.add(t);
        // keep the list from growing forever: drop the oldest finished ones beyond 100
        if (transfers.size() > 100) {
            for (Transfer old : transfers) {
                if (!old.active()) { transfers.remove(old); break; }
            }
        }
    }

    // ================= window API =================

    private Object apiSend(Engine.Req r) {
        String peerId = Json.str(r.body, "peerId", "");
        List<Path> paths = new ArrayList<>();
        for (Object o : Json.list(r.body, "paths")) if (o instanceof String s && !s.isBlank()) paths.add(Paths.get(s));
        if (paths.isEmpty()) throw new Engine.ApiError(400, "Nothing to send");
        for (Path p : paths) if (!Files.exists(p)) throw new Engine.ApiError(400, "Not found: " + p);
        Peers.Peer peer = e.peers.get(peerId);
        if (peer == null) throw new Engine.ApiError(404, "Unknown device");
        if (e.cfg.peerCode(peerId) == null) throw new Engine.ApiError(409, "needs_code");
        Transfer t = new Transfer("send", peerId, peer.name);
        remember(t);
        e.pool.submit(() -> runSend(t, paths));
        return Json.map("id", t.id);
    }

    private Object apiSendAll(Engine.Req r) {
        List<Path> paths = new ArrayList<>();
        for (Object o : Json.list(r.body, "paths")) if (o instanceof String value && !value.isBlank()) paths.add(Paths.get(value));
        if (paths.isEmpty()) throw new Engine.ApiError(400, "Nothing to send");
        for (Path path : paths) if (!Files.exists(path)) throw new Engine.ApiError(400, "Not found: " + path);
        List<Object> queued = new ArrayList<>();
        for (Peers.Peer peer : e.peers.all()) {
            if (!e.peers.online(peer) || e.cfg.peerCode(peer.id) == null || e.cfg.peerBlocked(peer.id)) continue;
            Transfer transfer = new Transfer("send", peer.id, peer.name);
            transfer.label = paths.size() == 1 ? (paths.get(0).getFileName() == null ? paths.get(0).toString() : paths.get(0).getFileName().toString()) : paths.size() + " items";
            transfer.sendPaths = List.copyOf(paths);
            remember(transfer);
            e.pool.submit(() -> runSend(transfer, paths));
            queued.add(Json.map("id", transfer.id, "peerId", peer.id, "peerName", peer.name));
        }
        if (queued.isEmpty()) throw new Engine.ApiError(409, "No paired devices are online");
        return Json.map("ok", true, "queued", queued.size(), "transfers", queued);
    }

    private Object apiDecide(Engine.Req r) {
        Incoming inc = incoming.get(Json.str(r.body, "id", ""));
        if (inc == null) throw new Engine.ApiError(404, "That request is no longer waiting");
        inc.decision.complete(Json.bool(r.body, "accept", false));
        return Json.map("ok", true);
    }

    private Object apiCancel(Engine.Req r) {
        String id = Json.str(r.body, "id", "");
        for (Transfer t : transfers) {
            if (!t.id.equals(id) || !t.active()) continue;
            Incoming inc = incoming.get(id);
            if (inc != null) inc.decision.complete(false);
            t.cancel();
            return Json.map("ok", true);
        }
        throw new Engine.ApiError(404, "No such transfer");
    }

    private Object apiRetry(Engine.Req r) {
        String id = Json.str(r.body, "id", "");
        for (Transfer t : transfers) {
            if (!t.id.equals(id)) continue;
            if (!t.toMap().get("canRetry").equals(Boolean.TRUE)) throw new Engine.ApiError(400, "That transfer can't be retried");
            Transfer nt = new Transfer("send", t.peerId, t.peerName);
            nt.sendPaths = t.sendPaths;
            remember(nt);
            transfers.remove(t);
            e.pool.submit(() -> runSend(nt, nt.sendPaths));
            return Json.map("id", nt.id);
        }
        throw new Engine.ApiError(404, "No such transfer");
    }

    // ================= sending =================

    private static final class Entry {
        Path abs;
        String rel;
        boolean dir;
        long size;
    }

    private void fail(Transfer t, Throwable ex) {
        if (t.cancelled) { t.status = "cancelled"; return; }
        t.status = "failed";
        t.error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        if (ex instanceof java.net.SocketException || ex instanceof EOFException || ex instanceof java.net.SocketTimeoutException)
            t.error = "The connection to " + t.peerName + " was lost (" + t.error + ")";
        Engine.log("Transfer " + t.id + " failed: " + t.error);
    }

    private void runSend(Transfer t, List<Path> paths) {
        t.sendPaths = paths;
        boolean slot = false;
        try {
            t.status = "queued";
            if (!queue.acquire(t.id, () -> t.cancelled, p -> t.queuePos = p)) throw new IOException("Cancelled");
            slot = true;
            t.queuePos = 0;
            t.status = "scanning";
            List<Entry> entries = scan(paths, t);
            long total = 0;
            int files = 0;
            Set<String> tops = new LinkedHashSet<>();
            for (Entry en : entries) {
                if (!en.dir) { total += en.size; files++; }
                tops.add(en.rel.contains("/") ? en.rel.substring(0, en.rel.indexOf('/')) : en.rel);
            }
            t.total = total;
            t.files = files;
            t.label = tops.size() == 1 ? tops.iterator().next() : tops.size() + " items";
            List<Object> topList = new ArrayList<>();
            for (String s : tops) { if (topList.size() >= 10) break; topList.add(s.length() > 120 ? s.substring(0, 120) : s); }
            if (t.cancelled) throw new IOException("Cancelled");

            for (int attempt = 1; ; attempt++) {
                t.attempt = attempt;
                try {
                    sendAttempt(t, entries, topList);
                    break; // done, or declined
                } catch (Exception ex) {
                    if (t.cancelled || attempt >= MAX_ATTEMPTS || !retryable(ex)) throw ex;
                    int wait = RETRY_DELAY_S[Math.min(attempt - 1, RETRY_DELAY_S.length - 1)];
                    Engine.log("Transfer " + t.id + " interrupted (" + ex.getMessage() + "), retrying in " + wait + "s");
                    t.status = "retrying";
                    t.error = "attempt " + (attempt + 1) + " of " + MAX_ATTEMPTS;
                    t.speed = 0;
                    for (int i = 0; i < wait * 10 && !t.cancelled; i++) Thread.sleep(100);
                    if (t.cancelled) throw new IOException("Cancelled");
                }
            }
        } catch (Exception ex) {
            fail(t, ex);
        } finally {
            if (slot) queue.release();
            t.finish();
            finished(t);
        }
    }

    /** A dropped connection is worth another try; a "no" from the other side or a broken file is not. */
    private static boolean retryable(Exception ex) {
        if (ex instanceof Engine.ApiError a) return a.status == 502; // 502 = could not reach the device
        if (ex instanceof Fatal) return false;
        return ex instanceof IOException;
    }

    /** One connection: offer, then send everything (or only what is missing, when the receiver is resuming). */
    private void sendAttempt(Transfer t, List<Entry> entries, List<Object> topList) throws Exception {
        t.resetProgress();
        t.error = "";
        t.current = "";
        t.status = "connecting";
        try (SecureChannel ch = e.open(t.peerId)) {
            t.ch = ch;
            t.encrypted = ch.encrypted;
            if (t.cancelled) throw new IOException("Cancelled");

            t.status = "waiting"; // for the other person to accept
            ch.setReadTimeout(150_000);
            ch.sendJson(Json.map("op", "offer", "label", t.label, "count", t.files, "total", t.total, "top", topList));
            Map<String, Object> resp = ch.recvJson();
            if (!Json.bool(resp, "ok", false)) throw new Fatal(Json.str(resp, "error", "The other device refused"));
            if (!Json.bool(resp, "accept", false)) {
                t.status = "declined";
                t.error = Json.str(resp, "reason", "Declined");
                return;
            }
            boolean resumed = Json.bool(resp, "resume", false);

            ch.setReadTimeout(60_000);
            t.status = "running";
            byte[] buf = new byte[CHUNK];
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Entry en : entries) {
                if (t.cancelled) throw new IOException("Cancelled");
                if (en.dir) {
                    ch.sendJson(Json.map("t", "dir", "path", en.rel));
                    continue;
                }
                t.current = en.rel;
                String sourceHash = sha256(en.abs);
                ch.sendJson(Json.map("t", "file", "path", en.rel, "size", en.size, "sha256", sourceHash));
                long offset = 0;
                if (resumed) {
                    Map<String, Object> r = ch.recvJson();
                    String rt = Json.str(r, "t", "");
                    if (rt.equals("skip")) { // already arrived complete on an earlier try
                        t.credit(en.size);
                        t.filesDone++;
                        continue;
                    }
                    if (!rt.equals("start")) throw new Fatal(Json.str(r, "error", "Protocol error: expected start"));
                    offset = Json.num(r, "offset", 0);
                    if (offset < 0 || offset > en.size) throw new Fatal("Protocol error: bad resume offset");
                }
                md.reset();
                long sent = 0;
                try (InputStream in = Files.newInputStream(en.abs)) {
                    while (sent < offset) { // the part the other side already has still goes into the checksum
                        int n = in.read(buf, 0, (int) Math.min(buf.length, offset - sent));
                        if (n < 0) throw new Fatal("This file changed while sending: " + en.rel);
                        md.update(buf, 0, n);
                        sent += n;
                    }
                    if (offset > 0) t.credit(offset);
                    while (sent < en.size) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, en.size - sent));
                        if (n < 0) throw new Fatal("This file changed while sending: " + en.rel);
                        md.update(buf, 0, n);
                        e.throttle.acquire(n, () -> t.cancelled);
                        ch.send(SecureChannel.T_DATA, buf, 0, n);
                        sent += n;
                        t.add(n);
                    }
                } catch (AccessDeniedException | NoSuchFileException ex) {
                    throw new Fatal("Can't read " + en.rel + " (" + ex.getClass().getSimpleName() + ")");
                }
                String sentHash = HexFormat.of().formatHex(md.digest());
                if (!sourceHash.equals(sentHash)) throw new Fatal("This file changed while sending: " + en.rel);
                ch.sendJson(Json.map("t", "end", "sha256", sentHash));
                t.filesDone++;
            }
            ch.sendJson(Json.map("t", "done"));
            Map<String, Object> fin = ch.recvJson();
            if (!Json.bool(fin, "ok", false)) throw new Fatal(Json.str(fin, "error", "The other device reported an error"));
            t.status = "done";
        }
    }

    private List<Entry> scan(List<Path> roots, Transfer t) throws IOException {
        List<Entry> out = new ArrayList<>();
        Set<String> usedTops = new HashSet<>();
        for (Path root : roots) {
            Path abs = root.toAbsolutePath().normalize();
            String top = abs.getFileName() == null ? "Drive" : abs.getFileName().toString();
            String name = top;
            for (int i = 2; !usedTops.add(name); i++) name = top + " (" + i + ")";
            final String topName = name;

            if (Files.isDirectory(abs)) {
                final Path real = abs.toRealPath();
                Files.walkFileTree(real, new SimpleFileVisitor<Path>() {
                    String rel(Path p) {
                        Path r = real.relativize(p);
                        String s = r.toString().replace(File.separatorChar, '/');
                        return s.isEmpty() ? topName : topName + "/" + s;
                    }

                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                        if (t.cancelled) return FileVisitResult.TERMINATE;
                        Entry en = new Entry();
                        en.abs = dir; en.rel = rel(dir); en.dir = true;
                        out.add(en);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        if (t.cancelled) return FileVisitResult.TERMINATE;
                        if (a.isRegularFile()) { // skips symlinks and special files
                            Entry en = new Entry();
                            en.abs = f; en.rel = rel(f); en.size = a.size();
                            out.add(en);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path f, IOException ex) throws IOException {
                        throw new IOException("Cannot scan " + f + ": " + ex.getMessage(), ex);
                    }
                });
            } else if (Files.isRegularFile(abs)) {
                Entry en = new Entry();
                en.abs = abs; en.rel = topName; en.size = Files.size(abs);
                out.add(en);
            }
        }
        if (out.isEmpty()) throw new IOException("Nothing to send");
        return out;
    }

    /** Commit a fully verified incoming file without ever replacing an existing destination. */
    static void commitVerifiedPart(Path part, Path destination) throws IOException {
        // Deliberately omit REPLACE_EXISTING: a file created after path allocation must be preserved.
        // The .part file remains available for diagnosis/retry if the destination has a conflict.
        Files.move(part, destination);
    }

    static String sha256(Path path) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(Files.newInputStream(path))) {
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) >= 0) if (n > 0) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static boolean isDuplicateFile(Path existing, long expectedSize, String expectedHash) throws IOException, NoSuchAlgorithmException {
        return expectedHash != null && expectedHash.matches("[0-9a-fA-F]{64}")
                && Files.isRegularFile(existing) && Files.size(existing) == expectedSize
                && expectedHash.equalsIgnoreCase(sha256(existing));
    }

    // ================= receiving =================

    private void handleOffer(Engine.Session s, Map<String, Object> req) throws Exception {
        SecureChannel ch = s.ch;
        String peerName = ch.peerName == null ? "Unknown" : lt.Config.cleanName(ch.peerName, "Unknown");
        long rawCount = Json.num(req, "count", -1);
        long total = Json.num(req, "total", -1);
        validateOffer(rawCount, total);
        int count = (int) rawCount;
        String label = lt.Config.cleanName(Json.str(req, "label", "files"), "files");
        List<Object> top = new ArrayList<>();
        for (Object o : Json.list(req, "top")) {
            if (top.size() >= 10) break;
            if (o instanceof String str) top.add(lt.Config.cleanName(str, "?"));
        }

        // Is this the same thing a device already sent us (and that broke half way)? Then continue it.
        String key = ch.peerId + "|" + label + "|" + count + "|" + total;
        Resume ri = resumes.get(key);
        if (ri != null) {
            Transfer a = ri.active;
            boolean running = a != null && a.active();
            if (!running && System.currentTimeMillis() > ri.expires) {
                dropResume(key, ri);
                ri = null;
            }
        }
        boolean resuming = ri != null;

        Transfer t = new Transfer("receive", ch.peerId, peerName);
        t.label = label;
        t.total = total;
        t.files = count;
        t.encrypted = ch.encrypted;
        t.status = "waiting";
        t.ch = ch;
        remember(t);

        try {
            if (!e.cfg.peerPermission(ch.peerId, "allowReceive")) {
                ch.sendJson(Json.map("ok", true, "accept", false, "reason", "This device is not permitted to send files here"));
                t.status = "declined";
                t.error = "Blocked by this device's permissions";
                return;
            }
            boolean accept;
            String reason = "";
            if (resuming || e.cfg.peerAutoAccept(ch.peerId)) {
                accept = true;
            } else {
                Incoming inc = new Incoming(t.id, ch.peerId, peerName, s.remoteIp, label, count, total, top);
                incoming.put(inc.id, inc);
                e.notifyUser("Incoming from " + peerName,
                        label + " (" + count + (count == 1 ? " file, " : " files, ") + Platform.fmtBytes(total)
                                + "). Open KitsuneLink to accept or decline.", false);
                try {
                    accept = inc.decision.get(120, TimeUnit.SECONDS);
                } catch (TimeoutException ex) {
                    accept = false;
                    reason = "No answer from " + e.cfg.deviceName();
                } finally {
                    incoming.remove(inc.id);
                }
            }
            if (!accept) {
                ch.sendJson(Json.map("ok", true, "accept", false,
                        "reason", reason.isEmpty() ? "Declined by " + e.cfg.deviceName() : reason));
                t.status = t.cancelled ? "cancelled" : "declined";
                return;
            }

            if (resuming) {
                // The old connection may be dead but not noticed yet: stop it so two writers never share a file.
                Transfer prev = ri.active;
                if (prev != null && prev.active()) {
                    prev.cancel();
                    for (int i = 0; i < 50 && prev.active(); i++) Thread.sleep(100);
                }
                if (prev != null) transfers.remove(prev);
            } else {
                String organization = e.cfg.receiveOrganization();
                Path root = e.cfg.downloadDir();
                Path base = (organization.equals("sender") ? root.resolve(PathSafe.sanitize(peerName))
                        : organization.equals("type") ? root.resolve("By file type") : root)
                        .toAbsolutePath().normalize();
                Files.createDirectories(base);
                ri = new Resume(base, organization);
                resumes.put(key, ri);
            }
            ri.active = t;
            t.savedTo = ri.base.toString();
            ri.expires = Long.MAX_VALUE;
            persistResumes();
            ch.sendJson(Json.map("ok", true, "accept", true, "resume", resuming));
            t.status = "running";
            receiveItems(ch, t, ri, resuming);
            t.status = "done";
            resumes.remove(key, ri);
            persistResumes();
        } catch (Exception ex) {
            fail(t, ex);
            if (ri != null) {
                ri.expires = System.currentTimeMillis() + RESUME_TTL_MS; // keep what we have for a while
                persistResumes();
            }
            if (!t.cancelled) {
                try { ch.sendJson(Json.map("ok", false, "error", String.valueOf(ex.getMessage()))); } catch (IOException ignored) { }
            }
        } finally {
            t.finish();
            finished(t);
        }
    }

    static String categoryForFileName(String relativePath) {
        String name = relativePath == null ? "" : relativePath.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        return switch (ext) {
            case "png", "jpg", "jpeg", "gif", "webp", "bmp", "tif", "tiff", "heic", "svg" -> "Images";
            case "mp4", "mkv", "mov", "avi", "webm", "m4v" -> "Videos";
            case "mp3", "wav", "flac", "aac", "ogg", "m4a", "opus" -> "Audio";
            case "pdf", "doc", "docx", "odt", "rtf", "txt", "md", "xls", "xlsx", "ppt", "pptx" -> "Documents";
            case "zip", "7z", "rar", "tar", "gz", "bz2", "xz" -> "Archives";
            default -> "Other";
        };
    }

    private void receiveItems(SecureChannel ch, Transfer t, Resume ri, boolean resuming) throws IOException, NoSuchAlgorithmException {
        Path base = ri.base;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long bytes = 0;
        int files = 0;
        int entries = 0;
        while (true) {
            if (t.cancelled) throw new IOException("Cancelled");
            Map<String, Object> m = ch.recvJson();
            String type = Json.str(m, "t", "");
            if (type.equals("done")) break;
            if (type.equals("dir")) {
                String directory = Json.str(m, "path", "");
                validateIncomingPath(directory);
                if (++entries > MAX_TRANSFER_ENTRIES) throw new IOException("Protocol error: too many transfer entries");
                Files.createDirectories(PathSafe.target(base, ri.topMap, directory));
                continue;
            }
            if (!type.equals("file")) throw new IOException("Protocol error");
            if (++entries > MAX_TRANSFER_ENTRIES) throw new IOException("Protocol error: too many transfer entries");

            String rel = Json.str(m, "path", "");
            long size = Json.num(m, "size", -1);
            String expectedHash = Json.str(m, "sha256", "").toLowerCase(Locale.ROOT);
            validateIncomingFileMetadata(rel, size, t.total, expectedHash);
            if (files >= t.files || bytes > t.total - size)
                throw new IOException("Protocol error: transfer exceeds its declared file count or byte total");
            boolean hasIdentity = true;
            Path destinationRoot = ri.organization.equals("type")
                    ? base.resolve(categoryForFileName(rel)) : base;
            Path dest = PathSafe.target(destinationRoot, ri.topMap, rel);
            Files.createDirectories(dest.getParent());
            Path part = dest.resolveSibling(dest.getFileName() + ".part");
            t.current = rel;

            long offset = 0;
            if (resuming && hasIdentity && ri.canReuseCompleted(rel, size, expectedHash, dest)) {
                ch.sendJson(Json.map("t", "skip"));
                t.credit(size);
                t.filesDone++;
                files++;
                bytes += size;
                continue;
            }
            if (hasIdentity) ri.partialHashes.put(rel, expectedHash);
            else ri.partialHashes.remove(rel);
            persistResumes(); // commit identity and path mapping before writing bytes
            if (resuming) {
                if (Files.exists(part)) offset = ri.resumableOffset(rel, size, hasIdentity ? expectedHash : "", part);
                ch.sendJson(Json.map("t", "start", "offset", offset));
            }

            md.reset();
            long got = offset;
            boolean ok = false, discard = false;
            ri.parts.add(part);
            try {
                if (offset > 0) { // the bytes we already have still count towards the checksum
                    try (InputStream in = Files.newInputStream(part)) {
                        byte[] b = new byte[1 << 16];
                        long left = offset;
                        while (left > 0) {
                            int n = in.read(b, 0, (int) Math.min(b.length, left));
                            if (n < 0) throw new IOException("A partly received file changed on disk: " + rel);
                            md.update(b, 0, n);
                            left -= n;
                        }
                    }
                    t.credit(offset);
                }
                OpenOption[] opts = offset > 0
                        ? new OpenOption[]{StandardOpenOption.WRITE, StandardOpenOption.APPEND}
                        : new OpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE};
                try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(part, opts), 1 << 16)) {
                    while (got < size) {
                        SecureChannel.Frame f = ch.recv();
                        if (f.type() != SecureChannel.T_DATA) { discard = true; throw new IOException("Protocol error: expected file data"); }
                        got += f.body().length;
                        if (got > size) { discard = true; throw new IOException("Protocol error: too much data"); }
                        md.update(f.body());
                        o.write(f.body());
                        t.add(f.body().length);
                    }
                }
                Map<String, Object> end = ch.recvJson();
                if (!"end".equals(end.get("t"))) { discard = true; throw new IOException("Protocol error: missing end of file"); }
                String want = Json.str(end, "sha256", "");
                String receivedHash = HexFormat.of().formatHex(md.digest());
                if (!receivedHash.equalsIgnoreCase(want) || (hasIdentity && !receivedHash.equals(expectedHash))) {
                    discard = true; // next try starts this file from zero
                    throw new IOException("File arrived damaged or changed during transfer (checksum mismatch): " + rel);
                }
                if (isDuplicateFile(dest, size, receivedHash)) {
                    Files.deleteIfExists(part);
                    t.duplicates++;
                } else {
                    commitVerifiedPart(part, dest);
                }
                ok = true;
            } finally {
                // On a dropped connection the .part file stays, so the next try can continue from it.
                if (!ok && discard) Files.deleteIfExists(part);
            }
            ri.parts.remove(part);
            ri.partialHashes.remove(rel);
            ri.done.put(rel, size);
            if (hasIdentity) ri.doneHashes.put(rel, expectedHash);
            persistResumes();
            t.filesDone++;
            files++;
            bytes += size;
        }
        validateReceivedTotals(files, bytes, t.files, t.total);
        ch.sendJson(Json.map("ok", true, "files", files, "bytes", bytes));
    }
}

package lt;

import com.sun.net.httpserver.HttpExchange;
import lt.api.ApiServer;
import lt.net.SecureChannel;
import lt.net.Server;
import lt.net.PeerCandidate;
import lt.net.SignedPeerAnnouncement;
import lt.net.RendezvousClient;
import lt.net.NetworkInvitation;
import lt.net.StunCandidateGatherer;
import lt.net.UdpPathProbe;
import lt.net.PeerTransport;
import lt.net.DirectTransportProvider;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** The core: holds settings, known devices, and the plug-in points features hook into. */
public final class Engine {
    public static final String VERSION = "1.1.0";
    private final long startedAtMillis = System.currentTimeMillis();

    // ---------- plug-in point types ----------

    /** A request from another device (over the secure channel). Read from s.ch, answer on s.ch. */
    @FunctionalInterface
    public interface Op { void handle(Session s, Map<String, Object> req) throws Exception; }

    /** An HTTP endpoint for the desktop window. Return a Map/List to be sent as JSON. */
    @FunctionalInterface
    public interface Route { Object handle(Req r) throws Exception; }

    /** Like Route, but writes the HTTP response itself (used for streaming files). */
    @FunctionalInterface
    public interface RawRoute { void handle(Req r, HttpExchange ex) throws Exception; }

    /** Shows a desktop notification (set by the tray feature). */
    @FunctionalInterface
    public interface Notifier { void show(String title, String text, boolean error); }

    public static final class Session {
        public final SecureChannel ch;
        public final String remoteIp;
        public Session(SecureChannel ch, String remoteIp) { this.ch = ch; this.remoteIp = remoteIp; }
    }

    public static final class Req {
        public String method, path;
        public Map<String, String> query = new HashMap<>();
        public Map<String, Object> body = new LinkedHashMap<>();

        public String q(String k) { return query.getOrDefault(k, ""); }
    }

    public static final class ApiError extends RuntimeException {
        public final int status;
        public ApiError(int status, String message) { super(message); this.status = status; }
    }

    // ---------- state ----------

    public final Config cfg;
    public final Throttle throttle;
    public final History history;
    public final RuntimeDiagnosticsHistory runtimeHistory;
    public volatile Notifier notifier;
    public final Peers peers = new Peers();
    public final ExecutorService pool;
    public final ScheduledExecutorService scheduler;
    public final int tcpPort, apiPort, discoveryPort;
    public final String apiToken;
    public final Map<String, String> options;
    public final Map<String, Op> ops = new ConcurrentHashMap<>();
    public final Map<String, Route> routes = new ConcurrentHashMap<>();
    public final Map<String, RawRoute> raws = new ConcurrentHashMap<>();
    private final Map<String, Supplier<Object>> stateParts = new LinkedHashMap<>();
    private final List<Feature> features = new ArrayList<>();
    private final Map<String, Long> lastPokeAt = new ConcurrentHashMap<>();
    private final Map<String, Long> lastUdpCandidateProbeAt = new ConcurrentHashMap<>();
    private final Map<String, Long> lastWebRtcOfferAt = new ConcurrentHashMap<>();
    private final Map<String, Long> lastWebRtcRestartAt = new ConcurrentHashMap<>();
    private final Map<String, DirectTransportProvider.Session> webRtcDirectSessions = new ConcurrentHashMap<>();
    private final DirectTransportProvider directTransportProvider;
    private final Set<DatagramSocket> activeUdpCandidateProbes = ConcurrentHashMap.newKeySet();
    private Server server;
    private ApiServer api;
    private volatile DatagramSocket invitationStunSocket;

    public Engine(Config cfg, int tcpPort, int apiPort, int discoveryPort, Map<String, String> options) {
        this.cfg = cfg;
        this.history = new History(cfg.home);
        this.runtimeHistory = createRuntimeHistory(cfg.home);
        this.tcpPort = tcpPort;
        this.apiPort = apiPort;
        this.discoveryPort = discoveryPort;
        this.options = options;
        byte[] t = new byte[32];
        new SecureRandom().nextBytes(t);
        this.apiToken = HexFormat.of().formatHex(t);
        ThreadFactory daemon = r -> {
            Thread th = new Thread(r, "lt-worker");
            th.setDaemon(true);
            return th;
        };
        // Bound API requests, discovery work, and transfer jobs together. The
        // cached pool could otherwise create an unbounded number of workers when
        // clients open many slow or concurrent requests. CallerRunsPolicy applies
        // back-pressure to the submitting thread instead of silently dropping work.
        this.pool = new ThreadPoolExecutor(
                8, 32, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(128), daemon,
                new ThreadPoolExecutor.CallerRunsPolicy());
        this.throttle = new Throttle(cfg);
        this.scheduler = Executors.newScheduledThreadPool(1, daemon);
        this.directTransportProvider = ServiceLoader.load(DirectTransportProvider.class)
                .findFirst().orElse(null);
    }

    static byte[] wakeOnLanPacket(String mac) {
        if (mac == null || !mac.matches("(?i)(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}|[0-9a-f]{12}"))
            throw new IllegalArgumentException("Enter a MAC address like AA:BB:CC:DD:EE:FF");
        String hex = mac.replace(":", "").replace("-", "");
        byte[] address = new byte[6];
        for (int i = 0; i < 6; i++) address[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        byte[] packet = new byte[102];
        Arrays.fill(packet, 0, 6, (byte) 0xFF);
        for (int i = 0; i < 16; i++) System.arraycopy(address, 0, packet, 6 + i * 6, 6);
        return packet;
    }

    private static RuntimeDiagnosticsHistory createRuntimeHistory(Path home) {
        try { return new RuntimeDiagnosticsHistory(home); }
        catch (IOException ex) { throw new IllegalStateException("Cannot initialize local runtime diagnostics", ex); }
    }

    public static void log(String msg) {
        System.err.println(LocalTime.now().truncatedTo(ChronoUnit.SECONDS) + "  " + msg);
    }

    /** Dispatches a newly opened, already negotiated WebRTC data channel into the normal LTF2 server. */
    public void acceptWebRtcTransport(PeerTransport transport) throws IOException {
        Server current = server;
        if (current == null) {
            transport.close();
            throw new IOException("KitsuneLink server is not running");
        }
        try {
            pool.execute(() -> current.handleTransport(transport));
        } catch (RejectedExecutionException overloaded) {
            transport.close();
            throw new IOException("KitsuneLink session capacity is full", overloaded);
        }
    }

    /** Tell the person something (if they have notifications on). Never blocks and never throws. */
    public void notifyUser(String title, String text, boolean error) {
        Notifier n = notifier;
        if (n == null || !cfg.notifications()) return;
        pool.submit(() -> {
            try { n.show(title, text, error); } catch (Throwable ignored) { }
        });
    }

    public SecureChannel.Identity identity() {
        return new SecureChannel.Identity(cfg.deviceId(), cfg.deviceName(), cfg.deviceKeyPair());
    }

    // ---------- registration (used by features) ----------

    public void registerOp(String name, Op op) { ops.put(name, op); }

    public void registerRoute(String method, String path, Route r) { routes.put(method + " " + path, r); }

    public void registerRaw(String method, String path, RawRoute r) { raws.put(method + " " + path, r); }

    public void registerState(String key, Supplier<Object> s) {
        synchronized (stateParts) { stateParts.put(key, s); }
    }

    // ---------- lifecycle ----------

    /** Backwards-compatible startup: supplied features are treated as optional extensions. */
    public void start(List<Feature> toStart) throws Exception { start(List.of(), toStart); }

    /** Start required built-ins before optional extensions; a required failure aborts startup. */
    public void start(List<Feature> required, List<Feature> optional) throws Exception {
        registerCore();
        try {
            for (Feature f : required) startFeature(f, true);
            for (Feature f : optional) startFeature(f, false);
            server = new Server(this);
            server.start(tcpPort);
            api = new ApiServer(this);
            api.start(apiPort);
        } catch (Exception failure) {
            log("Engine startup aborted; rolling back started features and services: " + failure);
            stop();
            throw failure;
        }
        // Remembered devices show up straight away (as offline until seen).
        for (Map.Entry<String, Map<String, Object>> e : cfg.knownPeers().entrySet()) {
            Map<String, Object> m = e.getValue();
            String host = Json.str(m, "host", "");
            if (host.isEmpty()) continue;
            boolean manual = Json.bool(m, "manual", false);
            peers.load(e.getKey(), Json.str(m, "name", "Unknown"), host, (int) Json.num(m, "port", 45455), manual);
        }
        // Devices added by IP can't be found by broadcast, so check on them now and then.
        scheduler.scheduleWithFixedDelay(this::refreshManualPeers, 0, 15, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> runtimeHistory.record(runtimeDiagnostics()), 5, 5, TimeUnit.MINUTES);
    }

    private void startFeature(Feature feature, boolean required) throws Exception {
        try {
            feature.start(this);
            features.add(feature);
            log("Feature ready: " + feature.id());
        } catch (Exception failure) {
            if (required) throw new IllegalStateException("Required feature '" + feature.id() + "' failed to start", failure);
            log("Optional feature '" + feature.id() + "' failed to start and was skipped: " + failure);
            try { feature.stop(); } catch (Exception cleanup) { log("Optional feature cleanup failed: " + cleanup); }
        }
    }

    public void stop() {
        for (DirectTransportProvider.Session direct : webRtcDirectSessions.values()) {
            try { direct.close(); } catch (RuntimeException ignored) { }
        }
        webRtcDirectSessions.clear();
        // Stop accepting work before shutting down shared executors. The TCP server
        // closes tracked sockets so blocked handshakes and idle sessions are released.
        for (Feature f : features) {
            try { f.stop(); } catch (Exception e) { log("Feature '" + f.id() + "' shutdown failed: " + e); }
        }
        if (server != null) server.stop();
        if (api != null) api.stop();
        DatagramSocket stunSocket = invitationStunSocket;
        invitationStunSocket = null;
        if (stunSocket != null) {
            activeUdpCandidateProbes.remove(stunSocket);
            stunSocket.close();
        }
        scheduler.shutdownNow();
        pool.shutdownNow();
    }

    private static List<PeerCandidate> localNetworkCandidates(String deviceId, int port, long expiry)
            throws IOException {
        List<PeerCandidate> candidates = new ArrayList<>();
        Enumeration<java.net.NetworkInterface> interfaces = java.net.NetworkInterface.getNetworkInterfaces();
        while (interfaces != null && interfaces.hasMoreElements() && candidates.size() < SignedPeerAnnouncement.MAX_CANDIDATES) {
            java.net.NetworkInterface network = interfaces.nextElement();
            try { if (!network.isUp() || network.isLoopback()) continue; }
            catch (java.net.SocketException ignored) { continue; }
            Enumeration<InetAddress> addresses = network.getInetAddresses();
            while (addresses.hasMoreElements() && candidates.size() < SignedPeerAnnouncement.MAX_CANDIDATES) {
                InetAddress address = addresses.nextElement();
                if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isMulticastAddress()) continue;
                candidates.add(new PeerCandidate(deviceId, PeerCandidate.Kind.HOST,
                        address.getHostAddress().split("%", 2)[0], port, expiry));
            }
        }
        if (candidates.isEmpty()) {
            candidates.add(new PeerCandidate(deviceId, PeerCandidate.Kind.HOST, "127.0.0.1", port, expiry));
        }
        return List.copyOf(candidates);
    }

    private void refreshManualPeers() {
        for (Peers.Peer p : peers.all()) {
            if (!p.manual) continue;
            pool.submit(() -> {
                try {
                    probe(p.host, p.port);
                } catch (Exception e) {
                    p.failed = true;
                }
            });
        }
    }

    // ---------- talking to other devices ----------

    public List<String> featureIds() {
        List<String> l = new ArrayList<>();
        for (Feature f : features) l.add(f.id());
        return l;
    }

    /** Open an authenticated connection to a known device. Throws ApiError with a user-friendly message. */
    public SecureChannel open(String peerId) throws IOException {
        Peers.Peer p = peers.get(peerId);
        if (p == null) throw new ApiError(404, "Unknown device");
        String code = cfg.peerCode(peerId);
        if (code == null) throw new ApiError(409, "needs_code");
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(p.host, p.port), 5000);
            s.setTcpNoDelay(true);
            SecureChannel ch = SecureChannel.client(s, identity(), code, cfg.encryption(), peerId);
            if (!cfg.pinPeerKey(ch.peerId, ch.peerSigningKey)) {
                ch.close();
                throw new IOException("Device identity key changed. Connection rejected; verify the device before re-pairing.");
            }
            if (cfg.peerPairingConfirmationPending(peerId)) {
                ch.sendJson(Json.map("op", "pairing.confirm"));
                Map<String, Object> confirmation = ch.recvJson();
                String confirmationError = Json.str(confirmation, "error", "");
                if (confirmationError.startsWith("One-time pairing requires encryption")) {
                    ch.close();
                    throw new IOException(confirmationError);
                }
                if (confirmationError.startsWith("The one-time pairing code")) {
                    ch.close();
                    throw new ApiError(409, confirmationError);
                }
                String permanentCode = Json.str(confirmation, "permanentCode", "");
                cfg.completePeerPairing(peerId, Json.bool(confirmation, "ok", false) ? permanentCode : null);
                SecureChannel.forgetCode(code);
            }
            p.failed = false;
            if (p.manual) p.lastSeen = System.currentTimeMillis();
            return ch;
        } catch (ApiError e) {
            closeQuietly(s);
            throw e;
        } catch (SecureChannel.AuthException e) {
            closeQuietly(s);
            throw new ApiError(401, "Wrong pairing code for " + p.name + ". Check the code shown on that device.");
        } catch (IOException e) {
            closeQuietly(s);
            boolean needsEncryption = e.getMessage() != null && e.getMessage().startsWith("One-time pairing requires encryption");
            p.failed = !needsEncryption;
            throw new ApiError(needsEncryption ? 400 : 502,
                    needsEncryption ? e.getMessage() : "Can't reach " + p.name + " (" + e.getMessage() + ")");
        } catch (RuntimeException e) {
            closeQuietly(s);
            throw new IOException("Could not finalize secure device pairing", e);
        }
    }

    /** Connect to host:port just to learn which device is there, and remember it. */
    public Peers.Peer probe(String host, int port) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 3000);
            SecureChannel.Identity pid = SecureChannel.probe(s, identity());
            if (pid.id().equals(cfg.deviceId())) throw new ApiError(400, "That is this device");
            String name = Config.cleanName(pid.name(), "Unknown");
            Peers.Peer p = peers.seen(pid.id(), name, host, port, true);
            cfg.rememberPeer(pid.id(), name, host, port, true);
            return p;
        }
    }

    private static void closeQuietly(Socket s) {
        try { s.close(); } catch (IOException ignored) { }
    }

    // ---------- state shown in the window ----------

    public Map<String, Object> selfInfo() {
        String temporaryCode = cfg.oneTimeCode();
        long temporaryCodeExpiry = cfg.oneTimeCodeExpiresAt();
        return Json.map(
                "id", cfg.deviceId(),
                "name", cfg.deviceName(),
                "identityFingerprint", Config.fingerprint(cfg.deviceKeyPair().getPublic().getEncoded()),
                "code", Config.formatCode(cfg.code()),
                "oneTimeCode", temporaryCode == null || temporaryCodeExpiry == 0 ? "" : Config.formatCode(temporaryCode),
                "oneTimeCodeExpiresAt", temporaryCodeExpiry,
                "oneTimeCodeReservedBy", cfg.oneTimeCodeReservedBy() == null ? "" : cfg.oneTimeCodeReservedBy(),
                "encryption", cfg.encryption(),
                "autoAccept", cfg.autoAccept(),
                "notifications", cfg.notifications(),
                "speedLimitKB", cfg.speedLimitKB(),
                "maxConcurrent", cfg.maxConcurrent(),
                "downloadDir", cfg.downloadDir().toString(),
                "receiveOrganization", cfg.receiveOrganization(),
                "bandwidthScheduleEnabled", cfg.bandwidthScheduleEnabled(),
                "bandwidthScheduleStart", cfg.bandwidthScheduleStart(),
                "bandwidthScheduleEnd", cfg.bandwidthScheduleEnd(),
                "bandwidthScheduleLimitKB", cfg.bandwidthScheduleLimitKB(),
                "tcpPort", tcpPort,
                "discoveryPort", discoveryPort,
                "version", VERSION);
    }

    public Map<String, Object> peerInfo(Peers.Peer p) {
        Map<String, Object> profile = cfg.peerProfile(p.id);
        String alias = String.valueOf(profile.getOrDefault("alias", ""));
        return Json.map(
                "id", p.id, "name", p.name, "displayName", alias.isBlank() ? p.name : alias,
                "host", p.host, "port", p.port, "platform", p.platform, "online", peers.online(p),
                "lastSeen", p.lastSeen, "hasCode", cfg.peerCode(p.id) != null, "blocked", cfg.peerBlocked(p.id), "manual", p.manual,
                "alias", alias, "group", profile.getOrDefault("group", ""), "icon", profile.getOrDefault("icon", "💻"),
                "favorite", profile.getOrDefault("favorite", false),
                "autoAccept", profile.getOrDefault("autoAccept", false),
                "allowReceive", profile.getOrDefault("allowReceive", true),
                "allowBrowse", profile.getOrDefault("allowBrowse", true),
                "allowDownload", profile.getOrDefault("allowDownload", true),
                "allowUpload", profile.getOrDefault("allowUpload", true),
                "allowClipboard", profile.getOrDefault("allowClipboard", true),
                "allowSyncDelete", profile.getOrDefault("allowSyncDelete", false),
                "identityFingerprint", cfg.peerFingerprint(p.id),
                "identityFingerprintVerified", cfg.peerFingerprintVerified(p.id));
    }

    public Map<String, Object> state() {
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("self", selfInfo());
        List<Map<String, Object>> pl = new ArrayList<>();
        for (Peers.Peer p : peers.all()) pl.add(peerInfo(p));
        pl.sort((a, b) -> {
            boolean oa = (Boolean) a.get("online"), ob = (Boolean) b.get("online");
            if (oa != ob) return oa ? -1 : 1;
            return String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name")));
        });
        st.put("peers", pl);
        st.put("features", featureIds());
        st.put("runtimeDiagnostics", runtimeDiagnostics());
        synchronized (stateParts) {
            for (Map.Entry<String, Supplier<Object>> e : stateParts.entrySet()) st.put(e.getKey(), e.getValue().get());
        }
        return st;
    }

    /** Aggregate, local-only runtime counters. Contains no peer identifiers or addresses. */
    public Map<String, Object> runtimeDiagnostics() {
        ThreadPoolExecutor workers = pool instanceof ThreadPoolExecutor t ? t : null;
        long uptime = Math.max(0L, System.currentTimeMillis() - startedAtMillis);
        long online = peers.all().stream().filter(peers::online).count();
        Map<String, Object> out = Json.map(
                "uptimeMillis", uptime,
                "knownPeerCount", peers.all().size(),
                "onlinePeerCount", online,
                "registeredFeatureCount", featureIds().size(),
                "registeredRouteCount", routes.size(),
                "registeredOperationCount", ops.size(),
                "workerPoolActive", workers == null ? -1 : workers.getActiveCount(),
                "workerPoolSize", workers == null ? -1 : workers.getPoolSize(),
                "workerPoolQueued", workers == null ? -1 : workers.getQueue().size(),
                "schedulerPoolSize", scheduler.isShutdown() ? 0 : 1,
                "sampledAt", System.currentTimeMillis());
        return out;
    }

    private static Map<String, Object> qualityStats(List<Long> values) {
        if (values.isEmpty()) return Json.map("min", -1, "median", -1, "max", -1, "samples", 0);
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        long median = sorted.size() % 2 == 1 ? sorted.get(sorted.size() / 2)
                : (sorted.get(sorted.size() / 2 - 1) + sorted.get(sorted.size() / 2)) / 2;
        return Json.map("min", sorted.get(0), "median", median, "max", sorted.get(sorted.size() - 1), "samples", sorted.size());
    }

    // ---------- core HTTP routes ----------

    private void registerCore() {
        registerOp("pairing.confirm", (session, req) -> {
            if (session.ch.authenticatedWithOneTimeCode()) {
                String temporary = cfg.oneTimeCode();
                if (!cfg.consumeOneTimeCode(temporary, session.ch.peerId)) {
                    session.ch.sendJson(Json.map("ok", false, "error", "The one-time pairing code expired or was already consumed."));
                    return;
                }
                SecureChannel.forgetCode(temporary);
                session.ch.sendJson(Json.map("ok", true, "permanentCode", cfg.code()));
            } else {
                session.ch.sendJson(Json.map("ok", true));
            }
        });
        registerOp("diag.ping", (session, req) -> {
            String nonce = Json.str(req, "nonce", "");
            if (nonce.isBlank() || nonce.length() > 96) throw new IOException("Invalid diagnostic ping nonce");
            session.ch.sendJson(Json.map("ok", true, "op", "diag.pong", "nonce", nonce));
        });
        registerOp("diag.poke", (session, req) -> {
            String nonce = Json.str(req, "nonce", "");
            if (nonce.isBlank() || nonce.length() > 96) throw new IOException("Invalid poke nonce");
            notifyUser("KitsuneLink poke", session.ch.peerName + " sent you a friendly poke.", false);
            session.ch.sendJson(Json.map("ok", true, "op", "diag.poked", "nonce", nonce));
        });
        registerOp("network.webrtc.keepalive", (session, req) -> {
            if (!session.ch.encrypted)
                throw new IOException("WebRTC signaling keepalive requires encryption");
            // Keep the authenticated fallback signaling session alive even if
            // the direct data channel has already failed; the phone may resume
            // its interrupted transfer over this same session.
            session.ch.sendJson(Json.map("ok", true, "op", "network.webrtc.keepalive"));
        });
        registerOp("network.webrtc.restart", (session, req) -> {
            if (!session.ch.encrypted)
                throw new IOException("ICE restart signaling requires encryption");
            String sdp = Json.str(req, "sdp", "");
            if (sdp.isBlank() || sdp.length() > 256 * 1024)
                throw new IOException("Invalid or oversized ICE restart offer");
            DirectTransportProvider.Session direct = webRtcDirectSessions.get(session.ch.peerId);
            if (direct == null) {
                session.ch.sendJson(Json.map("ok", false, "op", "network.webrtc.unavailable"));
                return;
            }
            long now = System.currentTimeMillis();
            synchronized (lastWebRtcRestartAt) {
                Long previous = lastWebRtcRestartAt.get(session.ch.peerId);
                if (previous != null && now - previous < 10_000)
                    throw new IOException("An ICE restart was recently attempted; wait before retrying");
                lastWebRtcRestartAt.put(session.ch.peerId, now);
                if (lastWebRtcRestartAt.size() > 1024) {
                    long cutoff = now - 60_000;
                    lastWebRtcRestartAt.entrySet().removeIf(entry -> entry.getValue() < cutoff);
                }
            }
            String answer = direct.restart(sdp);
            session.ch.sendJson(Json.map("ok", true, "op", "network.webrtc.restart.answer", "sdp", answer));
        });
        registerOp("network.webrtc.offer", (session, req) -> {
            if (!session.ch.encrypted)
                throw new IOException("WebRTC signaling requires an encrypted LTF2 session");
            String sdp = Json.str(req, "sdp", "");
            if (sdp.isBlank() || sdp.length() > 256 * 1024)
                throw new IOException("Invalid or oversized WebRTC offer");
            if (directTransportProvider == null) {
                session.ch.sendJson(Json.map("ok", false, "op", "network.webrtc.unavailable"));
                return;
            }
            long now = System.currentTimeMillis();
            synchronized (lastWebRtcOfferAt) {
                Long previous = lastWebRtcOfferAt.get(session.ch.peerId);
                if (previous != null && now - previous < 15_000)
                    throw new IOException("A WebRTC negotiation was recently attempted; wait before retrying");
                if (!webRtcDirectSessions.containsKey(session.ch.peerId) && webRtcDirectSessions.size() >= 16)
                    throw new IOException("Direct WebRTC session capacity is full");
                lastWebRtcOfferAt.put(session.ch.peerId, now);
                if (lastWebRtcOfferAt.size() > 1024) {
                    long cutoff = now - 60_000;
                    lastWebRtcOfferAt.entrySet().removeIf(entry -> entry.getValue() < cutoff);
                }
            }
            DirectTransportProvider.Session answered = directTransportProvider.answer(
                    session.ch.peerId, sdp, incoming -> {
                        try { acceptWebRtcTransport(incoming); }
                        catch (IOException rejected) {
                            log("Could not accept WebRTC LTF2 channel: " + rejected.getMessage());
                        }
                    });
            DirectTransportProvider.Session previous = webRtcDirectSessions.put(session.ch.peerId, answered);
            answered.onClosed(() -> webRtcDirectSessions.remove(session.ch.peerId, answered));
            if (previous != null) previous.close();
            try {
                session.ch.sendJson(Json.map("ok", true, "op", "network.webrtc.answer", "sdp", answered.answerSdp()));
            } catch (IOException sendFailure) {
                webRtcDirectSessions.remove(session.ch.peerId, answered);
                answered.close();
                throw sendFailure;
            }
        });
        registerOp("network.udpCandidate", (session, req) -> {
            if (!session.ch.encrypted)
                throw new IOException("UDP candidate exchange requires an encrypted LTF2 session");
            Object raw = req.get("candidate");
            if (!(raw instanceof Map<?, ?> supplied))
                throw new IOException("Missing UDP candidate");
            Map<String, Object> candidateFields = new HashMap<>();
            for (Map.Entry<?, ?> entry : supplied.entrySet()) {
                if (!(entry.getKey() instanceof String key))
                    throw new IOException("Invalid UDP candidate field");
                candidateFields.put(key, entry.getValue());
            }
            PeerCandidate candidate;
            try { candidate = PeerCandidate.fromMap(candidateFields, System.currentTimeMillis()); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid UDP candidate", invalid); }
            if (!session.ch.peerId.equals(candidate.deviceId()) ||
                    candidate.kind() != PeerCandidate.Kind.SERVER_REFLEXIVE)
                throw new IOException("UDP candidate identity or type does not match the authenticated peer");
            InetAddress address = InetAddress.getByName(candidate.address());
            if (!StunCandidateGatherer.isPublicEndpoint(address))
                throw new IOException("Only public server-reflexive UDP candidates are accepted");
            DatagramSocket socket = invitationStunSocket;
            if (socket == null || socket.isClosed()) {
                session.ch.sendJson(Json.map("ok", false, "op", "network.udpCandidate.unavailable"));
                return;
            }
            long now = System.currentTimeMillis();
            synchronized (lastUdpCandidateProbeAt) {
                Long previous = lastUdpCandidateProbeAt.get(session.ch.peerId);
                if (previous != null && now - previous < 15_000) {
                    session.ch.sendJson(Json.map("ok", false, "op", "network.udpCandidate.rateLimited"));
                    return;
                }
                lastUdpCandidateProbeAt.put(session.ch.peerId, now);
                if (lastUdpCandidateProbeAt.size() > 1024) {
                    long cutoff = now - 60_000;
                    lastUdpCandidateProbeAt.entrySet().removeIf(entry -> entry.getValue() < cutoff);
                }
            }
            if (!activeUdpCandidateProbes.add(socket)) {
                session.ch.sendJson(Json.map("ok", false, "op", "network.udpCandidate.rateLimited"));
                return;
            }
            session.ch.sendJson(Json.map("ok", true, "op", "network.udpCandidate.accepted"));
            try {
                pool.execute(() -> {
                    try {
                        boolean reachable = UdpPathProbe.probe(socket,
                                new InetSocketAddress(address, candidate.port()), 4000);
                        log(reachable ? "Simultaneous UDP connectivity check succeeded for authenticated phone peer"
                                : "Authenticated phone UDP candidate was not reachable; TCP/relay remain available");
                    } catch (IOException failure) {
                        if (!socket.isClosed()) log("UDP connectivity check failed: " + failure.getClass().getSimpleName());
                    } finally {
                        activeUdpCandidateProbes.remove(socket);
                    }
                });
            } catch (RejectedExecutionException overloaded) {
                activeUdpCandidateProbes.remove(socket);
                log("UDP connectivity check skipped because the bounded worker pool is full");
            }
        });
        registerOp("diag.speed", (session, req) -> {
            if (!session.ch.encrypted) throw new IOException("Speed test requires an encrypted connection");
            long expected = Json.num(req, "bytes", -1);
            if (expected < 65_536 || expected > (8L << 20)) throw new IOException("Invalid speed-test payload size");
            long received = 0;
            while (received < expected) {
                SecureChannel.Frame frame = session.ch.recv();
                if (frame.type() != SecureChannel.T_DATA || frame.body().length == 0 || received > expected - frame.body().length)
                    throw new IOException("Invalid speed-test data frame");
                received += frame.body().length;
            }
            session.ch.sendJson(Json.map("ok", true, "op", "diag.speed.done", "bytes", received));
        });
        registerRoute("POST", "/api/network/invitation/create", r -> {
            if (server == null) throw new ApiError(503, "Network server is not running");
            String rendezvousHost = Json.str(r.body, "rendezvousHost", "").trim();
            String relayHost = Json.str(r.body, "relayHost", "").trim();
            int rendezvousPort = (int) Json.num(r.body, "rendezvousPort", 45458);
            int relayPort = (int) Json.num(r.body, "relayPort", 45457);
            if (rendezvousHost.isBlank() || rendezvousHost.length() > 253 ||
                    relayHost.isBlank() || relayHost.length() > 253 ||
                    rendezvousPort < 1 || rendezvousPort > 65535 ||
                    relayPort < 1 || relayPort > 65535)
                throw new ApiError(400, "Enter valid public rendezvous and relay hostnames and ports");
            byte[] token = new byte[32];
            new SecureRandom().nextBytes(token);
            long now = System.currentTimeMillis();
            long invitationExpiry = now + 5 * 60 * 1000L;
            StunCandidateGatherer.Result stunResult = null;
            try {
                List<PeerCandidate> candidates = localNetworkCandidates(cfg.deviceId(), tcpPort, now + 4 * 60 * 1000L);
                // Join the relay as receiver before publishing the invitation. The relay
                // is optional and self-hostable; no file bytes reach rendezvous.
                javax.net.ssl.SSLContext tlsContext = javax.net.ssl.SSLContext.getDefault();
                // Fail the UI request early if the relay hostname, TLS certificate,
                // or public listener is not reachable; do not issue a broken invite.
                try (Socket rawProbe = new Socket()) {
                    rawProbe.connect(new InetSocketAddress(relayHost, relayPort), 10_000);
                    try (javax.net.ssl.SSLSocket probe = (javax.net.ssl.SSLSocket)
                            tlsContext.getSocketFactory().createSocket(rawProbe, relayHost, relayPort, true)) {
                        probe.setSoTimeout(10_000);
                        javax.net.ssl.SSLParameters tlsParameters = probe.getSSLParameters();
                        tlsParameters.setEndpointIdentificationAlgorithm("HTTPS");
                        probe.setSSLParameters(tlsParameters);
                        probe.setEnabledProtocols(Arrays.stream(probe.getSupportedProtocols())
                                .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
                        probe.startHandshake();
                    }
                }
                server.startRelayRoom(relayHost, relayPort, token,
                        tlsContext.getSocketFactory(), 300_000);
                // STUN discovers a UDP-only server-reflexive candidate. It must never
                // be attempted as a TCP/LTF2 socket; the mobile TCP path filters it.
                // Keep the bound UDP socket alive for subsequent NET-4 connectivity checks.
                if (candidates.size() < SignedPeerAnnouncement.MAX_CANDIDATES) {
                    try {
                        stunResult = StunCandidateGatherer.discover(cfg.deviceId(), now + 4 * 60 * 1000L, 1200);
                        candidates.add(stunResult.candidate());
                    } catch (IOException stunFailure) {
                        log("STUN discovery unavailable; invitation will contain host candidates only: " + stunFailure.getMessage());
                    }
                }
                SignedPeerAnnouncement announcement = SignedPeerAnnouncement.create(identity(), candidates, now);
                RendezvousClient.publishTls(rendezvousHost, rendezvousPort, token,
                        announcement.encode(), javax.net.ssl.SSLContext.getDefault().getSocketFactory(), 10_000);
                if (stunResult != null) {
                    DatagramSocket nextSocket = stunResult.socket();
                    DatagramSocket previousSocket = invitationStunSocket;
                    invitationStunSocket = nextSocket;
                    if (previousSocket != null) activeUdpCandidateProbes.remove(previousSocket);
                    stunResult = null; // Engine owns the socket until invitation expiry/shutdown.
                    if (previousSocket != null) previousSocket.close();
                    scheduler.schedule(() -> {
                        if (invitationStunSocket == nextSocket) {
                            invitationStunSocket = null;
                            activeUdpCandidateProbes.remove(nextSocket);
                            nextSocket.close();
                        }
                    }, 4, TimeUnit.MINUTES);
                }
                byte[] signingPublicKey = cfg.deviceKeyPair().getPublic().getEncoded();
                String fingerprint = HexFormat.ofDelimiter(":").withUpperCase().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(signingPublicKey));
                String invite = NetworkInvitation.encode(cfg.deviceId(),
                        signingPublicKey, rendezvousHost, rendezvousPort,
                        relayHost, relayPort, token, invitationExpiry);
                return Json.map("ok", true, "invitation", invite, "fingerprint", fingerprint, "expiresAt", invitationExpiry,
                        "relay", relayHost + ":" + relayPort,
                        "rendezvous", rendezvousHost + ":" + rendezvousPort,
                        "candidateCount", candidates.size());
            } catch (Exception failure) {
                throw new ApiError(502, "Could not create network invitation: " + failure.getMessage());
            } finally {
                if (stunResult != null) stunResult.close();
                Arrays.fill(token, (byte) 0);
            }
        });
        registerRoute("POST", "/api/network/poke", r -> {
            String peerId = Json.str(r.body, "peerId", "");
            Peers.Peer peer = peers.get(peerId);
            if (peer == null || cfg.peerCode(peerId) == null || cfg.peerBlocked(peerId))
                throw new ApiError(403, "Choose a paired, trusted device");
            long now = System.currentTimeMillis(), previous = lastPokeAt.getOrDefault(peerId, 0L);
            if (now - previous < 30_000) throw new ApiError(429, "Wait 30 seconds before poking this device again");
            String nonce = UUID.randomUUID().toString();
            try (SecureChannel ch = open(peerId)) {
                if (!ch.encrypted) throw new ApiError(409, "Pokes require an encrypted connection");
                ch.sendJson(Json.map("op", "diag.poke", "nonce", nonce));
                Map<String, Object> response = ch.recvJson();
                if (!Json.bool(response, "ok", false) || !"diag.poked".equals(Json.str(response, "op", "")) || !nonce.equals(Json.str(response, "nonce", "")))
                    throw new IOException("Invalid poke response");
                lastPokeAt.put(peerId, now);
                return Json.map("ok", true, "peer", peer.name);
            } catch (ApiError ex) { throw ex; }
            catch (Exception ex) { throw new ApiError(502, "Could not poke that device: " + ex.getMessage()); }
        });
        registerRoute("POST", "/api/network/speed-test", r -> {
            String peerId = Json.str(r.body, "peerId", "");
            int bytes = (int) Json.num(r.body, "bytes", 4L << 20);
            if (bytes < 65_536 || bytes > (8 << 20)) throw new ApiError(400, "Speed test size must be between 64 KiB and 8 MiB");
            Peers.Peer peer = peers.get(peerId);
            if (peer == null || cfg.peerCode(peerId) == null || cfg.peerBlocked(peerId))
                throw new ApiError(403, "Choose a paired, trusted device");
            byte[] payload = new byte[bytes];
            new SecureRandom().nextBytes(payload);
            long started = System.nanoTime();
            try (SecureChannel ch = open(peerId)) {
                if (!ch.encrypted) throw new ApiError(409, "Speed test requires an encrypted connection");
                ch.sendJson(Json.map("op", "diag.speed", "bytes", bytes));
                int chunk = 256 * 1024;
                for (int offset = 0; offset < payload.length; offset += chunk) {
                    int count = Math.min(chunk, payload.length - offset);
                    ch.send(SecureChannel.T_DATA, payload, offset, count);
                }
                Map<String, Object> response = ch.recvJson();
                long elapsedNanos = Math.max(1, System.nanoTime() - started);
                if (!Json.bool(response, "ok", false) || !"diag.speed.done".equals(Json.str(response, "op", "")) || Json.num(response, "bytes", -1) != bytes)
                    throw new IOException("Invalid speed-test response");
                double mibPerSecond = bytes * 1_000_000_000.0 / elapsedNanos / (1024.0 * 1024.0);
                return Json.map("ok", true, "peer", peer.name, "bytes", bytes,
                        "elapsedMillis", elapsedNanos / 1_000_000.0, "mibPerSecond", mibPerSecond,
                        "measurement", "Encrypted one-way upload throughput including connection setup and remote processing");
            } catch (ApiError ex) { throw ex; }
            catch (Exception ex) { throw new ApiError(502, "Speed test failed: " + ex.getMessage()); }
        });
        registerRoute("POST", "/api/diagnostics/peer-quality", r -> {
            String peerId = Json.str(r.body, "peerId", "");
            int requested = (int) Json.num(r.body, "samples", 5);
            if (peerId.isBlank()) throw new ApiError(400, "Choose a paired device");
            if (requested < 1 || requested > 10) throw new ApiError(400, "Sample count must be between 1 and 10");
            Peers.Peer peer = peers.get(peerId);
            if (peer == null || cfg.peerCode(peerId) == null || cfg.peerBlocked(peerId))
                throw new ApiError(403, "Device must be paired and not blocked");
            List<Long> handshake = new ArrayList<>(), roundTrip = new ArrayList<>();
            int failures = 0;
            for (int i = 0; i < requested; i++) {
                long started = System.nanoTime();
                try (SecureChannel ch = open(peerId)) {
                    long connected = System.nanoTime();
                    String nonce = UUID.randomUUID().toString();
                    ch.sendJson(Json.map("op", "diag.ping", "nonce", nonce));
                    Map<String, Object> pong = ch.recvJson();
                    long finished = System.nanoTime();
                    if (!Json.bool(pong, "ok", false) || !"diag.pong".equals(Json.str(pong, "op", ""))
                            || !nonce.equals(Json.str(pong, "nonce", ""))) throw new IOException("Invalid diagnostic response");
                    handshake.add(TimeUnit.NANOSECONDS.toMillis(connected - started));
                    roundTrip.add(TimeUnit.NANOSECONDS.toMillis(finished - connected));
                } catch (Exception failure) { failures++; }
            }
            return Json.map("ok", true, "attempted", requested, "succeeded", roundTrip.size(), "failed", failures,
                    "handshakeMillis", qualityStats(handshake), "roundTripMillis", qualityStats(roundTrip),
                    "measurement", "Authenticated encrypted-channel request/response; includes network and remote processing time",
                    "sampledAt", System.currentTimeMillis());
        });
        registerRoute("GET", "/api/state", r -> state());
        registerRoute("GET", "/api/diagnostics/runtime-history", r -> Json.map(
                "enabled", runtimeHistory.enabled(), "samples", runtimeHistory.list()));
        registerRoute("POST", "/api/diagnostics/runtime-history", r -> {
            Object requested = r.body.get("enabled");
            if (!(requested instanceof Boolean value)) throw new ApiError(400, "Expected an enabled boolean");
            try {
                runtimeHistory.setEnabled(value);
                if (value) runtimeHistory.record(runtimeDiagnostics());
            } catch (IOException ex) { throw new ApiError(500, "Unable to update local diagnostic history"); }
            return Json.map("enabled", runtimeHistory.enabled(), "samples", runtimeHistory.list().size());
        });

        registerRoute("POST", "/api/settings", r -> {
            if (r.body.get("name") instanceof String n && !n.isBlank()) cfg.setDeviceName(n);
            if (r.body.get("encryption") instanceof Boolean b) cfg.setEncryption(b);
            if (r.body.get("autoAccept") instanceof Boolean b) cfg.setAutoAccept(b);
            if (r.body.get("notifications") instanceof Boolean b) cfg.setNotifications(b);
            if (r.body.get("speedLimitKB") instanceof Number n) cfg.setSpeedLimitKB(n.longValue());
            if (r.body.get("maxConcurrent") instanceof Number n) cfg.setMaxConcurrent(n.intValue());
            if (r.body.get("receiveOrganization") instanceof String mode) {
                try { cfg.setReceiveOrganization(mode); }
                catch (IllegalArgumentException ex) { throw new ApiError(400, ex.getMessage()); }
            }
            if (r.body.containsKey("bandwidthScheduleEnabled")) {
                try {
                    cfg.setBandwidthSchedule(Json.bool(r.body, "bandwidthScheduleEnabled", false),
                            Json.str(r.body, "bandwidthScheduleStart", "22:00"),
                            Json.str(r.body, "bandwidthScheduleEnd", "07:00"),
                            Json.num(r.body, "bandwidthScheduleLimitKB", 512));
                } catch (RuntimeException ex) { throw new ApiError(400, "Invalid bandwidth schedule: " + ex.getMessage()); }
            }
            if (r.body.get("downloadDir") instanceof String dir && !dir.isBlank()) {
                Path p = Paths.get(dir).toAbsolutePath();
                try {
                    Files.createDirectories(p);
                } catch (IOException e) {
                    throw new ApiError(400, "Can't use that folder: " + e.getMessage());
                }
                cfg.setDownloadDir(p);
            }
            return selfInfo();
        });

        registerRoute("POST", "/api/network/wake", r -> {
            String mac = Json.str(r.body, "mac", "");
            String broadcast = Json.str(r.body, "broadcast", "255.255.255.255");
            byte[] packet;
            try { packet = wakeOnLanPacket(mac); }
            catch (IllegalArgumentException ex) { throw new ApiError(400, ex.getMessage()); }
            try {
                if (!broadcast.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"))
                    throw new ApiError(400, "Enter a numeric IPv4 broadcast address");
                String[] octets = broadcast.split("\\.");
                for (String octet : octets) if (Integer.parseInt(octet) > 255)
                    throw new ApiError(400, "Enter a valid IPv4 broadcast address");
                InetAddress target = InetAddress.getByName(broadcast);
                if (!(target instanceof Inet4Address) || target.isMulticastAddress() || target.isLoopbackAddress())
                    throw new ApiError(400, "Enter a valid IPv4 broadcast address");
                try (DatagramSocket socket = new DatagramSocket()) {
                    socket.setBroadcast(true);
                    socket.send(new DatagramPacket(packet, packet.length, target, 9));
                }
            } catch (ApiError ex) { throw ex; }
            catch (IOException ex) { throw new ApiError(502, "Could not send Wake-on-LAN packet: " + ex.getMessage()); }
            cfg.securityEvent("wake_on_lan_sent", "", "Sent a Wake-on-LAN packet to " + mac);
            return Json.map("ok", true);
        });

        registerRoute("POST", "/api/code/one-time", r -> {
            String value = cfg.generateOneTimeCode();
            return Json.map("ok", true, "oneTimeCode", Config.formatCode(value),
                    "expiresAt", cfg.oneTimeCodeExpiresAt(), "expiresInSeconds", 300);
        });

        registerRoute("POST", "/api/code/regenerate", r -> {
            cfg.regenerateCode();
            return selfInfo();
        });

        registerRoute("POST", "/api/peers/probe", r -> {
            String host = Json.str(r.body, "host", "").trim();
            int port = (int) Json.num(r.body, "port", 45455);
            if (host.isEmpty() || host.contains(" ") || port < 1 || port > 65535) throw new ApiError(400, "Enter an address like 192.168.1.20");
            try {
                return peerInfo(probe(host, port));
            } catch (ApiError e) {
                throw e;
            } catch (IOException e) {
                throw new ApiError(502, "Nothing answered at " + host + ":" + port + " (" + e.getMessage() + "). Is KitsuneLink running there, and is the firewall allowing it?");
            }
        });

        registerRoute("POST", "/api/peers/code", r -> {
            String id = Json.str(r.body, "id", "");
            String code = Config.normalizeCode(Json.str(r.body, "code", ""));
            Peers.Peer p = peers.get(id);
            if (p == null) throw new ApiError(404, "Unknown device");
            if (code.length() != Config.CODE_LENGTH)
                throw new ApiError(400, "A pairing code has " + Config.CODE_LENGTH + " letters and numbers, like K7M2P-9XQ4T");
            cfg.setPeerCode(id, code);
            boolean verified = false;
            try (SecureChannel ch = open(id)) {
                verified = true;
            } catch (ApiError e) {
                if (e.status == 401) {
                    cfg.clearPeerCode(id);
                    throw e;
                }
                // Can't reach it right now: keep the code, we just couldn't check it.
            }
            return Json.map("ok", true, "verified", verified);
        });

        registerRoute("POST", "/api/peers/verify-fingerprint", r -> {
            String id = Json.str(r.body, "id", "");
            if (id.isBlank() || !cfg.knownPeers().containsKey(id)) throw new ApiError(404, "Unknown paired device");
            String expected = Json.str(r.body, "fingerprint", "");
            if (expected.isBlank()) throw new ApiError(400, "Enter the fingerprint confirmed on the other device");
            if (!cfg.verifyPeerFingerprint(id, expected)) throw new ApiError(409, "Fingerprint does not match the pinned device identity");
            return Json.map("ok", true, "verified", true, "identityFingerprint", cfg.peerFingerprint(id));
        });

        registerRoute("POST", "/api/peers/profile", r -> {
            String id = Json.str(r.body, "id", "");
            if (id.isBlank() || peers.get(id) == null || !cfg.knownPeers().containsKey(id))
                throw new ApiError(404, "Unknown device");
            if (Json.bool(r.body, "autoAccept", false) && cfg.peerCode(id) == null)
                throw new ApiError(409, "Pair this device before enabling automatic acceptance");
            String alias = Json.str(r.body, "alias", "");
            String group = Json.str(r.body, "group", "");
            if (alias.length() > 64 || group.length() > 48)
                throw new ApiError(400, "Device alias or group is too long");
            String icon = Json.str(r.body, "icon", "");
            if (!Set.of("", "💻","🖥️","📱","💼","🏠","🦊","🖥","🎮","📦","✨").contains(icon))
                throw new ApiError(400, "Choose a supported device icon");
            boolean allowReceive = Json.bool(r.body, "allowReceive", true);
            boolean allowBrowse = Json.bool(r.body, "allowBrowse", true);
            boolean allowDownload = Json.bool(r.body, "allowDownload", allowBrowse);
            boolean allowUpload = Json.bool(r.body, "allowUpload", allowReceive);
            boolean allowClipboard = Json.bool(r.body, "allowClipboard", true);
            boolean allowSyncDelete = Json.bool(r.body, "allowSyncDelete", false);
            boolean autoAccept = Json.bool(r.body, "autoAccept", false);
            if (autoAccept && (!allowReceive || cfg.peerCode(id) == null))
                throw new ApiError(409, "Pair the device and allow incoming transfers before enabling automatic acceptance");
            cfg.updatePeerProfile(id, alias, group, Json.bool(r.body, "favorite", false), autoAccept, icon);
            cfg.updatePeerPermissions(id, allowReceive, allowBrowse, allowDownload, allowUpload, allowClipboard, allowSyncDelete);
            return peerInfo(peers.get(id));
        });

        registerRoute("GET", "/api/peers/groups", r -> {
            Map<String, Map<String, Object>> groups = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Peers.Peer peer : peers.all()) {
                String group = String.valueOf(cfg.peerProfile(peer.id).getOrDefault("group", "")).trim();
                if (group.isEmpty()) continue;
                Map<String, Object> summary = groups.computeIfAbsent(group,
                        ignored -> Json.map("name", group, "devices", 0L, "online", 0L, "favourites", 0L));
                summary.put("devices", Json.num(summary, "devices", 0) + 1);
                if (peers.online(peer) && !cfg.peerBlocked(peer.id))
                    summary.put("online", Json.num(summary, "online", 0) + 1);
                if (Boolean.TRUE.equals(cfg.peerProfile(peer.id).get("favorite")))
                    summary.put("favourites", Json.num(summary, "favourites", 0) + 1);
            }
            return Json.map("groups", new ArrayList<>(groups.values()));
        });

        registerRoute("GET", "/api/peers/activity", r -> {
            String id = r.q("id");
            if (id.isBlank() || !cfg.knownPeers().containsKey(id)) throw new ApiError(404, "Unknown device");
            List<Object> items = new ArrayList<>();
            long sent = 0, received = 0, sentBytes = 0, receivedBytes = 0;
            int successful = 0, failed = 0;
            for (Map<String, Object> item : history.list()) {
                if (!id.equals(Json.str(item, "peerId", ""))) continue;
                String direction = Json.str(item, "direction", "");
                long bytes = Math.max(0, Json.num(item, "total", 0));
                if ("send".equals(direction)) { sent++; sentBytes += bytes; }
                else if ("receive".equals(direction)) { received++; receivedBytes += bytes; }
                if ("done".equals(Json.str(item, "status", ""))) successful++;
                else failed++;
                if (items.size() < 30) items.add(item);
            }
            return Json.map("sent", sent, "received", received, "sentBytes", sentBytes,
                    "receivedBytes", receivedBytes, "successful", successful, "failed", failed, "items", items);
        });

        registerRoute("POST", "/api/peers/revoke", r -> {
            String id = Json.str(r.body, "id", "");
            if (id.isBlank() || !cfg.knownPeers().containsKey(id)) throw new ApiError(404, "Unknown device");
            cfg.clearPeerCode(id);
            Peers.Peer peer = peers.get(id);
            return peer == null ? Json.map("ok", true, "revoked", true) : peerInfo(peer);
        });

        registerRoute("POST", "/api/peers/forget", r -> {
            String id = Json.str(r.body, "id", "");
            cfg.forgetPeer(id);
            Peers.Peer p = peers.get(id);
            if (p != null && !p.manual && peers.online(p)) {
                // still visible on the network: just forget the code
            } else {
                peers.remove(id);
            }
            return Json.map("ok", true);
        });

        registerRoute("POST", "/api/shutdown", r -> {
            Thread t = new Thread(() -> {
                try { Thread.sleep(200); } catch (InterruptedException ignored) { }
                System.exit(0);
            });
            t.setDaemon(true);
            t.start();
            return Json.map("ok", true);
        });
    }
}

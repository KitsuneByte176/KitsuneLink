package lt.net;

import lt.Engine;
import lt.Json;

import java.io.EOFException;
import java.io.IOException;
import java.net.*;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.*;

/** Accepts connections from other devices and hands each request to the registered Ops. */
public final class Server {
    private final Engine engine;
    private ServerSocket ss;
    private volatile boolean running;
    // ip -> {failure count, window start}. Slows down people guessing pairing codes.
    private final ConcurrentHashMap<String, long[]> fails = new ConcurrentHashMap<>();
    // Track sockets from accept through handshake/session so stop() can unblock socket reads.
    private final java.util.Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();
    private final java.util.Set<PeerTransport> activeTransports = ConcurrentHashMap.newKeySet();
    // Bound unauthenticated and authenticated sessions; never create an unbounded number of threads.
    private final ThreadPoolExecutor sessions = new ThreadPoolExecutor(
            8, 16, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
            r -> { Thread t = new Thread(r, "lt-session"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.AbortPolicy());

    public Server(Engine engine) { this.engine = engine; }

    public void start(int port) throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        running = true;
        Thread t = new Thread(this::acceptLoop, "lt-accept");
        t.setDaemon(true);
        t.start();
        Engine.log("Listening for other devices on TCP port " + port);
    }

    public void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (IOException ignored) { }
        for (Socket socket : activeSockets) closeQuietly(socket);
        for (PeerTransport transport : activeTransports) {
            try { transport.close(); } catch (IOException ignored) { }
        }
        // Closing sockets unblocks workers. Give them a short graceful window to finish
        // audit writes and cleanup before resorting to interruption.
        sessions.shutdown();
        try {
            if (!sessions.awaitTermination(1_500, TimeUnit.MILLISECONDS)) sessions.shutdownNow();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            sessions.shutdownNow();
        }
    }

    /** Actual bound port; useful when the server was started with port 0. */
    public int localPort() { return ss == null ? -1 : ss.getLocalPort(); }

    int activeSocketCount() { return activeSockets.size(); }
    int queuedSessionCount() { return sessions.getQueue().size(); }
    int sessionCapacity() { return sessions.getMaximumPoolSize() + ((ArrayBlockingQueue<?>) sessions.getQueue()).remainingCapacity()
            + sessions.getQueue().size(); }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = ss.accept();
                s.setTcpNoDelay(true);
                activeSockets.add(s);
                try {
                    s.setSoTimeout(60_000);
                    sessions.execute(() -> handle(s));
                } catch (RejectedExecutionException overloaded) {
                    activeSockets.remove(s);
                    closeQuietly(s);
                }
            } catch (IOException e) {
                if (running) Engine.log("Accept failed: " + e);
            }
        }
    }

    private boolean blocked(String ip) {
        long[] f = fails.get(ip);
        if (f == null) return false;
        if (System.currentTimeMillis() - f[1] > 60_000) { fails.remove(ip); return false; }
        return f[0] >= 8;
    }

    private long recordFailure(String ip) {
        if (fails.size() > 4096) {
            long cutoff = System.currentTimeMillis() - 60_000;
            fails.entrySet().removeIf(entry -> entry.getValue()[1] < cutoff);
            if (fails.size() > 4096) fails.clear();
        }
        long[] state = fails.compute(ip, (k, v) -> {
            long now = System.currentTimeMillis();
            if (v == null || now - v[1] > 60_000) return new long[]{1, now};
            v[0]++;
            return v;
        });
        return state[0];
    }

    private void handle(Socket s) {
        handleTransport(new SocketPeerTransport(s), s);
    }

    /**
     * Handles an already-connected reliable byte stream. This is the common
     * authenticated session path for TCP and optional relay transports.
     */
    public void handleTransport(PeerTransport transport) {
        handleTransport(transport, null);
    }

    /** Connects this desktop as the receiving peer in an optional relay room. */
    public void handleRelayRoom(String relayHost, int relayPort, byte[] roomToken,
                                javax.net.ssl.SSLSocketFactory socketFactory,
                                int timeoutMillis) throws IOException {
        Socket raw = new Socket();
        activeSockets.add(raw);
        javax.net.ssl.SSLSocket socket = null;
        boolean handedOff = false;
        try {
            raw.connect(new InetSocketAddress(relayHost, relayPort), timeoutMillis);
            socket = (javax.net.ssl.SSLSocket) socketFactory.createSocket(raw, relayHost, relayPort, true);
            activeSockets.remove(raw);
            activeSockets.add(socket);
            socket.setSoTimeout(timeoutMillis);
            javax.net.ssl.SSLParameters tlsParameters = socket.getSSLParameters();
            tlsParameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(tlsParameters);
            socket.setEnabledProtocols(java.util.Arrays.stream(socket.getSupportedProtocols())
                    .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
            socket.startHandshake();
            PeerTransport transport = RelayPeerTransport.connect(socket, roomToken, 1, timeoutMillis);
            handedOff = true;
            handleTransport(transport, socket);
        } finally {
            if (!handedOff) {
                if (socket != null) {
                    activeSockets.remove(socket);
                    closeQuietly(socket);
                } else {
                    activeSockets.remove(raw);
                    closeQuietly(raw);
                }
            }
        }
    }

    /**
     * Starts the desktop as relay role 1 without blocking the UI/API caller.
     * The normal SecureChannel and operation dispatcher are reused unchanged.
     */
    public void startRelayRoom(String relayHost, int relayPort, byte[] roomToken,
                               javax.net.ssl.SSLSocketFactory socketFactory,
                               int timeoutMillis) {
        byte[] token = roomToken == null ? null : roomToken.clone();
        if (token == null || token.length != 32) throw new IllegalArgumentException("Relay room token must be 32 bytes");
        try {
            sessions.execute(() -> {
                try {
                    handleRelayRoom(relayHost, relayPort, token, socketFactory, timeoutMillis);
                } catch (IOException failure) {
                    Engine.log("Optional relay session could not be started: " + failure.getClass().getSimpleName());
                } finally {
                    java.util.Arrays.fill(token, (byte) 0);
                }
            });
        } catch (RejectedExecutionException overloaded) {
            java.util.Arrays.fill(token, (byte) 0);
            throw overloaded;
        }
    }

    private void handleTransport(PeerTransport transport, Socket acceptedSocket) {
        activeTransports.add(transport);
        String ip = transport.remoteAddress();
        try {
            if (blocked(ip)) return;
            SecureChannel ch;
            boolean peerValidated = false;
            try {
                String oneTimeCode = engine.cfg.oneTimeCode();
                if (oneTimeCode == null) {
                    ch = SecureChannel.server(transport, engine.identity(), engine.cfg.code(), engine.cfg.encryption());
                } else {
                    synchronized (engine.cfg) {
                        oneTimeCode = engine.cfg.oneTimeCode();
                        ch = SecureChannel.server(transport, engine.identity(), engine.cfg.code(), oneTimeCode, engine.cfg.encryption());
                        if (ch.authenticatedWithOneTimeCode()) {
                            if (!ch.encrypted) {
                                ch.sendJson(Json.map("ok", false, "error", "One-time pairing requires encryption to protect the persistent credential exchange. Enable encryption on at least one device."));
                                ch.close();
                                return;
                            }
                            String reservedFor = engine.cfg.oneTimeCodeReservedBy();
                            if (reservedFor != null && !reservedFor.equals(ch.peerId)) {
                                ch.sendJson(Json.map("ok", false, "error", "The one-time pairing code is already reserved for another device."));
                                ch.close();
                                return;
                            }
                            if (!engine.cfg.pinPeerKey(ch.peerId, ch.peerSigningKey) || engine.cfg.peerBlocked(ch.peerId)) {
                                Engine.log("Rejected one-time pairing from an untrusted or revoked device " + ch.peerId);
                                ch.close();
                                return;
                            }
                            if (!engine.cfg.reserveOneTimeCode(oneTimeCode, ch.peerId)) {
                                ch.close();
                                return;
                            }
                            peerValidated = true;
                        }
                    }
                }
            } catch (SecureChannel.ProbeClosed e) {
                return;
            } catch (SecureChannel.AuthException e) {
                long attempts = recordFailure(ip);
                engine.cfg.securityEvent("authentication_failure", "", "Rejected pairing attempt from " + ip + " (attempt " + attempts + "): " + e.getMessage());
                if (attempts == 8) engine.cfg.securityEvent("pairing_throttled", "", "Temporarily throttled repeated pairing failures from " + ip);
                Engine.log(e.getMessage());
                try { Thread.sleep(Math.min(2_000L, 300L + attempts * 200L)); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return;
            } catch (IOException e) {
                return;
            }
            fails.remove(ip);
            if (!peerValidated && !engine.cfg.pinPeerKey(ch.peerId, ch.peerSigningKey)) {
                Engine.log("Rejected changed identity key for device " + ch.peerId);
                ch.close();
                return;
            }
            if (!peerValidated && engine.cfg.peerBlocked(ch.peerId)) {
                Engine.log("Rejected connection from revoked device " + ch.peerId);
                ch.close();
                return;
            }
            Engine.Session session = new Engine.Session(ch, ip);
            boolean pairingConfirmationRequired = ch.authenticatedWithOneTimeCode();
            try {
                while (true) {
                    Map<String, Object> req = ch.recvJson();
                    String op = Json.str(req, "op", "");
                    if (op.equals("bye")) break;
                    if (pairingConfirmationRequired) {
                        if (!op.equals("pairing.confirm")) {
                            ch.sendJson(Json.map("ok", false, "error", "One-time pairing must be confirmed before other operations."));
                            break;
                        }
                        pairingConfirmationRequired = false;
                    }
                    Engine.Op h = engine.ops.get(op);
                    if (h == null) {
                        ch.sendJson(Json.map("ok", false, "error", "Unknown operation: " + op));
                        continue;
                    }
                    h.handle(session, req);
                }
            } catch (EOFException | SocketException | SocketTimeoutException quiet) {
                // other side hung up, or sat idle
            } catch (Exception e) {
                Engine.log("Session with " + ch.peerName + " ended: " + e);
                try { ch.sendJson(Json.map("ok", false, "error", String.valueOf(e.getMessage()))); } catch (IOException ignored) { }
            } finally {
                ch.close();
            }
        } finally {
            activeTransports.remove(transport);
            if (acceptedSocket != null) activeSockets.remove(acceptedSocket);
            try { transport.close(); } catch (IOException ignored) { }
            if (acceptedSocket != null) closeQuietly(acceptedSocket);
        }
    }

    private static void closeQuietly(Socket s) {
        try { s.close(); } catch (IOException ignored) { }
    }
}

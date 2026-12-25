package lt.net;

import lt.Config;
import lt.Engine;
import lt.Json;

import java.net.InetAddress;
import java.net.Socket;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Real loopback TCP integration checks for handshake, encrypted frames, probes, overload and shutdown. */
public final class ServerTcpIntegrationRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("lt-server-integration");
        Config cfg = new Config(home);
        Engine engine = new Engine(cfg, 0, 0, 0, Map.of());
        CountDownLatch echoed = new CountDownLatch(1);
        engine.registerOp("echo", (session, req) -> {
            session.ch.sendJson(Json.map("ok", true, "value", Json.str(req, "value", "")));
            echoed.countDown();
        });

        Server server = new Server(engine);
        server.start(0);
        int port = server.localPort();
        if (port <= 0) throw new AssertionError("ephemeral TCP port was not bound");

        // Successful authenticated and encrypted request/response.
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
             SecureChannel client = SecureChannel.client(socket,
                     new SecureChannel.Identity("integration-client", "Integration Client"),
                     cfg.code(), true, cfg.deviceId())) {
            if (!client.encrypted) throw new AssertionError("encryption was not negotiated");
            client.sendJson(Json.map("op", "echo", "value", "tcp-round-trip"));
            Map<String, Object> response = client.recvJson();
            if (!Json.bool(response, "ok", false)
                    || !"tcp-round-trip".equals(Json.str(response, "value", ""))) {
                throw new AssertionError("encrypted TCP round-trip failed: " + response);
            }
            if (!echoed.await(2, TimeUnit.SECONDS)) throw new AssertionError("server operation did not run");
        }

        // A device probe must be handled as a normal, non-error disconnect.
        try (Socket probe = new Socket(InetAddress.getLoopbackAddress(), port)) {
            SecureChannel.Identity identity = SecureChannel.probe(probe,
                    new SecureChannel.Identity("probe-client", "Probe Client"));
            if (!cfg.deviceId().equals(identity.id())) throw new AssertionError("probe returned wrong identity");
        }

        // Legacy protocol markers must be rejected; there is no unsigned M3 fallback.
        try (Socket legacy = new Socket(InetAddress.getLoopbackAddress(), port)) {
            DataOutputStream out = new DataOutputStream(legacy.getOutputStream());
            out.writeInt(4);
            out.write(new byte[]{'L', 'T', 'F', '1'});
            out.flush();
            legacy.setSoTimeout(2_000);
            if (legacy.getInputStream().read() != -1)
                throw new AssertionError("legacy handshake received a response instead of failing closed");
        }

        // Incorrect pairing code must not establish an authenticated session.
        boolean rejected = false;
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            try (SecureChannel ignored = SecureChannel.client(socket,
                    new SecureChannel.Identity("bad-client", "Bad Client"),
                    "ZZZZZ-ZZZZZ", true, cfg.deviceId())) {
                // A random wrong code could theoretically match only if the generated code matched it.
                throw new AssertionError("wrong pairing code was accepted");
            }
        } catch (SecureChannel.AuthException expected) {
            rejected = true;
        }
        if (!rejected) throw new AssertionError("wrong pairing code was not rejected");

        // A previously paired but revoked device may know the current pairing code; its ID is still blocked.
        cfg.rememberPeer("revoked-client", "Revoked Client", "127.0.0.1", port, true);
        cfg.setPeerCode("revoked-client", "ABCDEFGHJK");
        cfg.clearPeerCode("revoked-client");
        boolean revokedRejected = false;
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
             SecureChannel client = SecureChannel.client(socket,
                     new SecureChannel.Identity("revoked-client", "Revoked Client"), cfg.code(), true, cfg.deviceId())) {
            client.sendJson(Json.map("op", "echo", "value", "must-not-run"));
            try { client.recvJson(); } catch (Exception expected) { revokedRejected = true; }
        }
        if (!revokedRejected) throw new AssertionError("revoked device was allowed to use the authenticated session");

        System.out.println("Revocation rejection check passed");
        // Hold incomplete handshakes open; accepted sockets must remain bounded.
        Socket[] slow = new Socket[55];
        try {
            for (int i = 0; i < slow.length; i++) {
                try {
                    slow[i] = new Socket();
                    slow[i].connect(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port), 300);
                } catch (Exception ignored) {
                    if (slow[i] != null) try { slow[i].close(); } catch (Exception ignoredClose) { }
                    slow[i] = null; // OS backlog may reject excess test clients.
                }
            }
            Thread.sleep(500);
            if (server.activeSocketCount() > 48)
                throw new AssertionError("session capacity exceeded: " + server.activeSocketCount());
        } finally {
            for (Socket socket : slow) if (socket != null) try { socket.close(); } catch (Exception ignored) { }
        }

        System.out.println("Bounded-session check passed");
        // A live authenticated idle socket must be closed promptly by stop(), not wait for SO_TIMEOUT.
        Socket idleSocket = new Socket(InetAddress.getLoopbackAddress(), port);
        idleSocket.setSoTimeout(3_000);
        SecureChannel idle = SecureChannel.client(idleSocket,
                new SecureChannel.Identity("shutdown-client", "Shutdown Client"),
                cfg.code(), true, cfg.deviceId());
        long started = System.nanoTime();
        server.stop();
        System.out.println("Server stop returned; checking idle socket closure");
        try {
            idle.recvJson();
            throw new AssertionError("server shutdown left idle connection open");
        } catch (Exception expected) { /* socket was closed by stop */ }
        idle.close();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (elapsedMs > 2_000) throw new AssertionError("server shutdown took too long: " + elapsedMs + "ms");
        engine.pool.shutdownNow();
        engine.scheduler.shutdownNow();
        System.out.println("TCP integration regression checks passed");
    }
}

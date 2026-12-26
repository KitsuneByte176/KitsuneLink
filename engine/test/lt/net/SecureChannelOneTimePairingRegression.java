package lt.net;

import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** Confirms the existing encrypted frame protocol can authenticate a temporary code and exchange the persistent one. */
public final class SecureChannelOneTimePairingRegression {
    public static void main(String[] args) throws Exception {
        String persistent = "ABCD2345EF";
        String temporary = "JKMN6789PQ";
        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        SecureChannel.Identity serverIdentity = new SecureChannel.Identity("server-id", "Server", generator.generateKeyPair());
        SecureChannel.Identity clientIdentity = new SecureChannel.Identity("client-id", "Client", generator.generateKeyPair());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (ServerSocket listener = new ServerSocket(0)) {
            Thread server = new Thread(() -> {
                try (Socket socket = listener.accept();
                     SecureChannel channel = SecureChannel.server(new SocketPeerTransport(socket), serverIdentity, persistent, temporary, true)) {
                    if (!channel.authenticatedWithOneTimeCode()) throw new AssertionError("server did not identify temporary-code authentication");
                    Map<String, Object> request = channel.recvJson();
                    if (!"pairing.confirm".equals(request.get("op"))) throw new AssertionError("missing pairing confirmation");
                    channel.sendJson(Map.of("ok", true, "permanentCode", persistent));
                } catch (Throwable ex) { failure.set(ex); }
            });
            server.start();
            try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort());
                 SecureChannel channel = SecureChannel.client(new SocketPeerTransport(socket), clientIdentity, temporary, true, "server-id")) {
                channel.sendJson(Map.of("op", "pairing.confirm"));
                Map<String, Object> response = channel.recvJson();
                if (!Boolean.TRUE.equals(response.get("ok")) || !persistent.equals(response.get("permanentCode")))
                    throw new AssertionError("persistent credential was not exchanged over the secure channel");
            }
            server.join(10_000);
            if (server.isAlive()) throw new AssertionError("server handshake did not finish");
            if (failure.get() != null) throw new AssertionError("server side failed", failure.get());
        }
        // The long-lived code must remain accepted while a one-time code is active.
        try (ServerSocket listener = new ServerSocket(0)) {
            AtomicReference<Throwable> persistentFailure = new AtomicReference<>();
            Thread server = new Thread(() -> {
                try (Socket socket = listener.accept();
                     SecureChannel channel = SecureChannel.server(socket, serverIdentity, persistent, temporary, true)) {
                    if (channel.authenticatedWithOneTimeCode()) throw new AssertionError("persistent credential misidentified as temporary");
                    channel.sendJson(Map.of("ok", true));
                } catch (Throwable ex) { persistentFailure.set(ex); }
            });
            server.start();
            try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort());
                 SecureChannel channel = SecureChannel.client(socket, clientIdentity, persistent, true, "server-id")) {
                Map<String, Object> response = channel.recvJson();
                if (!Boolean.TRUE.equals(response.get("ok"))) throw new AssertionError("persistent credential was not accepted");
            }
            server.join(10_000);
            if (server.isAlive()) throw new AssertionError("persistent-code handshake did not finish");
            if (persistentFailure.get() != null) throw new AssertionError("persistent-code server failed", persistentFailure.get());
        }
        System.out.println("SecureChannelOneTimePairingRegression: PASS");
    }
}

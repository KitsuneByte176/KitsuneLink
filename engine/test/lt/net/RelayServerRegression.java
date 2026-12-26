package lt.net;

import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.*;

public final class RelayServerRegression {
    public static void main(String[] args) throws Exception {
        try (ServerSocket listener = new ServerSocket(0);
             RelayServer relay = new RelayServer(listener)) {
            relay.start();
            byte[] token = new byte[32];
            new SecureRandom().nextBytes(token);
            ExecutorService clients = Executors.newFixedThreadPool(2);
            try {
                Future<byte[]> receiver = clients.submit(() -> {
                    try (Socket raw = new Socket("127.0.0.1", listener.getLocalPort());
                         PeerTransport transport = RelayPeerTransport.connect(raw, token, 1, 5000)) {
                        byte[] received = new byte[5];
                        new java.io.DataInputStream(transport.input()).readFully(received);
                        transport.output().write(new byte[]{9,8,7});
                        transport.output().flush();
                        return received;
                    }
                });
                Future<byte[]> sender = clients.submit(() -> {
                    try (Socket raw = new Socket("127.0.0.1", listener.getLocalPort());
                         PeerTransport transport = RelayPeerTransport.connect(raw, token, 0, 5000)) {
                        transport.output().write(new byte[]{1,2,3,4,5});
                        transport.output().flush();
                        byte[] received = new byte[3];
                        new java.io.DataInputStream(transport.input()).readFully(received);
                        return received;
                    }
                });
                if (!Arrays.equals(sender.get(10, TimeUnit.SECONDS), new byte[]{9,8,7}))
                    throw new AssertionError("reverse relay stream mismatch");
                if (!Arrays.equals(receiver.get(10, TimeUnit.SECONDS), new byte[]{1,2,3,4,5}))
                    throw new AssertionError("forward relay stream mismatch");
                long roomDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (relay.activeRoomCount() != 0 && System.nanoTime() < roomDeadline) Thread.sleep(10);
                if (relay.activeRoomCount() != 0) throw new AssertionError("relay room did not close after both peers disconnected");
                try (Socket replay = new Socket("127.0.0.1", listener.getLocalPort())) {
                    try {
                        RelayPeerTransport.connect(replay, token, 0, 5000);
                        throw new AssertionError("consumed relay room token was replayed");
                    } catch (java.io.IOException expected) { }
                }
            } finally {
                clients.shutdownNow();
            }
        }
        encryptedLtf2Session();
        System.out.println("RelayServerRegression: PASS");
    }

    private static void encryptedLtf2Session() throws Exception {
        try (ServerSocket listener = new ServerSocket(0);
             RelayServer relay = new RelayServer(listener)) {
            relay.start();
            byte[] token = new byte[32];
            new SecureRandom().nextBytes(token);
            var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
            SecureChannel.Identity serverIdentity = new SecureChannel.Identity(
                    "relay-server", "Relay test server", generator.generateKeyPair());
            SecureChannel.Identity clientIdentity = new SecureChannel.Identity(
                    "relay-client", "Relay test client", generator.generateKeyPair());
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> server = executor.submit(() -> {
                    try (Socket raw = new Socket("127.0.0.1", listener.getLocalPort());
                         PeerTransport transport = RelayPeerTransport.connect(raw, token, 1, 5000);
                         SecureChannel channel = SecureChannel.server(
                                 transport, serverIdentity, "123456", true)) {
                        var request = channel.recvJson();
                        if (!"relay.ping".equals(request.get("op"))) return false;
                        channel.sendJson(java.util.Map.of("ok", true, "echo", request.get("op")));
                        SecureChannel.Frame fileChunk = channel.recv();
                        if (fileChunk.type() != SecureChannel.T_DATA || fileChunk.body().length != 256 * 1024)
                            return false;
                        String digest = java.util.HexFormat.of().formatHex(
                                java.security.MessageDigest.getInstance("SHA-256").digest(fileChunk.body()));
                        channel.sendJson(java.util.Map.of("ok", true, "op", "file.accepted", "sha256", digest));
                        return true;
                    }
                });
                try (Socket raw = new Socket("127.0.0.1", listener.getLocalPort());
                     PeerTransport transport = RelayPeerTransport.connect(raw, token, 0, 5000);
                     SecureChannel channel = SecureChannel.client(
                             transport, clientIdentity, "123456", true, serverIdentity.id())) {
                    channel.sendJson(java.util.Map.of("op", "relay.ping"));
                    var response = channel.recvJson();
                    if (!Boolean.TRUE.equals(response.get("ok")) ||
                            !"relay.ping".equals(response.get("echo"))) {
                        throw new AssertionError("encrypted LTF2 relay exchange failed");
                    }
                    byte[] fileChunk = new byte[256 * 1024];
                    new SecureRandom().nextBytes(fileChunk);
                    String expectedDigest = java.util.HexFormat.of().formatHex(
                            java.security.MessageDigest.getInstance("SHA-256").digest(fileChunk));
                    channel.send(SecureChannel.T_DATA, fileChunk, 0, fileChunk.length);
                    var accepted = channel.recvJson();
                    if (!Boolean.TRUE.equals(accepted.get("ok")) ||
                            !"file.accepted".equals(accepted.get("op")) ||
                            !expectedDigest.equals(accepted.get("sha256"))) {
                        throw new AssertionError("encrypted LTF2 relay file chunk digest mismatch");
                    }
                }
                if (!server.get(10, TimeUnit.SECONDS)) throw new AssertionError("relay server did not receive LTF2 request");
            } finally {
                executor.shutdownNow();
            }
        }
    }
}

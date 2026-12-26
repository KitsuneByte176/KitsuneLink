package lt.net;

import lt.net.DirectTransportProvider;
import lt.net.WebRtcDirectTransportProvider;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** CI harness for a real Flutter-WebRTC to Java-WebRTC encrypted LTF2 transfer. */
public final class WebRtcInteropServer {
    private WebRtcInteropServer() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: WebRtcInteropServer <port> <pairing-code> <output-dir>");
        }
        int port = Integer.parseInt(args[0]);
        String pairingCode = args[1];
        Path output = Path.of(args[2]);
        Files.createDirectories(output);

        SecureChannel.Identity identity = new SecureChannel.Identity(
                "desktop-webrtc-ci", "KitsuneLink WebRTC CI desktop",
                KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        Files.write(output.resolve("desktop-public-key.der"), identity.signingKey().getPublic().getEncoded());

        ExecutorService workers = Executors.newFixedThreadPool(2);
        CompletableFuture<String> directTransfer = new CompletableFuture<>();
        WebRtcDirectTransportProvider provider = new WebRtcDirectTransportProvider();
        try (ServerSocket listener = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
            System.out.println("READY");
            System.out.flush();
            try (Socket socket = listener.accept();
                 SecureChannel control = SecureChannel.server(
                         new SocketPeerTransport(socket), identity, pairingCode, true)) {
                DirectTransportProvider.Session directSession = null;
                try {
                    try {
                        while (true) {
                            Map<String, Object> request = control.recvJson();
                        String op = String.valueOf(request.get("op"));
                        if ("pairing.confirm".equals(op)) {
                            control.sendJson(Map.of("ok", true));
                        } else if ("network.webrtc.offer".equals(op)) {
                            String sdp = String.valueOf(request.get("sdp"));
                            directSession = provider.answer(control.peerId, sdp, incoming ->
                                    workers.execute(() -> serveDirect(incoming, identity, pairingCode, directTransfer)));
                            control.sendJson(Map.of(
                                    "ok", true,
                                    "op", "network.webrtc.answer",
                                    "sdp", directSession.answerSdp()));
                        } else if ("network.webrtc.keepalive".equals(op)) {
                            control.sendJson(Map.of("ok", true, "op", "network.webrtc.keepalive"));
                        } else if ("network.webrtc.restart".equals(op)) {
                            if (directSession == null) {
                                control.sendJson(Map.of("ok", false, "op", "network.webrtc.unavailable"));
                            } else {
                                String answer = directSession.restart(String.valueOf(request.get("sdp")));
                                control.sendJson(Map.of(
                                        "ok", true,
                                        "op", "network.webrtc.restart.answer",
                                        "sdp", answer));
                            }
                        } else if ("bye".equals(op)) {
                            break;
                            } else {
                                throw new IllegalStateException("Unexpected control operation: " + op);
                            }
                        }
                    } catch (EOFException | SocketException disconnected) {
                        // The mobile closes the retained signaling session after the direct transfer.
                    }
                } finally {
                    if (directSession != null) directSession.close();
                }
            }
            String digest = directTransfer.get(45, TimeUnit.SECONDS);
            System.out.println("DESKTOP_WEBRTC_INTEROP_OK:" + digest);
            System.out.flush();
        } finally {
            workers.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static void serveDirect(PeerTransport transport, SecureChannel.Identity identity,
                                    String pairingCode, CompletableFuture<String> completed) {
        try (SecureChannel channel = SecureChannel.server(transport, identity, pairingCode, true)) {
            Map<String, Object> confirmation = channel.recvJson();
            if (!"pairing.confirm".equals(confirmation.get("op")))
                throw new IllegalStateException("Direct channel missing pairing confirmation");
            channel.sendJson(Map.of("ok", true));

            Map<String, Object> offer = channel.recvJson();
            if (!"offer".equals(offer.get("op")) || ((Number) offer.get("count")).intValue() != 1)
                throw new IllegalStateException("Unexpected direct file offer");
            channel.sendJson(Map.of("ok", true, "accept", true, "resume", false));

            Map<String, Object> metadata = channel.recvJson();
            if (!"file".equals(metadata.get("t")))
                throw new IllegalStateException("Missing direct file metadata");
            long expectedSize = ((Number) metadata.get("size")).longValue();
            if (expectedSize != 700_000) throw new IllegalStateException("Unexpected test file size");

            ByteArrayOutputStream received = new ByteArrayOutputStream((int) expectedSize);
            while (received.size() < expectedSize) {
                SecureChannel.Frame frame = channel.recv();
                if (frame.type() != SecureChannel.T_DATA)
                    throw new IllegalStateException("Expected direct LTF2 data frame");
                received.write(frame.body());
                if (received.size() > expectedSize)
                    throw new IllegalStateException("Received more direct bytes than declared");
            }
            String digest = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(received.toByteArray()));
            if (!digest.equals(metadata.get("sha256")))
                throw new IllegalStateException("Direct transfer SHA-256 mismatch");
            Map<String, Object> end = channel.recvJson();
            if (!"end".equals(end.get("t")) || !digest.equals(end.get("sha256")))
                throw new IllegalStateException("Invalid direct file end marker");
            Map<String, Object> done = channel.recvJson();
            if (!"done".equals(done.get("t")))
                throw new IllegalStateException("Missing direct transfer completion marker");
            channel.sendJson(Map.of("ok", true));
            completed.complete(digest);
        } catch (Exception failure) {
            completed.completeExceptionally(failure);
            throw new CompletionException(failure);
        }
    }
}

package lt.net;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.SecureRandom;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/** CI-only real Java relay + desktop LTF2 peer used by the Flutter interoperability test. */
public final class RelayInteropServer {
    private RelayInteropServer() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 6) {
            System.err.println("Usage: RelayInteropServer <relay-port> <keystore.p12> <password> <token-hex> <pairing-code> <output-dir>");
            System.exit(2);
        }
        int relayPort = Integer.parseInt(args[0]);
        int rendezvousPort = relayPort - 1;
        char[] password = args[2].toCharArray();
        byte[] token = HexFormat.of().parseHex(args[3]);
        String pairingCode = args[4];
        Path outputDir = Path.of(args[5]);
        if (token.length != 32 || pairingCode.length() != 10) throw new IllegalArgumentException("Invalid test credentials");

        SSLContext context;
        SSLContext clientContext;
        try {
            context = RelayServer.serverContext(Path.of(args[1]), password);
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(Path.of(args[1]))) {
                keyStore.load(in, password);
            }
            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
            trustStore.setCertificateEntry("relay-test", keyStore.getCertificate("kitsunelink-interop"));
            TrustManagerFactory trust = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trustStore);
            clientContext = SSLContext.getInstance("TLS");
            clientContext.init(null, trust.getTrustManagers(), new SecureRandom());
        } finally {
            java.util.Arrays.fill(password, '\0');
        }

        SSLServerSocket relayListener = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
        relayListener.setReuseAddress(true);
        relayListener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), relayPort));
        relayListener.setEnabledProtocols(java.util.Arrays.stream(relayListener.getSupportedProtocols())
                .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
        SSLServerSocket rendezvousListener = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
        rendezvousListener.setReuseAddress(true);
        rendezvousListener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), rendezvousPort));
        rendezvousListener.setEnabledProtocols(java.util.Arrays.stream(rendezvousListener.getSupportedProtocols())
                .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));

        SecureChannel.Identity identity = new SecureChannel.Identity(
                "desktop-interop", "KitsuneLink Java CI desktop",
                KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        long now = System.currentTimeMillis();
        int unavailableDirectPort;
        try (ServerSocket unused = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            unavailableDirectPort = unused.getLocalPort();
        }
        PeerCandidate candidate = new PeerCandidate(identity.id(), PeerCandidate.Kind.HOST,
                "127.0.0.1", unavailableDirectPort, now + 240_000);
        SignedPeerAnnouncement announcement = SignedPeerAnnouncement.create(identity, List.of(candidate), now);
        Files.createDirectories(outputDir);
        String invite = NetworkInvitation.encode(identity.id(), identity.signingKey().getPublic().getEncoded(),
                "127.0.0.1", rendezvousPort, "127.0.0.1", relayPort, token, now + 300_000);
        Files.writeString(outputDir.resolve("invitation.txt"), invite);

        try (RelayServer relay = new RelayServer(relayListener);
             RendezvousServer rendezvous = new RendezvousServer(rendezvousListener)) {
            relay.start();
            rendezvous.start();
            RendezvousClient.publishTls("127.0.0.1", rendezvousPort, token,
                    announcement.encode(), clientContext.getSocketFactory(), 10_000);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<?> desktop = executor.submit(() -> serveDesktopPeer(
                        relayPort, token, pairingCode, clientContext, identity));
                System.out.println("READY");
                System.out.flush();
                desktop.get(90, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }
        } finally {
            java.util.Arrays.fill(token, (byte) 0);
        }
    }

    private static void serveDesktopPeer(int port, byte[] token, String code, SSLContext clientContext, SecureChannel.Identity identity) {
        try (PeerTransport transport = RelayPeerTransport.connectTls(
                    "127.0.0.1", port, token, 1, clientContext.getSocketFactory(), 300_000);
             SecureChannel channel = SecureChannel.server(
                    transport, identity,
                    code, true)) {
            Map<String, Object> confirmation = channel.recvJson();
            if (!"pairing.confirm".equals(confirmation.get("op")))
                throw new IllegalStateException("Missing pairing.confirm");
            channel.sendJson(Map.of("ok", true));

            Map<String, Object> offer = channel.recvJson();
            if (!"offer".equals(offer.get("op")) || ((Number) offer.get("count")).intValue() != 1)
                throw new IllegalStateException("Unexpected mobile file offer");
            channel.sendJson(Map.of("ok", true, "accept", true, "resume", false));

            Map<String, Object> metadata = channel.recvJson();
            if (!"file".equals(metadata.get("t"))) throw new IllegalStateException("Missing file metadata");
            long expectedSize = ((Number) metadata.get("size")).longValue();
            if (expectedSize < 1 || expectedSize > 16L * 1024 * 1024)
                throw new IllegalStateException("Interop test file size out of bounds");

            ByteArrayOutputStream received = new ByteArrayOutputStream((int) expectedSize);
            while (received.size() < expectedSize) {
                SecureChannel.Frame frame = channel.recv();
                if (frame.type() != SecureChannel.T_DATA)
                    throw new IllegalStateException("Expected LTF2 data frame");
                received.write(frame.body());
                if (received.size() > expectedSize)
                    throw new IllegalStateException("Received more bytes than declared");
            }
            String digest = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(received.toByteArray()));
            if (!digest.equals(metadata.get("sha256")))
                throw new IllegalStateException("Java received file digest differs from mobile metadata");

            Map<String, Object> end = channel.recvJson();
            if (!"end".equals(end.get("t")) || !digest.equals(end.get("sha256")))
                throw new IllegalStateException("Invalid LTF2 file end marker");
            Map<String, Object> done = channel.recvJson();
            if (!"done".equals(done.get("t")))
                throw new IllegalStateException("Missing LTF2 transfer completion marker");
            channel.sendJson(Map.of("ok", true));
            System.out.println("DESKTOP_INTEROP_OK:" + digest);
            System.out.flush();
        } catch (Exception failure) {
            throw new CompletionException(failure);
        }
    }
}

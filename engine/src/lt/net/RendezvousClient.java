package lt.net;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLParameters;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.*;

/** Client for publishing and retrieving opaque signed rendezvous announcements. */
public final class RendezvousClient {
    private static final byte[] MAGIC = {'K','L','R','V'};
    private static final int VERSION = 1;
    private static final int TOKEN_BYTES = 32;
    private static final int MAX_ANNOUNCEMENT_BYTES = 8192;

    private RendezvousClient() {}

    public static void publishTls(String host, int port, byte[] token, byte[] announcement,
                                  SSLSocketFactory factory, int timeoutMillis) throws IOException {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), timeoutMillis);
            try (SSLSocket socket = (SSLSocket) factory.createSocket(raw, host, port, true)) {
                socket.setSoTimeout(timeoutMillis);
                SSLParameters tlsParameters = socket.getSSLParameters();
                tlsParameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(tlsParameters);
                socket.setEnabledProtocols(Arrays.stream(socket.getSupportedProtocols())
                        .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
                socket.startHandshake();
                publish(socket, token, announcement);
            }
        }
    }

    public static List<byte[]> fetchTls(String host, int port, byte[] token,
                                        SSLSocketFactory factory, int timeoutMillis) throws IOException {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), timeoutMillis);
            try (SSLSocket socket = (SSLSocket) factory.createSocket(raw, host, port, true)) {
                socket.setSoTimeout(timeoutMillis);
                SSLParameters tlsParameters = socket.getSSLParameters();
                tlsParameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(tlsParameters);
                socket.setEnabledProtocols(Arrays.stream(socket.getSupportedProtocols())
                        .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
                socket.startHandshake();
                return fetch(socket, token);
            }
        }
    }

    /** Operates on an already-connected socket for tests and custom trust policies. */
    public static void publish(Socket socket, byte[] token, byte[] announcement) throws IOException {
        validate(token, announcement);
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        header(out, 1, token);
        out.writeInt(announcement.length);
        out.write(announcement);
        out.flush();
        if (in.readUnsignedByte() != 0) throw new IOException("Rendezvous room is full or unavailable");
    }

    public static List<byte[]> fetch(Socket socket, byte[] token) throws IOException {
        if (token == null || token.length != TOKEN_BYTES) throw new IllegalArgumentException("Invitation token must be 32 bytes");
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        header(out, 2, token);
        out.flush();
        if (in.readUnsignedByte() != 0) throw new IOException("Rendezvous lookup failed");
        int count = in.readUnsignedByte();
        if (count > 2) throw new IOException("Rendezvous returned too many announcements");
        List<byte[]> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int length = in.readInt();
            if (length < 64 || length > MAX_ANNOUNCEMENT_BYTES) throw new IOException("Invalid rendezvous announcement length");
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            result.add(bytes);
        }
        return List.copyOf(result);
    }

    /** Fetches only the expected peer's signed, unexpired announcement under its pinned identity key. */
    public static List<SignedPeerAnnouncement> fetchVerifiedTls(
            String host, int port, byte[] token, String expectedDeviceId,
            byte[] pinnedSigningKey, long nowEpochMillis, AnnouncementReplayGuard replayGuard,
            SSLSocketFactory factory, int timeoutMillis) throws IOException, java.security.GeneralSecurityException {
        Objects.requireNonNull(replayGuard, "replayGuard");
        List<byte[]> raw = fetchTls(host, port, token, factory, timeoutMillis);
        List<SignedPeerAnnouncement> verified = new ArrayList<>();
        for (byte[] encoded : raw) {
            SignedPeerAnnouncement announcement;
            try {
                announcement = SignedPeerAnnouncement.decodeAndVerify(
                        encoded, expectedDeviceId, pinnedSigningKey, nowEpochMillis);
            } catch (IOException | java.security.GeneralSecurityException invalid) {
                continue; // Ignore our own envelope and any untrusted room content.
            }
            if (!replayGuard.accept(announcement, nowEpochMillis))
                throw new IOException("Rendezvous announcement replay detected");
            verified.add(announcement);
        }
        return List.copyOf(verified);
    }

    private static void header(DataOutputStream out, int operation, byte[] token) throws IOException {
        out.write(MAGIC);
        out.writeByte(VERSION);
        out.writeByte(operation);
        out.write(token);
    }

    private static void validate(byte[] token, byte[] announcement) {
        if (token == null || token.length != TOKEN_BYTES) throw new IllegalArgumentException("Invitation token must be 32 bytes");
        if (announcement == null || announcement.length < 64 || announcement.length > MAX_ANNOUNCEMENT_BYTES)
            throw new IllegalArgumentException("Invalid signed announcement size");
    }
}

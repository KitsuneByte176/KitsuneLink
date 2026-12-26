package lt.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Bounded UDP connectivity check for an exchanged peer candidate.
 *
 * Both peers must run probe() concurrently on sockets already bound to the
 * advertised local/STUN endpoint. This only confirms a UDP path; it is NOT a
 * reliable transport and must never carry LTF2 frames or file data.
 */
public final class UdpPathProbe {
    private static final byte[] MAGIC = {'K','L','P','1'};
    private static final int REQUEST = 1, RESPONSE = 2, PACKET_SIZE = 21;
    private static final SecureRandom RANDOM = new SecureRandom();

    private UdpPathProbe() {}

    public static boolean probe(DatagramSocket socket, InetSocketAddress remote, int timeoutMillis) throws IOException {
        if (socket == null || socket.isClosed() || !socket.isBound()) throw new IllegalArgumentException("A bound UDP socket is required");
        if (remote == null || remote.isUnresolved() || remote.getPort() < 1) throw new IllegalArgumentException("A resolved peer endpoint is required");
        if (timeoutMillis < 250 || timeoutMillis > 15_000) throw new IllegalArgumentException("Probe timeout must be 250..15000 ms");

        byte[] token = new byte[16];
        RANDOM.nextBytes(token);
        byte[] request = packet(REQUEST, token);
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        int previousTimeout = socket.getSoTimeout();
        try {
            socket.setSoTimeout(150);
            while (System.nanoTime() < deadline) {
                socket.send(new DatagramPacket(request, request.length, remote));
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                socket.setSoTimeout((int)Math.max(1, Math.min(150, remaining / 1_000_000L)));
                byte[] buffer = new byte[256];
                DatagramPacket received = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(received);
                } catch (SocketTimeoutException retry) {
                    continue;
                }
                if (!received.getAddress().equals(remote.getAddress()) || received.getPort() != remote.getPort()) continue;
                if (received.getLength() != PACKET_SIZE || !hasMagic(received.getData())) continue;
                int type = received.getData()[4] & 0xff;
                byte[] receivedToken = Arrays.copyOfRange(received.getData(), 5, PACKET_SIZE);
                if (type == RESPONSE && constantTimeEquals(token, receivedToken)) return true;
                if (type == REQUEST) {
                    byte[] response = packet(RESPONSE, receivedToken);
                    socket.send(new DatagramPacket(response, response.length, received.getAddress(), received.getPort()));
                }
            }
            return false;
        } finally {
            if (!socket.isClosed()) socket.setSoTimeout(previousTimeout);
        }
    }

    /**
     * Bounded responder for a published server-reflexive endpoint. It echoes
     * only small, well-formed KLP1 requests and applies a global response cap.
     * Closing the socket or reaching the candidate expiry stops the loop.
     */
    public static void serve(DatagramSocket socket, long expiresAtEpochMillis) throws IOException {
        if (socket == null || socket.isClosed() || !socket.isBound())
            throw new IllegalArgumentException("A bound UDP socket is required");
        if (expiresAtEpochMillis <= System.currentTimeMillis())
            throw new IllegalArgumentException("A future candidate expiry is required");
        int previousTimeout = socket.getSoTimeout();
        long lastReplyNanos = 0;
        int replies = 0;
        try {
            socket.setSoTimeout(250);
            while (!socket.isClosed() && System.currentTimeMillis() < expiresAtEpochMillis && replies < 6000) {
                byte[] buffer = new byte[64];
                DatagramPacket received = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(received);
                } catch (SocketTimeoutException tick) {
                    continue;
                } catch (java.net.SocketException closed) {
                    if (socket.isClosed()) return;
                    throw closed;
                }
                if (received.getLength() != PACKET_SIZE || !hasMagic(received.getData()) ||
                        (received.getData()[4] & 0xff) != REQUEST) continue;
                long now = System.nanoTime();
                if (lastReplyNanos != 0 && now - lastReplyNanos < 40_000_000L) continue; // max 25 replies/s
                byte[] token = Arrays.copyOfRange(received.getData(), 5, PACKET_SIZE);
                byte[] response = packet(RESPONSE, token);
                socket.send(new DatagramPacket(response, response.length,
                        received.getAddress(), received.getPort()));
                lastReplyNanos = now;
                replies++;
            }
        } finally {
            if (!socket.isClosed()) socket.setSoTimeout(previousTimeout);
        }
    }

    private static byte[] packet(int type, byte[] token) {
        byte[] result = new byte[PACKET_SIZE];
        System.arraycopy(MAGIC, 0, result, 0, MAGIC.length);
        result[4] = (byte) type;
        System.arraycopy(token, 0, result, 5, token.length);
        return result;
    }
    private static boolean hasMagic(byte[] packet) {
        for (int i=0;i<MAGIC.length;i++) if (packet[i] != MAGIC[i]) return false;
        return true;
    }
    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a.length != b.length) return false;
        int diff=0;
        for(int i=0;i<a.length;i++) diff |= a[i]^b[i];
        return diff==0;
    }
}

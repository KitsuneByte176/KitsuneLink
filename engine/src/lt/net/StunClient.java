package lt.net;

import java.io.IOException;
import java.net.*;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Minimal RFC 5389 STUN Binding client for discovering the server-reflexive UDP
 * address of this network interface. STUN is discovery only: it does not relay
 * application data and does not prove that a peer-to-peer path is possible.
 */
public final class StunClient {
    private static final int HEADER_LENGTH = 20;
    private static final int BINDING_REQUEST = 0x0001;
    private static final int BINDING_SUCCESS = 0x0101;
    private static final int MAGIC_COOKIE = 0x2112A442;
    private static final int XOR_MAPPED_ADDRESS = 0x0020;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Endpoint(InetAddress address, int port) {
        public Endpoint {
            if (address == null || port < 1 || port > 65535) throw new IllegalArgumentException("Invalid STUN endpoint");
        }
        @Override public String toString() { return address.getHostAddress() + ":" + port; }
    }

    private StunClient() {}

    public static Endpoint discover(String serverHost, int serverPort, int timeoutMillis) throws IOException {
        validateTimeout(timeoutMillis);
        if (serverHost == null || serverHost.isBlank()) throw new IllegalArgumentException("STUN host is required");
        if (serverPort < 1 || serverPort > 65535) throw new IllegalArgumentException("Invalid STUN port");
        try (DatagramSocket socket = new DatagramSocket()) {
            return discover(socket, new InetSocketAddress(serverHost, serverPort), timeoutMillis);
        }
    }

    /**
     * Discovers the mapped endpoint on the caller's already-bound socket.
     * Keep and reuse this exact socket for UDP probing; using a second socket
     * can produce a different NAT mapping and an unusable advertised port.
     */
    public static Endpoint discover(DatagramSocket socket, InetSocketAddress server,
                                    int timeoutMillis) throws IOException {
        if (socket == null || socket.isClosed()) throw new IllegalArgumentException("Open UDP socket required");
        if (server == null || server.isUnresolved() || server.getPort() < 1)
            throw new IllegalArgumentException("Resolved STUN endpoint required");
        validateTimeout(timeoutMillis);
        byte[] transaction = new byte[12];
        RANDOM.nextBytes(transaction);
        byte[] request = new byte[HEADER_LENGTH];
        request[0] = 0; request[1] = 1;
        putInt(request, 4, MAGIC_COOKIE);
        System.arraycopy(transaction, 0, request, 8, transaction.length);
        int previousTimeout = socket.getSoTimeout();
        try {
            socket.setSoTimeout(timeoutMillis);
            socket.send(new DatagramPacket(request, request.length, server));
            long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
            byte[] buffer = new byte[2048];
            while (System.nanoTime() < deadline) {
                DatagramPacket response = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(response);
                } catch (SocketTimeoutException timeout) {
                    throw timeout;
                }
                if (!response.getAddress().equals(server.getAddress()) || response.getPort() != server.getPort())
                    continue;
                return parseResponse(Arrays.copyOf(response.getData(), response.getLength()), transaction);
            }
            throw new SocketTimeoutException("STUN response timed out");
        } finally {
            if (!socket.isClosed()) socket.setSoTimeout(previousTimeout);
        }
    }

    /** Tries independent STUN servers on one bound socket, returning the first valid mapping. */
    public static Endpoint discoverAny(DatagramSocket socket, java.util.List<InetSocketAddress> servers,
                                       int timeoutPerServerMillis) throws IOException {
        if (servers == null || servers.isEmpty() || servers.size() > 8)
            throw new IllegalArgumentException("Provide 1..8 STUN servers");
        IOException last = null;
        for (InetSocketAddress server : servers) {
            try { return discover(socket, server, timeoutPerServerMillis); }
            catch (IOException failure) { last = failure; }
        }
        throw new IOException("All configured STUN servers failed", last);
    }

    private static void validateTimeout(int timeoutMillis) {
        if (timeoutMillis < 100 || timeoutMillis > 30_000)
            throw new IllegalArgumentException("STUN timeout must be 100..30000 ms");
    }

    static Endpoint parseResponse(byte[] packet, byte[] expectedTransaction) throws IOException {
        if (packet.length < HEADER_LENGTH) throw new IOException("Truncated STUN response");
        if (expectedTransaction == null || expectedTransaction.length != 12)
            throw new IOException("Invalid expected STUN transaction ID");
        int type = u16(packet, 0);
        int messageLength = u16(packet, 2);
        if (type != BINDING_SUCCESS) throw new IOException("STUN server did not return a Binding Success response");
        if ((messageLength & 3) != 0 || messageLength != packet.length - HEADER_LENGTH)
            throw new IOException("Invalid STUN message length");
        if (readInt(packet, 4) != MAGIC_COOKIE) throw new IOException("Invalid STUN magic cookie");
        if (!constantTimeEquals(packet, 8, expectedTransaction))
            throw new IOException("STUN transaction ID mismatch");

        int offset = HEADER_LENGTH;
        while (offset < packet.length) {
            if (offset + 4 > packet.length) throw new IOException("Truncated STUN attribute");
            int attribute = u16(packet, offset);
            int length = u16(packet, offset + 2);
            int value = offset + 4;
            int padded = (length + 3) & ~3;
            if (value + padded > packet.length) throw new IOException("STUN attribute exceeds message");
            if (attribute == XOR_MAPPED_ADDRESS) return parseXorMapped(packet, value, length, expectedTransaction);
            offset = value + padded;
        }
        throw new IOException("STUN response did not contain XOR-MAPPED-ADDRESS");
    }

    private static Endpoint parseXorMapped(byte[] packet, int offset, int length, byte[] transaction) throws IOException {
        if (length < 8) throw new IOException("Invalid XOR-MAPPED-ADDRESS");
        int family = packet[offset + 1] & 0xff;
        int port = u16(packet, offset + 2) ^ (MAGIC_COOKIE >>> 16);
        byte[] address;
        if (family == 1 && length == 8) {
            address = Arrays.copyOfRange(packet, offset + 4, offset + 8);
            for (int i = 0; i < 4; i++) address[i] ^= (byte) (MAGIC_COOKIE >>> (24 - 8 * i));
        } else if (family == 2 && length == 20) {
            address = Arrays.copyOfRange(packet, offset + 4, offset + 20);
            byte[] mask = new byte[16];
            putInt(mask, 0, MAGIC_COOKIE);
            System.arraycopy(transaction, 0, mask, 4, 12);
            for (int i = 0; i < 16; i++) address[i] ^= mask[i];
        } else {
            throw new IOException("Unsupported XOR-MAPPED-ADDRESS family or length");
        }
        if (port < 1 || port > 65535) throw new IOException("Invalid mapped port");
        return new Endpoint(InetAddress.getByAddress(address), port);
    }

    private static int u16(byte[] b, int o) { return ((b[o] & 255) << 8) | (b[o + 1] & 255); }
    private static int readInt(byte[] b, int o) { return (b[o] & 255) << 24 | (b[o + 1] & 255) << 16 | (b[o + 2] & 255) << 8 | (b[o + 3] & 255); }
    private static void putInt(byte[] b, int o, int v) { b[o]=(byte)(v>>>24); b[o+1]=(byte)(v>>>16); b[o+2]=(byte)(v>>>8); b[o+3]=(byte)v; }
    private static boolean constantTimeEquals(byte[] packet, int offset, byte[] expected) {
        int diff = 0;
        for (int i=0;i<expected.length;i++) diff |= packet[offset+i] ^ expected[i];
        return diff == 0;
    }
}

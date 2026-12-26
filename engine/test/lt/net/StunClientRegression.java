package lt.net;

import java.net.InetAddress;
import java.util.Arrays;

/** Deterministic RFC 5389 XOR-MAPPED-ADDRESS parsing tests; no external STUN service required. */
public final class StunClientRegression {
    public static void main(String[] args) throws Exception {
        byte[] tx = new byte[12];
        for (int i = 0; i < tx.length; i++) tx[i] = (byte) (i + 1);

        StunClient.Endpoint v4 = StunClient.parseResponse(response(tx, 1,
                new byte[]{(byte)203, 0, 113, 7}), tx);
        if (!v4.address().getHostAddress().equals("203.0.113.7") || v4.port() != 54321)
            throw new AssertionError("IPv4 mapped endpoint decoded incorrectly: " + v4);

        byte[] v6Address = InetAddress.getByName("2001:db8::1234").getAddress();
        StunClient.Endpoint v6 = StunClient.parseResponse(response(tx, 2, v6Address), tx);
        if (!Arrays.equals(v6.address().getAddress(), v6Address) || v6.port() != 54321)
            throw new AssertionError("IPv6 mapped endpoint decoded incorrectly: " + v6);

        byte[] wrong = tx.clone();
        wrong[0] ^= 1;
        try {
            StunClient.parseResponse(response(tx, 1, new byte[]{1,2,3,4}), wrong);
            throw new AssertionError("transaction mismatch was accepted");
        } catch (java.io.IOException expected) { }

        try (java.net.DatagramSocket stun = new java.net.DatagramSocket(0, InetAddress.getLoopbackAddress());
             java.net.DatagramSocket bound = new java.net.DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            int originalPort = bound.getLocalPort();
            Thread responder = new Thread(() -> {
                try {
                    byte[] request = new byte[64];
                    java.net.DatagramPacket incoming = new java.net.DatagramPacket(request, request.length);
                    stun.receive(incoming);
                    byte[] txId = Arrays.copyOfRange(incoming.getData(), 8, 20);
                    byte[] reply = response(txId, 1, new byte[]{(byte)198, 51, 100, 7});
                    stun.send(new java.net.DatagramPacket(reply, reply.length,
                            incoming.getAddress(), incoming.getPort()));
                } catch (Exception failure) { throw new RuntimeException(failure); }
            }, "stun-regression-responder");
            responder.start();
            StunClient.Endpoint mapped = StunClient.discoverAny(bound, java.util.List.of(
                    new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 1),
                    new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), stun.getLocalPort())), 300);
            responder.join(1000);
            if (!mapped.address().getHostAddress().equals("198.51.100.7") || mapped.port() != 54321)
                throw new AssertionError("bound-socket STUN discovery failed: " + mapped);
            if (bound.getLocalPort() != originalPort)
                throw new AssertionError("STUN discovery changed the bound UDP port");
        }

        System.out.println("StunClientRegression: PASS");
    }

    private static byte[] response(byte[] tx, int family, byte[] address) {
        int addressLength = family == 1 ? 4 : 16;
        if (address.length != addressLength) throw new IllegalArgumentException();
        byte[] packet = new byte[20 + 4 + 4 + addressLength];
        put16(packet, 0, 0x0101);
        put16(packet, 2, 4 + 4 + addressLength);
        put32(packet, 4, 0x2112A442);
        System.arraycopy(tx, 0, packet, 8, 12);
        put16(packet, 20, 0x0020);
        put16(packet, 22, 4 + addressLength);
        packet[24] = 0;
        packet[25] = (byte) family;
        put16(packet, 26, 54321 ^ 0x2112);
        byte[] mask = new byte[16];
        put32(mask, 0, 0x2112A442);
        System.arraycopy(tx, 0, mask, 4, 12);
        for (int i = 0; i < addressLength; i++) packet[28 + i] = (byte) (address[i] ^ mask[i]);
        return packet;
    }
    private static void put16(byte[] b, int o, int v) { b[o]=(byte)(v>>>8); b[o+1]=(byte)v; }
    private static void put32(byte[] b, int o, int v) { b[o]=(byte)(v>>>24); b[o+1]=(byte)(v>>>16); b[o+2]=(byte)(v>>>8); b[o+3]=(byte)v; }
}
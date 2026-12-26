package lt.net;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;

/** Exercises the actual STUN-to-signed-candidate gatherer without external services. */
public final class StunCandidateGathererRegression {
    public static void main(String[] args) throws Exception {
        String previous = System.getProperty("kitsunelink.stun.servers");
        try (DatagramSocket stun = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("kitsunelink.stun.servers", "127.0.0.1:" + stun.getLocalPort());
            Thread responder = new Thread(() -> {
                try {
                    byte[] request = new byte[64];
                    DatagramPacket incoming = new DatagramPacket(request, request.length);
                    stun.receive(incoming);
                    byte[] tx = Arrays.copyOfRange(incoming.getData(), 8, 20);
                    byte[] reply = response(tx, new byte[]{8, 8, 8, 8});
                    stun.send(new DatagramPacket(reply, reply.length, incoming.getAddress(), incoming.getPort()));
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            }, "stun-candidate-regression-responder");
            responder.start();
            try (StunCandidateGatherer.Result result =
                         StunCandidateGatherer.discover("desktop-test", System.currentTimeMillis() + 60_000, 1000)) {
                PeerCandidate candidate = result.candidate();
                if (candidate.kind() != PeerCandidate.Kind.SERVER_REFLEXIVE ||
                        !candidate.address().equals("8.8.8.8") || candidate.port() != 54321) {
                    throw new AssertionError("STUN result was not converted into a UDP candidate: " + candidate);
                }
                if (result.socket().isClosed() || !result.socket().isBound()) {
                    throw new AssertionError("Gatherer did not retain the mapped UDP socket");
                }
                if (result.socket().getLocalPort() == 0) {
                    throw new AssertionError("Gatherer lost its bound UDP port");
                }
            }
            responder.join(1000);
            if (responder.isAlive()) throw new AssertionError("STUN responder did not finish");
        } finally {
            if (previous == null) System.clearProperty("kitsunelink.stun.servers");
            else System.setProperty("kitsunelink.stun.servers", previous);
        }
        System.out.println("StunCandidateGathererRegression: PASS");
    }

    private static byte[] response(byte[] tx, byte[] address) {
        byte[] packet = new byte[32];
        put16(packet, 0, 0x0101);
        put16(packet, 2, 12);
        put32(packet, 4, 0x2112A442);
        System.arraycopy(tx, 0, packet, 8, 12);
        put16(packet, 20, 0x0020);
        put16(packet, 22, 8);
        packet[24] = 0;
        packet[25] = 1;
        put16(packet, 26, 54321 ^ 0x2112);
        for (int i = 0; i < 4; i++) packet[28 + i] = (byte) (address[i] ^ (0x2112A442 >>> (24 - 8 * i)));
        return packet;
    }
    private static void put16(byte[] b, int o, int v) { b[o]=(byte)(v>>>8); b[o+1]=(byte)v; }
    private static void put32(byte[] b, int o, int v) { b[o]=(byte)(v>>>24); b[o+1]=(byte)(v>>>16); b[o+2]=(byte)(v>>>8); b[o+3]=(byte)v; }
}

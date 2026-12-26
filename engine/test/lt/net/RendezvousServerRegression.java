package lt.net;

import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.util.List;

public final class RendezvousServerRegression {
    public static void main(String[] args) throws Exception {
        try (ServerSocket listener = new ServerSocket(0);
             RendezvousServer rendezvous = new RendezvousServer(listener)) {
            rendezvous.start();
            byte[] token = new byte[32];
            new SecureRandom().nextBytes(token);
            long now = System.currentTimeMillis();
            var generator = KeyPairGenerator.getInstance("Ed25519");
            SecureChannel.Identity a = new SecureChannel.Identity("peer-a", "Peer A", generator.generateKeyPair());
            SecureChannel.Identity b = new SecureChannel.Identity("peer-b", "Peer B", generator.generateKeyPair());
            SecureChannel.Identity c = new SecureChannel.Identity("peer-c", "Peer C", generator.generateKeyPair());
            byte[] announcementA = SignedPeerAnnouncement.create(a, List.of(new PeerCandidate(
                    a.id(), PeerCandidate.Kind.HOST, "192.0.2.10", 45455, now + 60_000)), now).encode();
            byte[] announcementB = SignedPeerAnnouncement.create(b, List.of(new PeerCandidate(
                    b.id(), PeerCandidate.Kind.SERVER_REFLEXIVE, "198.51.100.20", 45000, now + 60_000)), now).encode();
            byte[] announcementC = SignedPeerAnnouncement.create(c, List.of(new PeerCandidate(
                    c.id(), PeerCandidate.Kind.HOST, "203.0.113.30", 45455, now + 60_000)), now).encode();

            try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort())) {
                RendezvousClient.publish(socket, token, announcementA);
            }
            try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort())) {
                RendezvousClient.publish(socket, token, announcementB);
            }
            List<byte[]> received;
            try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort())) {
                received = RendezvousClient.fetch(socket, token);
            }
            if (received.size() != 2) throw new AssertionError("expected two rendezvous announcements");
            SignedPeerAnnouncement.decodeAndVerify(received.get(0), a.id(),
                    a.signingKey().getPublic().getEncoded(), now + 1);
            SignedPeerAnnouncement.decodeAndVerify(received.get(1), b.id(),
                    b.signingKey().getPublic().getEncoded(), now + 1);

            try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort())) {
                try {
                    RendezvousClient.publish(socket, token, announcementC);
                    throw new AssertionError("third rendezvous announcement was accepted");
                } catch (java.io.IOException expected) { }
            }

            byte[] otherToken = new byte[32];
            new SecureRandom().nextBytes(otherToken);
            try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort())) {
                if (!RendezvousClient.fetch(socket, otherToken).isEmpty())
                    throw new AssertionError("invitation token isolation failed");
            }
            if (rendezvous.activeRoomCount() != 1) throw new AssertionError("unexpected rendezvous room count");
        }
        System.out.println("RendezvousServerRegression: PASS");
    }
}

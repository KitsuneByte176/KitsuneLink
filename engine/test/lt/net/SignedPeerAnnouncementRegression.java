package lt.net;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;

public final class SignedPeerAnnouncementRegression {
    public static void main(String[] args) throws Exception {
        long now = 1_800_000_000_000L;
        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        SecureChannel.Identity identity = new SecureChannel.Identity("peer-device-1", "Test peer", generator.generateKeyPair());
        PeerCandidate candidate = new PeerCandidate(identity.id(), PeerCandidate.Kind.SERVER_REFLEXIVE,
                "203.0.113.10", 43000, now + 120_000);
        SignedPeerAnnouncement created = SignedPeerAnnouncement.create(identity, List.of(candidate), now);
        byte[] encoded = created.encode();
        SignedPeerAnnouncement verified = SignedPeerAnnouncement.decodeAndVerify(
                encoded, identity.id(), identity.signingKey().getPublic().getEncoded(), now + 1);
        if (!verified.candidates().equals(List.of(candidate))) throw new AssertionError("candidate round-trip mismatch");
        SignedPeerAnnouncement selfSigned = SignedPeerAnnouncement.decodeAndVerifySelfSigned(encoded, now + 1);
        if (!selfSigned.deviceId().equals(identity.id()))
            throw new AssertionError("self-signed candidate envelope did not verify its own signature");
        reject(() -> SignedPeerAnnouncement.decodeAndVerifySelfSigned(tamper(encoded), now + 1),
                "tampered self-signed announcement accepted");

        AnnouncementReplayGuard replay = new AnnouncementReplayGuard();
        if (!replay.accept(verified, now + 1)) throw new AssertionError("first announcement rejected");
        if (replay.accept(verified, now + 2)) throw new AssertionError("replayed announcement accepted");

        byte[] tampered = encoded.clone();
        tampered[tampered.length - 1] ^= 1;
        reject(() -> SignedPeerAnnouncement.decodeAndVerify(tampered, identity.id(),
                identity.signingKey().getPublic().getEncoded(), now + 1), "tampered signature accepted");
        reject(() -> SignedPeerAnnouncement.decodeAndVerify(encoded, "other-device",
                identity.signingKey().getPublic().getEncoded(), now + 1), "wrong device ID accepted");
        reject(() -> SignedPeerAnnouncement.decodeAndVerify(encoded, identity.id(),
                generator.generateKeyPair().getPublic().getEncoded(), now + 1), "wrong pinned key accepted");
        reject(() -> SignedPeerAnnouncement.decodeAndVerify(encoded, identity.id(),
                identity.signingKey().getPublic().getEncoded(), now + 6 * 60_000L), "expired announcement accepted");

        // Fixed cross-language vector shared with mobile/test/signed_peer_announcement_test.dart.
        byte[] vector = java.util.Base64.getDecoder().decode(
                "AAAAmktMQTEBABVraXRzdW5lLXZlY3Rvci1kZXZpY2UAAAGjGFxQAAAAAaMYYOPgAAECAwQFBgcICQoLDA0ODwEAFWtpdHN1bmUtdmVjdG9yLWRldmljZQAACzIwMy4wLjExMy43sY8AAAGjGF06YAAsMCowBQYDK2VwAyEAebVWLo/mVPlAeLES6KmLp5AfhTrmlb7X4OORC60ElmQAQNyq7fwXjSyPplelzQzuc1kM3myjO1dtj0nOjTwJVaazCYP7xplrQboGLT6PTEOQPDsW+6kVKgdscwc/7zjA1gw=");
        byte[] vectorKey = java.util.Base64.getDecoder().decode(
                "MCowBQYDK2VwAyEAebVWLo/mVPlAeLES6KmLp5AfhTrmlb7X4OORC60ElmQ=");
        SignedPeerAnnouncement crossLanguage = SignedPeerAnnouncement.decodeAndVerify(
                vector, "kitsune-vector-device", vectorKey, 1_800_000_000_001L);
        if (!crossLanguage.candidates().get(0).address().equals("203.0.113.7")
                || crossLanguage.candidates().get(0).port() != 45455)
            throw new AssertionError("shared Java/Dart protocol vector decoded incorrectly");

        System.out.println("SignedPeerAnnouncementRegression: PASS");
    }

    private static byte[] tamper(byte[] encoded) {
        byte[] changed = encoded.clone();
        changed[changed.length - 1] ^= 1;
        return changed;
    }

    private static void reject(Throwing action, String message) throws Exception {
        try { action.run(); throw new AssertionError(message); }
        catch (java.io.IOException expected) { }
    }
    @FunctionalInterface private interface Throwing { void run() throws Exception; }
}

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

        System.out.println("SignedPeerAnnouncementRegression: PASS");
    }

    private static void reject(Throwing action, String message) throws Exception {
        try { action.run(); throw new AssertionError(message); }
        catch (java.io.IOException expected) { }
    }
    @FunctionalInterface private interface Throwing { void run() throws Exception; }
}

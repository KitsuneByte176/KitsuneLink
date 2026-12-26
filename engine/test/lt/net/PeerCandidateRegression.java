package lt.net;

import java.util.Map;

public final class PeerCandidateRegression {
    public static void main(String[] args) {
        long now = 1_800_000_000_000L;
        PeerCandidate candidate = new PeerCandidate("device-123", PeerCandidate.Kind.SERVER_REFLEXIVE,
                "203.0.113.9", 45678, now + 60_000);
        PeerCandidate decoded = PeerCandidate.fromMap(candidate.toMap(), now);
        if (!decoded.equals(candidate)) throw new AssertionError("candidate round-trip failed");
        reject(() -> PeerCandidate.fromMap(candidate.toMap(), now + 60_000), "expired candidate accepted");
        reject(() -> PeerCandidate.fromMap(Map.of("deviceId","x","kind","host","address","example.com",
                "port",1234,"expiresAt",now+60_000), now), "hostname candidate accepted");
        reject(() -> PeerCandidate.fromMap(Map.of("deviceId","x","kind","host","address","192.0.2.1",
                "port",1234,"expiresAt",now+11*60_000L), now), "long-lived candidate accepted");
        reject(() -> new PeerCandidate("x", PeerCandidate.Kind.HOST, "fe80::1%eth0", 1234, now + 60_000),
                "interface-scoped IPv6 candidate accepted");
        System.out.println("PeerCandidateRegression: PASS");
    }
    private static void reject(Runnable action, String message) {
        try { action.run(); throw new AssertionError(message); }
        catch (IllegalArgumentException expected) { }
    }
}
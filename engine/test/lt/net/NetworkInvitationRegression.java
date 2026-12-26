package lt.net;

import java.util.Base64;

public final class NetworkInvitationRegression {
    public static void main(String[] args) {
        byte[] key = Base64.getDecoder().decode("MCowBQYDK2VwAyEAebVWLo/mVPlAeLES6KmLp5AfhTrmlb7X4OORC60ElmQ=");
        byte[] token = new byte[32];
        long expiry = System.currentTimeMillis() + 60_000;
        String invite = NetworkInvitation.encode("kitsune-vector-device", key,
                "rendezvous.example", 45458, "relay.example", 45457, token, expiry);
        if (!invite.startsWith("KLI1.") || invite.length() > 4096)
            throw new AssertionError("invalid KLI1 invitation encoding");
        String json = new String(Base64.getUrlDecoder().decode(invite.substring(5)),
                java.nio.charset.StandardCharsets.UTF_8);
        if (!json.contains("\\"peerId\\":\\"kitsune-vector-device\\"") ||
                !json.contains("\\"rendezvousPort\\":45458") ||
                !json.contains("\\"relayPort\\":45457"))
            throw new AssertionError("invitation fields were not encoded");
        System.out.println("NetworkInvitationRegression: PASS");
    }
}

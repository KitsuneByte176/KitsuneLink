package lt.net;

import lt.Json;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Short-lived, shareable invitation metadata. It deliberately excludes pairing credentials. */
public final class NetworkInvitation {
    private NetworkInvitation() {}

    public static String encode(String peerId, byte[] signingPublicKey,
                                String rendezvousHost, int rendezvousPort,
                                String relayHost, int relayPort,
                                byte[] token, long expiresAtEpochMillis) {
        if (peerId == null || peerId.isBlank() || peerId.length() > 100 ||
                signingPublicKey == null || signingPublicKey.length < 32 || signingPublicKey.length > 256 ||
                token == null || token.length != 32 ||
                !validHost(rendezvousHost) || !validHost(relayHost) ||
                rendezvousPort < 1 || rendezvousPort > 65535 ||
                relayPort < 1 || relayPort > 65535 ||
                expiresAtEpochMillis <= System.currentTimeMillis() ||
                expiresAtEpochMillis - System.currentTimeMillis() > 5 * 60 * 1000L) {
            throw new IllegalArgumentException("Invalid network invitation fields");
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("version", 1);
        value.put("peerId", peerId);
        value.put("signingPublicKey", Base64.getEncoder().encodeToString(signingPublicKey));
        value.put("rendezvousHost", rendezvousHost);
        value.put("rendezvousPort", rendezvousPort);
        value.put("relayHost", relayHost);
        value.put("relayPort", relayPort);
        value.put("token", Base64.getUrlEncoder().withoutPadding().encodeToString(token));
        value.put("expiresAt", expiresAtEpochMillis);
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Json.write(value).getBytes(StandardCharsets.UTF_8));
        return "KLI1." + encoded;
    }

    private static boolean validHost(String value) {
        return value != null && !value.isBlank() && value.length() <= 253 &&
                value.matches("[A-Za-z0-9.:-]+");
    }
}

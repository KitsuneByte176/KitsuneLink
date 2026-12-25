package lt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

/** Verifies safe fallback for a new install and fail-closed behavior for a lost established key. */
public final class NativeCredentialFallbackRegression {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsunelink-credential-fallback-");
        Config first = new Config(home);
        String publicKey = Base64.getEncoder().encodeToString(first.deviceKeyPair().getPublic().getEncoded());
        Map<String, Object> saved = Json.parseObject(Files.readString(home.resolve("config.json"), StandardCharsets.UTF_8));
        if (!saved.containsKey("identityPrivateKey")) throw new AssertionError("new install did not retain fallback private key");

        Config restarted = new Config(home);
        String restartedPublic = Base64.getEncoder().encodeToString(restarted.deviceKeyPair().getPublic().getEncoded());
        if (!publicKey.equals(restartedPublic)) throw new AssertionError("fallback restart rotated device identity");

        saved.remove("identityPrivateKey");
        Files.writeString(home.resolve("config.json"), Json.write(saved), StandardCharsets.UTF_8);
        try {
            new Config(home);
            throw new AssertionError("missing established private key should fail closed");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("refusing to rotate identity")) throw expected;
        }
        System.out.println("Native credential fallback and established-identity fail-closed regression passed");
    }
}

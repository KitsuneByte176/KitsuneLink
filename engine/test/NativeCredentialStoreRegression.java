package lt;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Exercises the helper process boundary without requiring a desktop secret-service daemon. */
public final class NativeCredentialStoreRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsunelink-native-credential-");
        NativeCredentialStore store = new NativeCredentialStore(home, "regression-device");
        if (!store.supported()) throw new AssertionError("fake secret-tool was not found on PATH");
        if (store.read() != null) throw new AssertionError("empty credential store should report not found");
        byte[] secret = "Ed25519-PKCS8-regression-secret".getBytes(StandardCharsets.UTF_8);
        store.write(secret);
        byte[] loaded = store.read();
        if (!Arrays.equals(secret, loaded)) throw new AssertionError("native credential round-trip changed bytes");
        System.out.println("Native credential helper round-trip and noisy-stderr regression passed");
    }
}

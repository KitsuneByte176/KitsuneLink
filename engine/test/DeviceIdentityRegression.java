import lt.Config;
import lt.Json;
import java.nio.file.*;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

public final class DeviceIdentityRegression {

    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsune-identity-");
        try {
            Config first = new Config(home);
            // Helper presence alone does not prove that the desktop keyring service is running.
            // The config file tells this test whether this install used native storage or fallback.
            boolean fallbackIdentity = Files.readString(home.resolve("config.json")).contains("identityPrivateKey");
            byte[] originalPublic = first.deviceKeyPair().getPublic().getEncoded();
            byte[] originalPrivate = first.deviceKeyPair().getPrivate().getEncoded();
            Config restarted = new Config(home);
            if (!Arrays.equals(originalPublic, restarted.deviceKeyPair().getPublic().getEncoded())
                    || !Arrays.equals(originalPrivate, restarted.deviceKeyPair().getPrivate().getEncoded()))
                throw new AssertionError("Device identity changed after restart");

            byte[] peerKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded();
            if (!restarted.pinPeerKey("peer-1", peerKey)) throw new AssertionError("First authenticated pin failed");
            if (!restarted.pinPeerKey("peer-1", peerKey)) throw new AssertionError("Matching key was rejected");
            byte[] changedKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded();
            if (restarted.pinPeerKey("peer-1", changedKey)) throw new AssertionError("Changed key was accepted");
            if (restarted.peerFingerprint("peer-1").isBlank()) throw new AssertionError("Fingerprint missing");
            String fingerprint = restarted.peerFingerprint("peer-1");
            if (restarted.verifyPeerFingerprint("peer-1", "00")) throw new AssertionError("Incorrect fingerprint was verified");
            if (restarted.peerFingerprintVerified("peer-1")) throw new AssertionError("Failed fingerprint comparison marked verified");
            if (!restarted.verifyPeerFingerprint("peer-1", fingerprint.replace(":", " ").toUpperCase(java.util.Locale.ROOT)))
                throw new AssertionError("Correct independently compared fingerprint was rejected");
            if (!restarted.peerFingerprintVerified("peer-1")) throw new AssertionError("Verified fingerprint state was not saved");
            Config afterVerificationRestart = new Config(home);
            if (!afterVerificationRestart.peerFingerprintVerified("peer-1")) throw new AssertionError("Fingerprint verification did not persist");
            if (!Files.exists(home.resolve("security.log"))) throw new AssertionError("Security audit log missing");
            restarted.regenerateCode();
            restarted.setPeerCode("peer-2", "ABCDEFGHJK");
            String audit = Files.readString(home.resolve("security.log"));
            if (!audit.contains("pairing_code_regenerated") || !audit.contains("peer_pairing_credential_updated"))
                throw new AssertionError("Pairing credential changes were not audited");

            // Security audit writes must not follow a pre-existing symlink.
            Path symlinkTarget = home.resolve("outside-audit-target.txt");
            Files.writeString(symlinkTarget, "sentinel");
            try {
                Config symlinkAuditConfig = new Config(home.resolve("audit-symlink-test"));
                Path testLog = symlinkAuditConfig.home.resolve("security.log");
                Files.deleteIfExists(testLog);
                Files.createSymbolicLink(testLog, symlinkTarget);
                symlinkAuditConfig.securityEvent("test", "", "must not follow link");
                if (!"sentinel".equals(Files.readString(symlinkTarget))) throw new AssertionError("Audit logger followed a symlink");
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException ignored) { /* Symlinks unavailable. */ }

            // A config path that is itself a symlink must be rejected instead of read.
            Path symlinkConfigHome = Files.createTempDirectory(home, "config-symlink-");
            Path externalConfig = home.resolve("external-config.json");
            Files.writeString(externalConfig, "{}");
            try {
                Files.createSymbolicLink(symlinkConfigHome.resolve("config.json"), externalConfig);
                boolean symlinkRejected = false;
                try { new Config(symlinkConfigHome); } catch (java.io.IOException expected) { symlinkRejected = true; }
                if (!symlinkRejected) throw new AssertionError("Symbolic-link config.json was accepted");
                if (!"{}".equals(Files.readString(externalConfig))) throw new AssertionError("Config load modified symlink target");
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException ignored) { /* Symlinks unavailable. */ }
            try {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(home.resolve("config.json"));
                if (!perms.equals(java.util.EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)))
                    throw new AssertionError("Config permissions are not owner-only: " + perms);
            } catch (UnsupportedOperationException ignored) { /* Non-POSIX platform. */ }

            // A syntactically valid but mismatched public/private identity pair must fail closed.
            Path mismatchHome = Files.createTempDirectory(home, "mismatch-");
            Config mismatchSeed = new Config(mismatchHome);
            String config = Files.readString(mismatchHome.resolve("config.json"));
            String oldPub = Base64.getEncoder().encodeToString(mismatchSeed.deviceKeyPair().getPublic().getEncoded());
            String newPub = Base64.getEncoder().encodeToString(KeyPairGenerator.getInstance("Ed25519")
                    .generateKeyPair().getPublic().getEncoded());
            Files.writeString(mismatchHome.resolve("config.json"), config.replace(oldPub, newPub));
            boolean rejected = false;
            try { new Config(mismatchHome); } catch (java.io.IOException expected) { rejected = true; }
            if (!rejected) throw new AssertionError("Mismatched device identity keypair was accepted");

            if (fallbackIdentity) {
                Path missingHome = Files.createTempDirectory(home, "missing-key-");
                new Config(missingHome);
                String missingConfig = Files.readString(missingHome.resolve("config.json"));
                java.util.Map<String, Object> missingMap = Json.parseObject(missingConfig);
                missingMap.remove("identityPrivateKey");
                missingConfig = Json.write(missingMap);
                Files.writeString(missingHome.resolve("config.json"), missingConfig);
                boolean missingRejected = false;
                try { new Config(missingHome); } catch (java.io.IOException expected) { missingRejected = true; }
                if (!missingRejected) throw new AssertionError("Missing private key silently rotated the device identity");
            }
            System.out.println("Persistent Ed25519 identity, key pinning, changed-key rejection, fingerprint verification, audit logging and fail-closed recovery passed");
        } finally {
            try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }
}

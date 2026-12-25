package lt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** Verifies durable settings recovery and fail-closed handling of config symlinks. */
public final class ConfigRecoveryRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitsunelink-config-recovery-");
        try {
            Path healthy = root.resolve("healthy");
            Config first = new Config(healthy);
            String originalId = first.deviceId();
            first.setDeviceName("Recovery Test Device");
            Config reloaded = new Config(healthy);
            if (!originalId.equals(reloaded.deviceId())) throw new AssertionError("device identity changed after settings reload");
            if (!"Recovery Test Device".equals(reloaded.deviceName())) throw new AssertionError("settings did not survive reload");
            try (var files = Files.list(healthy)) {
                if (files.anyMatch(p -> p.getFileName().toString().startsWith(".config-") && p.toString().endsWith(".tmp")))
                    throw new AssertionError("temporary config file was left behind");
            }
            byte[] beforeFailedWrite = Files.readAllBytes(healthy.resolve("config.json"));
            java.util.concurrent.atomic.AtomicBoolean injectFailure = new java.util.concurrent.atomic.AtomicBoolean();
            Config faulted = new Config(healthy, (temporary, targetFile, json) -> {
                if (injectFailure.get()) throw new IOException("deterministic injected write failure");
                Files.writeString(temporary, json);
                Files.move(temporary, targetFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            });
            String priorName = faulted.deviceName();
            injectFailure.set(true);
            try {
                faulted.setDeviceName("Must Not Persist");
                throw new AssertionError("settings write failure was swallowed");
            } catch (IllegalStateException expected) {
                if (!expected.getMessage().contains("persist")) throw expected;
            }
            if (!priorName.equals(faulted.deviceName())) throw new AssertionError("in-memory settings were not rolled back");
            if (!java.util.Arrays.equals(beforeFailedWrite, Files.readAllBytes(healthy.resolve("config.json"))))
                throw new AssertionError("failed settings write modified the previous config");
            try (var files = Files.list(healthy)) {
                if (files.anyMatch(p -> p.getFileName().toString().startsWith(".config-") && p.toString().endsWith(".tmp")))
                    throw new AssertionError("failed write left a temporary config file behind");
            }

            Path corrupt = root.resolve("corrupt");
            Files.createDirectories(corrupt);
            Path config = corrupt.resolve("config.json");
            byte[] damaged = "{ this is not valid json".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(config, damaged);
            Config recovered = new Config(corrupt);
            if (recovered.deviceId() == null || recovered.deviceId().isBlank()) throw new AssertionError("defaults were not recovered");
            try (var files = Files.list(corrupt)) {
                Path backup = files.filter(p -> p.getFileName().toString().startsWith("config.json.corrupt-")
                        && p.getFileName().toString().endsWith(".bak")).findFirst()
                        .orElseThrow(() -> new AssertionError("corrupt config backup was not preserved"));
                if (!java.util.Arrays.equals(damaged, Files.readAllBytes(backup)))
                    throw new AssertionError("corrupt config backup contents changed");
            }
            new Config(corrupt); // recovered config must be valid on the next start

            Path linked = root.resolve("linked");
            Files.createDirectories(linked);
            Path target = root.resolve("external-config.json");
            Files.writeString(target, "{}");
            try {
                Files.createSymbolicLink(linked.resolve("config.json"), target);
                try {
                    new Config(linked);
                    throw new AssertionError("symbolic-link config was accepted");
                } catch (IOException expected) {
                    if (!expected.getMessage().toLowerCase(java.util.Locale.ROOT).contains("symbolic link")) throw expected;
                }
            } catch (UnsupportedOperationException | SecurityException | IOException linkUnavailable) {
                if (Files.isSymbolicLink(linked.resolve("config.json"))) throw linkUnavailable;
                System.out.println("Symlink test skipped: platform does not permit creating test symlinks");
            }
            System.out.println("Config recovery, persistence, failed-write rollback, backup preservation, and symlink safety passed");
        } finally {
            try (var paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
            }
        }
    }
}

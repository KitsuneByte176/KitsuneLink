package lt.features;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

/** Ensures incoming paths cannot follow symlinks outside the download root. */
public final class PathSafeSymlinkRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("lt-path-root");
        Path outside = Files.createTempDirectory("lt-path-outside");
        try {
            Path link = root.resolve("redirect");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | java.io.IOException | SecurityException ex) {
                System.out.println("PathSafe symlink regression skipped: symlink creation unavailable");
                return;
            }
            boolean rejected = false;
            HashMap<String, String> priorMapping = new HashMap<>();
            priorMapping.put("redirect", "redirect"); // simulates a saved mapping before the symlink appeared
            try { PathSafe.target(root, priorMapping, "redirect/payload.bin"); }
            catch (java.io.IOException expected) { rejected = true; }
            if (!rejected) throw new AssertionError("symlink traversal was not rejected");
            if (Files.exists(outside.resolve("payload.bin"))) throw new AssertionError("outside file was created");
            System.out.println("PathSafe symlink regression checks passed");
        } finally {
            try (var walk = Files.walk(root)) { walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} }); }
            try (var walk = Files.walk(outside)) { walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} }); }
        }
    }
}

package lt.features;

import java.nio.file.Files;
import java.nio.file.Path;

/** A verified incoming file must never overwrite a destination created after path allocation. */
public final class IncomingConflictRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("lt-incoming-conflict");
        try {
            Path destination = root.resolve("report.txt");
            Path part = root.resolve("report.txt.part");
            Files.writeString(destination, "local user's file");
            Files.writeString(part, "incoming verified file");
            boolean rejected = false;
            try {
                TransferFeature.commitVerifiedPart(part, destination);
            } catch (java.nio.file.FileAlreadyExistsException expected) {
                rejected = true;
            }
            if (!rejected) throw new AssertionError("incoming transfer overwrote an existing destination");
            if (!"local user's file".equals(Files.readString(destination)))
                throw new AssertionError("existing destination content was modified");
            if (!Files.exists(part)) throw new AssertionError("conflicting .part file should remain available");
            System.out.println("Incoming conflict regression checks passed");
        } finally {
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { }
                });
            }
        }
    }
}

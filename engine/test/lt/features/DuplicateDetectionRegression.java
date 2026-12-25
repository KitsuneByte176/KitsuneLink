package lt.features;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/** SHA-256 duplicate detection must require both an exact size and content match. */
public final class DuplicateDetectionRegression {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("kitsunelink-duplicate-");
        try {
            Path same = dir.resolve("same.bin");
            Path different = dir.resolve("different.bin");
            Files.writeString(same, "kitsune-link");
            Files.writeString(different, "other-data");
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("kitsune-link".getBytes()));
            check(TransferFeature.isDuplicateFile(same, 12, hash), "same size and SHA-256 is duplicate");
            check(!TransferFeature.isDuplicateFile(same, 13, hash), "different size is not duplicate");
            check(!TransferFeature.isDuplicateFile(different, 10, hash), "different content is not duplicate");
            check(!TransferFeature.isDuplicateFile(dir.resolve("missing"), 12, hash), "missing file is not duplicate");
            check(!TransferFeature.isDuplicateFile(same, 12, "bad-hash"), "malformed hash is not duplicate");
            System.out.println("DuplicateDetectionRegression: PASS");
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
}

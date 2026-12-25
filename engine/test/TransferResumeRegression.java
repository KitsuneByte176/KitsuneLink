package lt.features;

import java.nio.file.Files;
import java.nio.file.Path;

/** Regression checks for content-identity-aware transfer resume. */
public final class TransferResumeRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("lt-resume-test");
        try {
            Path complete = root.resolve("complete.bin");
            byte[] original = "same-size original".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(complete, original);
            String originalHash = TransferFeature.sha256(complete);

            TransferFeature.Resume resume = new TransferFeature.Resume(root);
            resume.done.put("folder/file.bin", (long) original.length);
            resume.doneHashes.put("folder/file.bin", originalHash);
            check(resume.canReuseCompleted("folder/file.bin", original.length, originalHash, complete),
                    "matching completed file should be reusable");

            byte[] changed = "same-size modified".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            check(changed.length == original.length, "test data must have equal size");
            Files.write(complete, changed);
            check(!resume.canReuseCompleted("folder/file.bin", changed.length, originalHash, complete),
                    "same-size changed destination must not be skipped");
            check(!resume.canReuseCompleted("folder/file.bin", changed.length,
                    TransferFeature.sha256(complete), complete),
                    "different source identity must not be treated as prior completion");

            Path partial = root.resolve("partial.part");
            Files.write(partial, "prefix".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            resume.partialHashes.put("folder/file.bin", originalHash);
            check(resume.resumableOffset("folder/file.bin", 100, originalHash, partial) == 6,
                    "matching partial identity should resume at existing length");
            check(resume.resumableOffset("folder/file.bin", 100, TransferFeature.sha256(complete), partial) == 0,
                    "changed source identity must restart partial transfer");
            check(!Files.exists(partial), "stale partial data should be deleted");

            Path legacyPart = root.resolve("legacy.part");
            Files.writeString(legacyPart, "legacy partial");
            check(resume.resumableOffset("legacy.bin", 100, "", legacyPart) == 0,
                    "legacy peers without a content hash must restart safely");
            check(!Files.exists(legacyPart), "unverified legacy partial data should be deleted");
            System.out.println("Transfer resume regression checks passed");
        } finally {
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

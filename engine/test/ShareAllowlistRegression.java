import lt.Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Verifies per-share device allowlists and legacy-compatible defaults. */
public final class ShareAllowlistRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsunelink-share-acl-");
        try {
            Config cfg = new Config(home);
            String share = cfg.addShare("Documents", Files.createDirectory(home.resolve("docs")));
            check(cfg.shareAllowsPeer(share, "peer-a"), "legacy/default share remains accessible");
            check(cfg.updateShareAllowedPeers(share, List.of("peer-a", "peer-b")), "share ACL update succeeds");
            check(cfg.shareAllowsPeer(share, "peer-a"), "allowlisted peer accepted");
            check(!cfg.shareAllowsPeer(share, "peer-c"), "unlisted peer rejected");
            check(cfg.updateShareAllowedPeers(share, List.of()), "empty ACL update succeeds");
            check(cfg.shareAllowsPeer(share, "peer-c"), "empty ACL restores all-paired compatibility");
            Config restarted = new Config(home);
            restarted.updateShareAllowedPeers(share, List.of("peer-b"));
            Config again = new Config(home);
            check(again.shareAllowsPeer(share, "peer-b"), "ACL persists across restart");
            check(!again.shareAllowsPeer(share, "peer-a"), "restricted ACL persists across restart");
            System.out.println("ShareAllowlistRegression: PASS");
        } finally {
            try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
}

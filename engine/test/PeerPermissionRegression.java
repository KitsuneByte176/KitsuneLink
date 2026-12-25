import lt.Config;
import java.nio.file.*;
import java.util.Map;

/** Verifies migration and independent enforcement flags for paired devices. */
public final class PeerPermissionRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("lt-peer-permissions-");
        try {
            Config cfg = new Config(home);
            String id = "peer-regression";
            cfg.setPeerCode(id, "ABCDEFGHJK");
            // Legacy records inherit download from browse and upload from receive.
            cfg.updatePeerPermissions(id, true, false, true, false);
            check(!cfg.peerPermission(id, "allowBrowse"), "legacy browse disabled");
            check(!cfg.peerPermission(id, "allowDownload"), "legacy download follows browse");
            check(cfg.peerPermission(id, "allowUpload"), "legacy upload follows receive");

            // New permissions are independent and survive a restart.
            cfg.updatePeerPermissions(id, true, true, false, false, true, false);
            check(cfg.peerPermission(id, "allowBrowse"), "browse enabled");
            check(!cfg.peerPermission(id, "allowDownload"), "download independently disabled");
            check(!cfg.peerPermission(id, "allowUpload"), "upload independently disabled");
            check(cfg.peerPermission(id, "allowClipboard"), "clipboard enabled");
            check(!cfg.peerPermission(id, "allowSyncDelete"), "sync delete disabled by default");

            Config restarted = new Config(home);
            check(!restarted.peerPermission(id, "allowDownload"), "download persists");
            check(!restarted.peerPermission(id, "allowUpload"), "upload persists");
            Map<String,Object> profile = restarted.peerProfile(id);
            check(Boolean.FALSE.equals(profile.get("allowDownload")), "profile exposes download permission");
            check(Boolean.FALSE.equals(profile.get("allowUpload")), "profile exposes upload permission");
            System.out.println("PeerPermissionRegression: PASS");
        } finally {
            try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}

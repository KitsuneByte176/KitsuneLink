
package lt;

import java.nio.file.*;
import java.util.Comparator;

/** Ensures an older partial config upgrades in place without losing user data or identity. */
public final class ConfigUpgradeRegression {

    private static String jsonString(String value) {
        return "\"" + value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t") + "\"";
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitsunelink-config-upgrade-");
        try {
            Path home = root.resolve("legacy-home");
            Files.createDirectories(home);

            String legacy = """
                    {
                      "deviceId":"legacy-device-id",
                      "deviceName":"Legacy Laptop",
                      "code":"ABCDEFGHJK",
                      "encryption":false,
                      "downloadDir":%s,
                      "shares":[{"name":"Old Share","path":%s}],
                      "peers":{"peer-legacy":{"alias":"Old Friend","group":"Family"}},
                      "blockedPeers":["revoked-peer"],
                      "legacyExtension":{"keep":"untouched"}
                    }
                    """.formatted(
                    jsonString(root.resolve("downloads").toString()),
                    jsonString(root.resolve("shared").toString()));

            Files.writeString(home.resolve("config.json"), legacy);

            Config upgraded = new Config(home);

            if (!"legacy-device-id".equals(upgraded.deviceId()))
                throw new AssertionError("upgrade rotated device identity");

            if (!"Legacy Laptop".equals(upgraded.deviceName()))
                throw new AssertionError("upgrade changed device name");

            if (upgraded.encryption())
                throw new AssertionError("upgrade changed existing encryption preference");

            if (!upgraded.downloadDir().equals(Path.of(root.resolve("downloads").toString())))
                throw new AssertionError("upgrade changed download directory");

            if (upgraded.shares().size() != 1
                    || !"Old Share".equals(upgraded.shares().get(0).get("name")))
                throw new AssertionError("upgrade lost existing shares");

            if (!"Old Friend".equals(upgraded.peerProfile("peer-legacy").get("alias")))
                throw new AssertionError("upgrade lost known peer profile");

            if (!upgraded.peerBlocked("revoked-peer"))
                throw new AssertionError("upgrade lost revoked-peer block");

            if (upgraded.autoAccept())
                throw new AssertionError("new auto-accept default must remain safe");

            String persisted = Files.readString(home.resolve("config.json"));

            if (!persisted.contains("legacyExtension") || !persisted.contains("untouched"))
                throw new AssertionError("upgrade discarded unknown legacy extension data");

            Config secondStart = new Config(home);

            if (!"legacy-device-id".equals(secondStart.deviceId()))
                throw new AssertionError("second start changed identity");

            if (!"Old Friend".equals(secondStart.peerProfile("peer-legacy").get("alias")))
                throw new AssertionError("second start lost migrated peer profile");

            System.out.println(
                    "Legacy configuration upgrade, identity preservation, defaults, and unknown-field retention passed");

        } finally {
            try (var paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder())
                        .forEach(p -> {
                            try {
                                Files.deleteIfExists(p);
                            } catch (Exception ignored) {
                            }
                        });
            }
        }
    }
}

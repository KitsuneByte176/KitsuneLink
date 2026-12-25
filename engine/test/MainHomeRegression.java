package lt;

import java.nio.file.Path;
import java.util.Map;

/** Verifies CLI and desktop launchers resolve the same upgrade-safe profile location. */
public final class MainHomeRegression {
    public static void main(String[] args) {
        Path explicit = Main.resolveHome(Map.of("home", "./explicit-profile"),
                Map.of("KITSUNELINK_HOME", "/new", "LANTRANSFER_HOME", "/legacy"), "/user");
        if (!explicit.equals(Path.of("./explicit-profile").toAbsolutePath().normalize()))
            throw new AssertionError("--home must override environment settings");

        Path preferred = Main.resolveHome(Map.of(),
                Map.of("KITSUNELINK_HOME", "/preferred", "LANTRANSFER_HOME", "/legacy"), "/user");
        if (!preferred.equals(Path.of("/preferred").toAbsolutePath().normalize()))
            throw new AssertionError("KITSUNELINK_HOME must take precedence");

        Path legacy = Main.resolveHome(Map.of(), Map.of("LANTRANSFER_HOME", "/legacy"), "/user");
        if (!legacy.equals(Path.of("/legacy").toAbsolutePath().normalize()))
            throw new AssertionError("legacy LANTRANSFER_HOME override must remain supported");

        Path fallback = Main.resolveHome(Map.of(), Map.of(), "/user");
        if (!fallback.equals(Path.of("/user", ".lantransfer").toAbsolutePath().normalize()))
            throw new AssertionError("default profile path must preserve legacy data directory");

        System.out.println("CLI profile path precedence, legacy environment compatibility and default data preservation passed");
    }
}

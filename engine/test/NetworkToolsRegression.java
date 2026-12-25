import lt.Config;
import lt.Engine;
import lt.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Validates safe request bounds and registration for encrypted peer ping, speed test and poke tools. */
public final class NetworkToolsRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsunelink-network-tools-");
        Engine engine = new Engine(new Config(home), 0, 0, 0, Map.of());
        try {
            engine.start(List.of());
            check(engine.ops.containsKey("diag.ping"), "authenticated ping op registered");
            check(engine.ops.containsKey("diag.poke"), "friendly poke op registered");
            check(engine.ops.containsKey("diag.speed"), "encrypted speed-test op registered");

            Engine.Req badSize = new Engine.Req();
            badSize.method = "POST";
            badSize.body = Json.map("peerId", "unknown", "bytes", 1024);
            expect(400, () -> engine.routes.get("POST /api/network/speed-test").handle(badSize),
                    "rejects undersized benchmark before attempting a connection");

            Engine.Req tooLarge = new Engine.Req();
            tooLarge.method = "POST";
            tooLarge.body = Json.map("peerId", "unknown", "bytes", 64L << 20);
            expect(400, () -> engine.routes.get("POST /api/network/speed-test").handle(tooLarge),
                    "rejects oversized benchmark payload");

            Engine.Req unknownPoke = new Engine.Req();
            unknownPoke.method = "POST";
            unknownPoke.body = Json.map("peerId", "not-a-peer");
            expect(403, () -> engine.routes.get("POST /api/network/poke").handle(unknownPoke),
                    "does not poke an unknown or unpaired device");
            System.out.println("NetworkToolsRegression: PASS");
        } finally {
            engine.stop();
            try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }

    @FunctionalInterface private interface Action { Object run() throws Exception; }

    private static void expect(int status, Action action, String label) throws Exception {
        try { action.run(); }
        catch (Engine.ApiError error) {
            if (error.status == status) return;
            throw new AssertionError(label + ": expected " + status + ", got " + error.status, error);
        }
        throw new AssertionError(label + ": expected API error " + status);
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}

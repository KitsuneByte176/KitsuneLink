import lt.RuntimeDiagnosticsHistory;
import java.nio.file.*;
import java.util.*;

public final class RuntimeDiagnosticsHistoryRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kl-runtime-history-");
        try {
            // A crash between removing consent and deleting the history file
            // must not resurrect previously collected diagnostics on restart.
            Files.writeString(home.resolve("runtime-diagnostics.json"),
                    "[{\"uptimeMillis\":1,\"knownPeerCount\":1,\"onlinePeerCount\":1,"
                    + "\"registeredFeatureCount\":1,\"registeredRouteCount\":1,"
                    + "\"registeredOperationCount\":1,\"workerPoolActive\":1,"
                    + "\"workerPoolSize\":1,\"workerPoolQueued\":1,"
                    + "\"schedulerPoolSize\":1,\"sampledAt\":1}]");
            RuntimeDiagnosticsHistory history = new RuntimeDiagnosticsHistory(home);
            check(history.list().isEmpty(), "history must not load without consent");
            check(!Files.exists(home.resolve("runtime-diagnostics.json")),
                    "stale history must be deleted when consent is absent");
            Map<String,Object> metrics = new LinkedHashMap<>();
            for (String key : List.of("uptimeMillis", "knownPeerCount", "onlinePeerCount", "registeredFeatureCount",
                    "registeredRouteCount", "registeredOperationCount", "workerPoolActive", "workerPoolSize",
                    "workerPoolQueued", "schedulerPoolSize", "sampledAt")) metrics.put(key, 1L);
            metrics.put("peerName", "must-not-persist");
            history.record(metrics);
            check(history.list().isEmpty(), "collection must default off");
            history.setEnabled(true);
            history.record(metrics);
            check(history.list().size() == 1, "enabled sample not recorded");
            check(!history.list().get(0).containsKey("peerName"), "non-aggregate field leaked");
            RuntimeDiagnosticsHistory restarted = new RuntimeDiagnosticsHistory(home);
            check(restarted.enabled() && restarted.list().size() == 1, "history/consent did not survive restart");
            restarted.setEnabled(false);
            check(!restarted.enabled() && restarted.list().isEmpty(), "disable must clear stored diagnostics");
            check(!Files.exists(home.resolve("runtime-diagnostics.json")), "diagnostic file remains after opt-out");
            System.out.println("RuntimeDiagnosticsHistoryRegression: PASS");
        } finally {
            try (var paths = Files.walk(home)) { paths.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} }); }
        }
    }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}

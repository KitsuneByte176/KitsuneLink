package lt;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Opt-in, bounded local history of aggregate runtime counters only. */
public final class RuntimeDiagnosticsHistory {
    private static final int MAX_SAMPLES = 1440;
    private final Path file;
    private final List<Map<String,Object>> samples = new ArrayList<>();
    private boolean enabled;

    public RuntimeDiagnosticsHistory(Path home) throws IOException {
        Files.createDirectories(home);
        file = home.resolve("runtime-diagnostics.json");
        Path consent = home.resolve("runtime-diagnostics.enabled");
        enabled = Files.isRegularFile(consent, LinkOption.NOFOLLOW_LINKS)
                && "enabled".equals(Files.readString(consent).trim());
        if (enabled) load();
        else Files.deleteIfExists(file);
    }

    public synchronized boolean enabled() { return enabled; }

    public synchronized void setEnabled(boolean value) throws IOException {
        enabled = value;
        if (value) {
            Path consent = file.getParent().resolve("runtime-diagnostics.enabled");
            if (Files.isSymbolicLink(consent)) Files.deleteIfExists(consent);
            Files.writeString(consent, "enabled", StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }
        else {
            Files.deleteIfExists(file.getParent().resolve("runtime-diagnostics.enabled"));
            samples.clear();
            Files.deleteIfExists(file);
        }
    }

    public synchronized void record(Map<String,Object> metrics) {
        if (!enabled) return;
        Map<String,Object> safe = new LinkedHashMap<>();
        for (String key : List.of("uptimeMillis", "knownPeerCount", "onlinePeerCount", "registeredFeatureCount",
                "registeredRouteCount", "registeredOperationCount", "workerPoolActive", "workerPoolSize",
                "workerPoolQueued", "schedulerPoolSize", "sampledAt")) {
            Object value = metrics.get(key);
            if (value instanceof Number) safe.put(key, value);
        }
        if (safe.size() != 11) return;
        samples.add(safe);
        while (samples.size() > MAX_SAMPLES) samples.remove(0);
        try { persist(); } catch (IOException ignored) { /* diagnostics must never disrupt the engine */ }
    }

    public synchronized List<Map<String,Object>> list() {
        List<Map<String,Object>> copy = new ArrayList<>();
        for (Map<String,Object> row : samples) copy.add(new LinkedHashMap<>(row));
        return copy;
    }

    private void load() throws IOException {
        if (Files.isSymbolicLink(file)) {
            Files.deleteIfExists(file);
            return;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            Object parsed = Json.parse(Files.readString(file));
            if (parsed instanceof List<?> rows) for (Object row : rows) {
                if (row instanceof Map<?,?> map) {
                    Map<String,Object> safe = new LinkedHashMap<>();
                    for (String key : List.of("uptimeMillis", "knownPeerCount", "onlinePeerCount", "registeredFeatureCount",
                            "registeredRouteCount", "registeredOperationCount", "workerPoolActive", "workerPoolSize",
                            "workerPoolQueued", "schedulerPoolSize", "sampledAt")) {
                        Object v = map.get(key); if (v instanceof Number) safe.put(key, v);
                    }
                    if (safe.size() == 11) samples.add(safe);
                }
            }
        } catch (RuntimeException ex) { samples.clear(); }
        while (samples.size() > MAX_SAMPLES) samples.remove(0);
    }

    private void persist() throws IOException {
        Path tmp = Files.createTempFile(file.getParent(), "runtime-diagnostics-", ".tmp");
        try {
            Files.writeString(tmp, Json.write(samples), StandardOpenOption.TRUNCATE_EXISTING);
            try { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }
}

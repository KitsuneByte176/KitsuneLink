import lt.Config;
import lt.Engine;
import lt.Feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Required built-ins fail closed; optional extensions are isolated and cleaned up. */
public final class StartupFailurePolicyRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("lt-startup-policy-");
        AtomicBoolean requiredStopped = new AtomicBoolean();
        Engine failed = new Engine(new Config(root.resolve("required")), 0, 0, 0, Map.of());
        Feature first = feature("first", () -> {}, requiredStopped);
        Feature brokenRequired = new Feature() {
            public String id() { return "broken-required"; }
            public void start(Engine e) throws Exception { throw new Exception("injected required failure"); }
        };
        boolean aborted = false;
        try { failed.start(List.of(first, brokenRequired), List.of()); }
        catch (IllegalStateException expected) { aborted = expected.getMessage().contains("Required feature"); }
        if (!aborted) throw new AssertionError("required feature failure did not abort startup");
        if (!requiredStopped.get()) throw new AssertionError("previously started feature was not stopped");

        AtomicBoolean optionalStopped = new AtomicBoolean();
        AtomicBoolean coreStarted = new AtomicBoolean();
        Engine healthy = new Engine(new Config(root.resolve("optional")), 0, 0, 0, Map.of());
        Feature core = feature("core", () -> coreStarted.set(true), new AtomicBoolean());
        Feature brokenOptional = new Feature() {
            public String id() { return "broken-optional"; }
            public void start(Engine e) throws Exception { throw new Exception("injected optional failure"); }
            public void stop() { optionalStopped.set(true); }
        };
        try {
            healthy.start(List.of(core), List.of(brokenOptional));
            if (!coreStarted.get()) throw new AssertionError("required core feature did not start");
            if (!optionalStopped.get()) throw new AssertionError("failed optional feature was not cleaned up");
            if (!healthy.featureIds().equals(List.of("core"))) throw new AssertionError("failed optional feature was retained");
        } finally { healthy.stop(); }
        System.out.println("Required/optional startup failure isolation and rollback passed");
    }

    private static Feature feature(String id, Runnable onStart, AtomicBoolean stopped) {
        return new Feature() {
            public String id() { return id; }
            public void start(Engine e) { onStart.run(); }
            public void stop() { stopped.set(true); }
        };
    }
}

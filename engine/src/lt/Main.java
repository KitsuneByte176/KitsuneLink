package lt;

import lt.features.DiscoveryFeature;
import lt.features.FolderPullFeature;
import lt.features.HistoryFeature;
import lt.features.ReleaseUpdateFeature;
import lt.features.TrayFeature;
import lt.features.PhoneFeature;
import lt.features.SyncFeature;
import lt.features.SharingFeature;
import lt.features.TextFeature;
import lt.features.TransferFeature;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * KitsuneLink engine.
 *
 * Options:
 *   --home DIR            where settings live (default ~/.lantransfer; retained for upgrade compatibility)
 *   --tcp-port N          port other devices connect to (default 45455)
 *   --api-port N          local port for the desktop window (default 45456)
 *   --discovery-port N    UDP port used to find devices (default 45454)
 *   --no-discovery        don't broadcast/listen (add devices by IP)
 *   --no-tray             no tray icon (notifications then use the desktop's own notifier if any)
 *   --watch-stdin         exit when standard input closes (legacy; the window no longer uses this)
 *   --ui-command PATH     launcher the tray's "Open KitsuneLink" item starts when no window is running
 *   --phone-port N        port for the optional phone page (default 45460; the page is off until enabled)
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) continue;
            String k = args[i].substring(2);
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) opt.put(k, args[++i]);
            else opt.put(k, "true");
        }

        Path home = resolveHome(opt, System.getenv(), System.getProperty("user.home"));
        Config cfg = new Config(home);
        Engine engine = new Engine(cfg,
                intOpt(opt, "tcp-port", 45455), intOpt(opt, "api-port", 45456), intOpt(opt, "discovery-port", 45454), opt);

        List<Feature> requiredFeatures = new ArrayList<>();
        requiredFeatures.add(new DiscoveryFeature());
        requiredFeatures.add(new TransferFeature());
        requiredFeatures.add(new SharingFeature());
        TextFeature textFeature = new TextFeature();
        requiredFeatures.add(textFeature);
        requiredFeatures.add(new FolderPullFeature());
        requiredFeatures.add(new SyncFeature());
        requiredFeatures.add(new HistoryFeature());
        // Tray and third-party extensions are optional; core transfer/sync services are not.
        List<Feature> optionalFeatures = new ArrayList<>();
        optionalFeatures.add(new ReleaseUpdateFeature());
        optionalFeatures.add(new TrayFeature());
        optionalFeatures.add(new PhoneFeature(textFeature::receiveLocal));
        optionalFeatures.addAll(loadExternalFeatures(home.resolve("features")));

        try {
            engine.start(requiredFeatures, optionalFeatures);
        } catch (java.net.BindException e) {
            System.err.println("Could not start: a port is already in use (" + e.getMessage() + "). Is KitsuneLink already running?");
            System.exit(2);
        }

        Path info = home.resolve("api.json");
        Files.writeString(info, Json.write(Json.map("apiPort", engine.apiPort, "token", engine.apiToken,
                "pid", ProcessHandle.current().pid())), StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(info, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignored) { }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            engine.stop();
            try { Files.deleteIfExists(info); } catch (Exception ignored) { }
        }));

        System.out.println("LANTRANSFER_READY " + Json.write(Json.map("apiPort", engine.apiPort, "token", engine.apiToken)));
        System.out.flush();

        if (opt.containsKey("watch-stdin")) {
            Thread t = new Thread(() -> {
                try {
                    while (System.in.read() >= 0) { /* ignore */ }
                } catch (Exception ignored) { }
                System.exit(0); // the window closed or died
            }, "lt-stdin");
            t.setDaemon(true);
            t.start();
        }

        Thread.currentThread().join();
    }

    static Path resolveHome(Map<String, String> options, Map<String, String> environment, String userHome) {
        if (options.containsKey("home")) return Paths.get(options.get("home")).toAbsolutePath().normalize();
        String configured = environment.get("KITSUNELINK_HOME");
        if (configured == null || configured.isBlank()) configured = environment.get("LANTRANSFER_HOME");
        if (configured != null && !configured.isBlank()) return Paths.get(configured).toAbsolutePath().normalize();
        return Paths.get(userHome, ".lantransfer").toAbsolutePath().normalize();
    }

    private static int intOpt(Map<String, String> o, String k, int def) {
        try { return o.containsKey(k) ? Integer.parseInt(o.get(k)) : def; } catch (NumberFormatException e) { return def; }
    }

    /** Extra features dropped into ~/.lantransfer/features/*.jar (see Feature.java). */
    private static List<Feature> loadExternalFeatures(Path dir) {
        List<Feature> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
            List<URL> urls = new ArrayList<>();
            for (Path p : ds) urls.add(p.toUri().toURL());
            if (urls.isEmpty()) return out;
            URLClassLoader cl = new URLClassLoader(urls.toArray(new URL[0]), Main.class.getClassLoader());
            for (Feature f : ServiceLoader.load(Feature.class, cl)) out.add(f);
        } catch (Throwable t) {
            Engine.log("Could not load extra features: " + t);
        }
        return out;
    }
}

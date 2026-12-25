package lt.fx;

import lt.Json;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Starts the Java engine when needed, or attaches to an engine already running for this user. */
public final class EngineProcess {
    private Process process;
    private boolean ownsProcess;
    private final ArrayDeque<String> recentLog = new ArrayDeque<>();

    public EngineClient attachOrStart() throws Exception {
        Path home = defaultHome();
        Path info = home.resolve("api.json");
        if (Files.isRegularFile(info)) {
            try {
                Map<String, Object> d = Json.parseObject(Files.readString(info, StandardCharsets.UTF_8));
                EngineClient existing = new EngineClient(((Number) d.get("apiPort")).intValue(), String.valueOf(d.get("token")));
                existing.state();
                return existing;
            } catch (Exception ignored) {
                // A stale api.json is left behind if the engine was killed unexpectedly.
            }
        }

        String java = findJava();
        ProcessBuilder pb = engineCommand(java);
        pb.directory(projectRoot().toFile());
        pb.redirectErrorStream(true);
        process = pb.start();
        ownsProcess = true;

        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        Process running = process;
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (recentLog) {
                        recentLog.addLast(line);
                        while (recentLog.size() > 30) recentLog.removeFirst();
                    }
                    lines.offer(line);
                }
            } catch (IOException ignored) { }
            lines.offer("\u0000PROCESS_ENDED");
        }, "kitsunelink-engine-output");
        reader.setDaemon(true);
        reader.start();

        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (System.nanoTime() < deadline) {
            String line = lines.poll(500, TimeUnit.MILLISECONDS);
            if (line == null) continue;
            if (line.equals("\u0000PROCESS_ENDED")) break;
            if (line.startsWith("LANTRANSFER_READY ")) {
                Map<String, Object> ready = Json.parseObject(line.substring("LANTRANSFER_READY ".length()));
                return new EngineClient(((Number) ready.get("apiPort")).intValue(), String.valueOf(ready.get("token")));
            }
        }
        String log;
        synchronized (recentLog) { log = String.join("\n", recentLog); }
        stop();
        throw new IOException("The engine did not start.\n\n" + log);
    }

    public void stop() {
        Process p = process;
        process = null;
        // The engine is intentionally detached. It is stopped only by the
        // authenticated /api/shutdown action, never by closing the UI process.
        if (p != null) {
            try { p.getInputStream().close(); } catch (IOException ignored) { }
        }
    }

    private static String findJava() throws IOException {
        String home = System.getProperty("java.home");
        Path candidate = Path.of(home, "bin", isWindows() ? "java.exe" : "java");
        if (Files.isExecutable(candidate)) return candidate.toString();
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                Path p = Path.of(dir, isWindows() ? "java.exe" : "java");
                if (Files.isExecutable(p)) return p.toString();
            }
        }
        throw new IOException("Java 17 or newer was not found. Install a JDK/JRE and try again.");
    }

    private static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }

    static Path defaultHome() {
        String env = System.getenv("KITSUNELINK_HOME");
        if (env == null || env.isBlank()) env = System.getenv("LANTRANSFER_HOME"); // legacy environment variable
        return env == null || env.isBlank()
                ? Path.of(System.getProperty("user.home"), ".lantransfer") // preserve existing user data during the rename
                : Path.of(env).toAbsolutePath();
    }

    private static Path projectRoot() {
        Path cwd = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        if (Files.isDirectory(cwd.resolve("engine"))) return cwd;
        if (Files.isDirectory(cwd.resolve("../engine"))) return cwd.resolve("..").normalize();
        return cwd;
    }

    /** Packaged app: the engine classes are inside this same jar. Dev checkout: use engine/lantransfer-engine.jar. */
    private static ProcessBuilder engineCommand(String java) throws IOException {
        try {
            Path self = Path.of(EngineProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isRegularFile(self) && self.toString().endsWith(".jar")) {
                return withUiCommand(engineJvm(java, "-cp", self.toString(), "lt.Main"));
            }
        } catch (Exception ignored) { }
        Path jar = findEngineJar();
        if (jar == null) {
            throw new IOException("engine/lantransfer-engine.jar is missing. Build it with engine/build.bat or engine/build.sh first.");
        }
        return withUiCommand(engineJvm(java, "-jar", jar.toString()));
    }

    private static ProcessBuilder engineJvm(String java, String... applicationArgs) {
        int heap = RuntimeProfile.engineHeapMb();
        List<String> command = new ArrayList<>();
        command.add(java);
        command.add("-Xms16m");
        command.add("-Xmx" + heap + "m");
        if (RuntimeProfile.lowResource()) command.add("-XX:+UseSerialGC");
        command.addAll(List.of(applicationArgs));
        return new ProcessBuilder(command);
    }

    /** Let the engine's tray menu start this app again when its window is not running (installed apps only). */
    private static ProcessBuilder withUiCommand(ProcessBuilder pb) {
        String launcher = System.getProperty("jpackage.app-path");
        if (launcher != null && !launcher.isBlank()) {
            List<String> command = new ArrayList<>(pb.command());
            command.add("--ui-command");
            command.add(launcher);
            pb.command(command);
        }
        return pb;
    }

    private static Path findEngineJar() {
        Path root = projectRoot();
        List<Path> candidates = List.of(root.resolve("engine/lantransfer-engine.jar"),
                root.resolve("../engine/lantransfer-engine.jar"), Path.of("engine/lantransfer-engine.jar").toAbsolutePath());
        return candidates.stream().map(Path::normalize).filter(Files::isRegularFile).findFirst().orElse(null);
    }
}

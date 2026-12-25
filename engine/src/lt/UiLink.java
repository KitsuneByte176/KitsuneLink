package lt;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.function.Consumer;

/**
 * Single-instance guard and tiny local control channel for the desktop window.
 *
 * The first window holds an OS file lock ({@code ui.guard}; released automatically if the process dies) and
 * listens on a loopback port recorded, together with a random token, in {@code ui.lock} (owner-only permissions).
 * Anything that knows the token (a second launch, the engine's tray menu) can send one command line:
 * {@code KL1 <token> <COMMAND>}. Commands: PING, SHOW, QUIT, SEND &lt;base64url path&gt;[,...].
 * A line without the right token is dropped, so a web page poking at the port can do nothing.
 */
public final class UiLink implements Closeable {
    private static final int MAX_LINE = 256 * 1024;
    private static final SecureRandom RNG = new SecureRandom();

    private final Path lockFile;
    private final FileChannel guardChannel;
    private final FileLock guardLock;
    private final ServerSocket server;
    private final String token;
    private volatile boolean closed;

    private UiLink(Path lockFile, FileChannel guardChannel, FileLock guardLock, ServerSocket server, String token) {
        this.lockFile = lockFile;
        this.guardChannel = guardChannel;
        this.guardLock = guardLock;
        this.server = server;
        this.token = token;
    }

    /**
     * Become the single window instance. Returns null when another live window already holds the guard.
     * {@code handler} receives every authenticated command except PING, on a background thread.
     */
    public static UiLink acquire(Path home, Consumer<String> handler) throws IOException {
        Files.createDirectories(home);
        Path guard = home.resolve("ui.guard");
        FileChannel ch = FileChannel.open(guard, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = ch.tryLock();
        } catch (java.nio.channels.OverlappingFileLockException sameJvm) {
            lock = null;
        }
        if (lock == null) { ch.close(); return null; }

        ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        byte[] raw = new byte[24];
        RNG.nextBytes(raw);
        String token = HexFormat.of().formatHex(raw);
        Path lockFile = home.resolve("ui.lock");
        Path tmp = home.resolve("ui.lock.tmp");
        Files.writeString(tmp, Json.write(Json.map("port", ss.getLocalPort(), "token", token,
                "pid", ProcessHandle.current().pid())), StandardCharsets.UTF_8);
        try { Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        catch (Exception ignored) { }
        try { Files.move(tmp, lockFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(tmp, lockFile, StandardCopyOption.REPLACE_EXISTING); }

        UiLink link = new UiLink(lockFile, ch, lock, ss, token);
        Thread t = new Thread(() -> link.serve(handler), "kitsunelink-ui-link");
        t.setDaemon(true);
        t.start();
        return link;
    }

    private void serve(Consumer<String> handler) {
        while (!closed) {
            try (Socket s = server.accept()) {
                s.setSoTimeout(2000);
                String line = readLine(s.getInputStream());
                String command = parse(line);
                OutputStream out = s.getOutputStream();
                if (command == null) { out.write("NO\n".getBytes(StandardCharsets.US_ASCII)); out.flush(); continue; }
                out.write("OK\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                if (!command.equals("PING")) {
                    try { handler.accept(command); } catch (RuntimeException ignored) { }
                }
            } catch (IOException e) {
                if (closed) return;
            }
        }
    }

    private String parse(String line) {
        if (line == null) return null;
        String[] parts = line.split(" ", 3);
        if (parts.length != 3 || !parts[0].equals("KL1")) return null;
        boolean ok = MessageDigest.isEqual(parts[1].getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
        return ok && !parts[2].isBlank() ? parts[2].strip() : null;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            b.write(c);
            if (b.size() > MAX_LINE) return null;
        }
        return b.toString(StandardCharsets.UTF_8).strip();
    }

    /** Send a command to the running window. Retries briefly so a window that is still starting can answer. */
    public static boolean send(Path home, String command, int attempts) {
        for (int i = 0; i < Math.max(1, attempts); i++) {
            if (sendOnce(home, command)) return true;
            try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    public static boolean send(Path home, String command) { return send(home, command, 1); }

    private static boolean sendOnce(Path home, String command) {
        try {
            Map<String, Object> info = Json.parseObject(Files.readString(home.resolve("ui.lock"), StandardCharsets.UTF_8));
            int port = ((Number) info.get("port")).intValue();
            String token = String.valueOf(info.get("token"));
            try (Socket s = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port)) {
                s.setSoTimeout(2000);
                s.getOutputStream().write(("KL1 " + token + " " + command + "\n").getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                return "OK".equals(readLine(s.getInputStream()));
            }
        } catch (Exception e) {
            return false;
        }
    }

    // ---- SEND command helpers ----

    public static String encodeSend(List<Path> paths) {
        StringBuilder sb = new StringBuilder("SEND ");
        for (int i = 0; i < paths.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(paths.get(i).toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8)));
        }
        return sb.toString();
    }

    public static List<Path> decodeSend(String command) {
        List<Path> out = new ArrayList<>();
        if (command == null || !command.startsWith("SEND ")) return out;
        for (String part : command.substring(5).split(",")) {
            if (part.isBlank()) continue;
            try {
                out.add(Paths.get(new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8)));
            } catch (IllegalArgumentException ignored) { }
        }
        return out;
    }

    @Override
    public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) { }
        try { Files.deleteIfExists(lockFile); } catch (IOException ignored) { }
        try { guardLock.release(); } catch (IOException ignored) { }
        try { guardChannel.close(); } catch (IOException ignored) { }
    }
}

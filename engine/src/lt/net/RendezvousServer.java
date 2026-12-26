package lt.net;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * Optional TLS rendezvous metadata service. Stores at most two short-lived,
 * device-signed announcements per random invitation token; never stores files.
 */
public final class RendezvousServer implements AutoCloseable {
    private static final byte[] MAGIC = {'K','L','R','V'};
    private static final int VERSION = 1;
    private static final int TOKEN_BYTES = 32;
    private static final int MAX_ANNOUNCEMENT_BYTES = 8192;
    private static final int MAX_ROOMS = 10_000;
    private static final long ROOM_LIFETIME_MILLIS = 5 * 60 * 1000L;

    private final ServerSocket listener;
    private final Map<String, Room> rooms = new HashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            4, 16, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            r -> { Thread t = new Thread(r, "kitsunelink-rendezvous"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.AbortPolicy());
    private volatile boolean running;
    private Thread acceptThread;

    /** Injected listener also supports deterministic loopback tests. */
    public RendezvousServer(ServerSocket listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2) {
            System.err.println("Usage: RendezvousServer <PKCS12-keystore> [port]");
            System.err.println("Set KITSUNELINK_RELAY_KEYSTORE_PASSWORD or provide it at the console prompt.");
            System.exit(2);
        }
        int port = args.length == 2 ? Integer.parseInt(args[1]) : 45458;
        String configuredPassword = System.getenv("KITSUNELINK_RELAY_KEYSTORE_PASSWORD");
        char[] password;
        if (configuredPassword != null && !configuredPassword.isEmpty()) password = configuredPassword.toCharArray();
        else {
            java.io.Console console = System.console();
            if (console == null) throw new IllegalStateException("Set KITSUNELINK_RELAY_KEYSTORE_PASSWORD when running without an interactive console");
            password = console.readPassword("Rendezvous keystore password: ");
            if (password == null || password.length == 0) throw new IllegalArgumentException("Keystore password is required");
        }
        javax.net.ssl.SSLContext context;
        try { context = RelayServer.serverContext(Path.of(args[0]), password); }
        finally { Arrays.fill(password, '\0'); }
        SSLServerSocketFactory factory = context.getServerSocketFactory();
        SSLServerSocket server = (SSLServerSocket) factory.createServerSocket();
        server.setReuseAddress(true);
        server.bind(new java.net.InetSocketAddress(port));
        server.setEnabledProtocols(Arrays.stream(server.getSupportedProtocols())
                .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
        try (RendezvousServer service = new RendezvousServer(server)) {
            service.start();
            System.out.println("KitsuneLink rendezvous listening on TLS port " + port);
            new CountDownLatch(1).await();
        }
    }

    public synchronized void start() {
        if (running) throw new IllegalStateException("Rendezvous server is already running");
        running = true;
        acceptThread = new Thread(this::acceptLoop, "kitsunelink-rendezvous-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = listener.accept();
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(10_000);
                try { workers.execute(() -> handle(socket)); }
                catch (RejectedExecutionException overloaded) { closeQuietly(socket); }
            } catch (IOException failure) {
                if (running) System.err.println("Rendezvous accept failed: " + failure.getMessage());
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            byte[] magic = new byte[4];
            in.readFully(magic);
            if (!MessageDigest.isEqual(MAGIC, magic) || in.readUnsignedByte() != VERSION)
                throw new IOException("Invalid rendezvous protocol");
            int operation = in.readUnsignedByte();
            if (operation != 1 && operation != 2) throw new IOException("Invalid rendezvous operation");
            byte[] token = new byte[TOKEN_BYTES];
            in.readFully(token);
            String key = hex(MessageDigest.getInstance("SHA-256").digest(token));
            Arrays.fill(token, (byte) 0);
            long now = System.currentTimeMillis();

            if (operation == 1) {
                int length = in.readInt();
                if (length < 64 || length > MAX_ANNOUNCEMENT_BYTES) throw new IOException("Invalid announcement size");
                byte[] announcement = new byte[length];
                in.readFully(announcement);
                int status = store(key, announcement, now);
                out.writeByte(status);
            } else {
                List<byte[]> announcements = load(key, now);
                out.writeByte(0);
                out.writeByte(announcements.size());
                for (byte[] announcement : announcements) {
                    out.writeInt(announcement.length);
                    out.write(announcement);
                }
            }
            out.flush();
        } catch (Exception ignored) {
            // Invitation tokens, signed metadata and peer addresses are never logged.
        }
    }

    private int store(String key, byte[] announcement, long now) throws Exception {
        synchronized (rooms) {
            rooms.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
            Room room = rooms.get(key);
            if (room == null) {
                if (rooms.size() >= MAX_ROOMS) return 1;
                room = new Room(now + ROOM_LIFETIME_MILLIS);
                rooms.put(key, room);
            }
            synchronized (room) {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(announcement);
                for (byte[] existing : room.announcements) {
                    if (MessageDigest.isEqual(digest, MessageDigest.getInstance("SHA-256").digest(existing))) return 0;
                }
                if (room.announcements.size() >= 2) return 1;
                room.announcements.add(announcement.clone());
                return 0;
            }
        }
    }

    private List<byte[]> load(String key, long now) {
        synchronized (rooms) {
            rooms.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
            Room room = rooms.get(key);
            if (room == null) return List.of();
            synchronized (room) {
                List<byte[]> result = new ArrayList<>();
                for (byte[] value : room.announcements) result.add(value.clone());
                return result;
            }
        }
    }

    public int activeRoomCount() {
        synchronized (rooms) { return rooms.size(); }
    }

    @Override public synchronized void close() {
        running = false;
        closeQuietly(listener);
        workers.shutdownNow();
        if (acceptThread != null) {
            try { acceptThread.join(1_000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        synchronized (rooms) { rooms.clear(); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format("%02x", b & 255));
        return out.toString();
    }
    private static void closeQuietly(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }
    private static void closeQuietly(ServerSocket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    private static final class Room {
        final long expiresAt;
        final List<byte[]> announcements = new ArrayList<>(2);
        Room(long expiresAt) { this.expiresAt = expiresAt; }
    }
}

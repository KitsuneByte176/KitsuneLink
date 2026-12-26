package lt.net;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import java.io.*;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.Socket;
import java.nio.file.Path;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Optional TLS relay for two KitsuneLink peers. The relay sees only a random
 * room capability and opaque LTF2 ciphertext; it does not terminate LTF2.
 *
 * Run with: RelayServer <PKCS12-keystore> <keystore-password> [port]
 */
public final class RelayServer implements AutoCloseable {
    private static final byte[] MAGIC = {'K','L','R','1'};
    private static final int TOKEN_BYTES = 32;
    private static final int MAX_ROOMS = 128;
    private static final int MAX_CONSUMED_TOKENS = 4096;
    private static final long TOKEN_REPLAY_WINDOW_MILLIS = 2 * 60 * 60 * 1000L + 10 * 60 * 1000L;
    private static final long MAX_ROOM_BYTES = 20L * 1024 * 1024 * 1024;
    private static final long MAX_ROOM_MILLIS = 2L * 60 * 60 * 1000;
    private static final int HANDSHAKE_TIMEOUT_MS = 5 * 60_000;
    private static final int IDLE_TIMEOUT_MS = 120_000;

    private final ServerSocket listener;
    private final ConcurrentHashMap<String, Room> rooms = new ConcurrentHashMap<>();
    // Retain recently consumed room capabilities after a room closes so a captured
    // five-minute invitation cannot be replayed to create a second relay session.
    private final LinkedHashMap<String, Long> consumedTokens = new LinkedHashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            8, 32, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            r -> { Thread t = new Thread(r, "kitsunelink-relay"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.AbortPolicy());
    private volatile boolean running;
    private Thread acceptThread;

    /** Injected listener also allows deterministic loopback tests without TLS. */
    public RelayServer(ServerSocket listener) {
        this.listener = java.util.Objects.requireNonNull(listener, "listener");
    }

    public static SSLContext serverContext(Path pkcs12, char[] password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(pkcs12)) { store.load(in, password); }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        return context;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2) {
            System.err.println("Usage: RelayServer <PKCS12-keystore> [port]");
            System.err.println("Set KITSUNELINK_RELAY_KEYSTORE_PASSWORD or provide it at the console prompt.");
            System.exit(2);
        }
        int port = args.length == 2 ? Integer.parseInt(args[1]) : 45457;
        String configuredPassword = System.getenv("KITSUNELINK_RELAY_KEYSTORE_PASSWORD");
        char[] password;
        if (configuredPassword != null && !configuredPassword.isEmpty()) {
            password = configuredPassword.toCharArray();
        } else {
            java.io.Console console = System.console();
            if (console == null) throw new IllegalStateException("Set KITSUNELINK_RELAY_KEYSTORE_PASSWORD when running without an interactive console");
            password = console.readPassword("Relay keystore password: ");
            if (password == null || password.length == 0) throw new IllegalArgumentException("Keystore password is required");
        }
        SSLServerSocketFactory factory;
        try {
            factory = serverContext(Path.of(args[0]), password).getServerSocketFactory();
        } finally {
            Arrays.fill(password, '\0');
        }
        SSLServerSocket server = (SSLServerSocket) factory.createServerSocket();
        server.setReuseAddress(true);
        server.bind(new java.net.InetSocketAddress(port));
        server.setEnabledProtocols(Arrays.stream(server.getSupportedProtocols())
                .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
        try (RelayServer relay = new RelayServer(server)) {
            relay.start();
            System.out.println("KitsuneLink relay listening on TLS port " + port);
            new CountDownLatch(1).await();
        }
    }

    public synchronized void start() {
        if (running) throw new IllegalStateException("Relay is already running");
        running = true;
        acceptThread = new Thread(this::acceptLoop, "kitsunelink-relay-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = listener.accept();
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                try {
                    workers.execute(() -> handle(socket));
                } catch (RejectedExecutionException overloaded) {
                    closeQuietly(socket);
                }
            } catch (IOException failure) {
                if (running) System.err.println("Relay accept failed: " + failure.getMessage());
            }
        }
    }

    private void handle(Socket socket) {
        String roomKey = null;
        Room room = null;
        boolean owner = false;
        try {
            DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            byte[] magic = new byte[4];
            input.readFully(magic);
            if (!MessageDigest.isEqual(MAGIC, magic)) throw new IOException("Invalid relay protocol");
            int role = input.readUnsignedByte();
            if (role > 1) throw new IOException("Invalid relay role");
            byte[] token = new byte[TOKEN_BYTES];
            input.readFully(token);
            roomKey = hex(MessageDigest.getInstance("SHA-256").digest(token));
            Arrays.fill(token, (byte) 0);

            synchronized (rooms) {
                long now = System.currentTimeMillis();
                consumedTokens.entrySet().removeIf(entry -> entry.getValue() <= now);
                room = rooms.get(roomKey);
                if (room == null) {
                    if (consumedTokens.containsKey(roomKey) ||
                            rooms.size() >= MAX_ROOMS ||
                            consumedTokens.size() >= MAX_CONSUMED_TOKENS) {
                        output.writeByte(2); output.flush(); return;
                    }
                    consumedTokens.put(roomKey, now + TOKEN_REPLAY_WINDOW_MILLIS);
                    room = new Room(roomKey);
                    rooms.put(roomKey, room);
                }
            }
            owner = room.attach(socket, role);
            if (!owner) {
                output.writeByte(1); output.flush(); return;
            }
            if (!room.paired.await(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                output.writeByte(2); output.flush();
                throw new SocketTimeoutException("Relay room pairing timed out");
            }
            if (role == 0) {
                synchronized (room) {
                    if (room.closed) throw new EOFException("Relay room closed");
                    room.first.getOutputStream().write(new byte[]{0});
                    room.first.getOutputStream().flush();
                    room.second.getOutputStream().write(new byte[]{0});
                    room.second.getOutputStream().flush();
                }
                pump(room);
            } else {
                room.finished.await(MAX_ROOM_MILLIS, TimeUnit.MILLISECONDS);
            }
        } catch (Exception ignored) {
            // Do not log room tokens, invitation material, or forwarded payloads.
        } finally {
            if (room != null && owner) closeRoom(room);
            if (room == null || !owner) closeQuietly(socket);
        }
    }

    private void pump(Room room) {
        room.firstSafeTimeout();
        Thread a = new Thread(() -> copy(room, room.first, room.second), "kitsunelink-relay-a");
        Thread b = new Thread(() -> copy(room, room.second, room.first), "kitsunelink-relay-b");
        a.setDaemon(true); b.setDaemon(true);
        a.start(); b.start();
        try {
            a.join(IDLE_TIMEOUT_MS + 2_000L);
            b.join(IDLE_TIMEOUT_MS + 2_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        closeRoom(room);
    }

    private void copy(Room room, Socket source, Socket destination) {
        byte[] buffer = new byte[32 * 1024];
        try {
            InputStream in = source.getInputStream();
            OutputStream out = destination.getOutputStream();
            while (!room.closed && System.currentTimeMillis() - room.createdAt < MAX_ROOM_MILLIS) {
                int count = in.read(buffer);
                if (count < 0) break;
                if (room.bytes.addAndGet(count) > MAX_ROOM_BYTES) break;
                out.write(buffer, 0, count);
                out.flush();
            }
        } catch (IOException ignored) {
            // EOF, timeout or peer disconnect ends the opaque stream.
        } finally {
            room.finished.countDown();
            closeRoom(room);
        }
    }

    private void closeRoom(Room room) {
        synchronized (room) {
            if (room.closed) return;
            room.closed = true;
            synchronized (rooms) { rooms.remove(room.key, room); }
            closeQuietly(room.first);
            closeQuietly(room.second);
            room.finished.countDown();
        }
    }

    public int activeRoomCount() { return rooms.size(); }

    @Override public synchronized void close() {
        running = false;
        closeQuietly(listener);
        for (Room room : rooms.values()) closeRoom(room);
        workers.shutdownNow();
        if (acceptThread != null) {
            try { acceptThread.join(1_000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format("%02x", b & 255));
        return out.toString();
    }
    private static void closeQuietly(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }
    private static void closeQuietly(ServerSocket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    private static final class Room {
        final String key;
        final long createdAt = System.currentTimeMillis();
        final CountDownLatch paired = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicLong bytes = new AtomicLong();
        volatile Socket first, second;
        volatile boolean closed;
        Room(String key) { this.key = key; }
        synchronized boolean attach(Socket socket, int role) {
            if (closed) return false;
            if (role == 0) {
                if (first != null) return false;
                first = socket;
            } else {
                if (second != null) return false;
                second = socket;
            }
            if (first != null && second != null) paired.countDown();
            return true;
        }
        void firstSafeTimeout() {
            try { first.setSoTimeout(IDLE_TIMEOUT_MS); second.setSoTimeout(IDLE_TIMEOUT_MS); }
            catch (SocketException ignored) { }
        }
    }
}

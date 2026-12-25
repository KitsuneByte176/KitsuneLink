package lt;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Devices we know about: found by broadcast, added by IP, or remembered from last time. */
public final class Peers {
    public static final class Peer {
        public final String id;
        public volatile String name = "Unknown", host = "", platform = "Unknown";
        public volatile int port;
        public volatile long lastSeen;
        public volatile boolean manual, failed;

        Peer(String id) { this.id = id; }
    }

    private final ConcurrentHashMap<String, Peer> map = new ConcurrentHashMap<>();

    public Peer seen(String id, String name, String host, int port, boolean manual) {
        return seen(id, name, host, port, manual, "Unknown");
    }

    public Peer seen(String id, String name, String host, int port, boolean manual, String platform) {
        Peer p = map.computeIfAbsent(id, Peer::new);
        p.name = name;
        p.host = host;
        p.port = port;
        if (platform != null && !platform.isBlank() && !platform.equals("Unknown")) p.platform = platform;
        if (manual) p.manual = true;
        p.lastSeen = System.currentTimeMillis();
        p.failed = false;
        return p;
    }

    /** Add a remembered peer that has not been seen yet in this run. */
    public Peer load(String id, String name, String host, int port, boolean manual) {
        return load(id, name, host, port, manual, "Unknown");
    }

    public Peer load(String id, String name, String host, int port, boolean manual, String platform) {
        Peer p = map.computeIfAbsent(id, Peer::new);
        p.name = name;
        p.host = host;
        p.port = port;
        if (platform != null && !platform.isBlank() && !platform.equals("Unknown")) p.platform = platform;
        p.manual = manual;
        return p;
    }

    public Peer get(String id) { return map.get(id); }

    public void remove(String id) { map.remove(id); }

    public List<Peer> all() { return new ArrayList<>(map.values()); }

    public boolean online(Peer p) {
        if (p.failed) return false;
        long age = System.currentTimeMillis() - p.lastSeen;
        return p.lastSeen > 0 && age < (p.manual ? 40_000 : 8_000);
    }
}

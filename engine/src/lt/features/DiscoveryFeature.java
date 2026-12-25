package lt.features;

import lt.Config;
import lt.Engine;
import lt.Feature;
import lt.Json;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Finds other devices on the same network by broadcasting a small "I'm here" message every 2 seconds. */
public final class DiscoveryFeature implements Feature {
    private Engine e;
    private DatagramSocket sock;
    private volatile boolean running;

    @Override public String id() { return "discovery"; }

    @Override public String description() { return "Finds other devices on the same Wi-Fi/LAN automatically"; }

    @Override
    public void start(Engine engine) {
        this.e = engine;
        if ("true".equals(e.options.get("no-discovery"))) {
            Engine.log("Automatic discovery is off (devices can still be added by IP)");
            return;
        }
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.setBroadcast(true);
            sock.bind(new InetSocketAddress(e.discoveryPort));
        } catch (IOException ex) {
            Engine.log("Automatic discovery unavailable (UDP port " + e.discoveryPort + "): " + ex.getMessage());
            return;
        }
        running = true;
        e.pool.submit(this::listen);
        e.pool.submit(this::announce);
    }

    @Override
    public void stop() {
        running = false;
        if (sock != null) sock.close();
    }

    private void listen() {
        byte[] buf = new byte[2048];
        DatagramPacket pk = new DatagramPacket(buf, buf.length);
        while (running) {
            try {
                pk.setLength(buf.length);
                sock.receive(pk);
                handle(new String(pk.getData(), 0, pk.getLength(), StandardCharsets.UTF_8), pk.getAddress());
            } catch (IOException ex) {
                if (running) Engine.log("Discovery listen error: " + ex);
            }
        }
    }

    private void handle(String text, InetAddress from) {
        try {
            Map<String, Object> m = Json.parseObject(text);
            if (!"LANTransfer".equals(m.get("app"))) return;
            String id = Json.str(m, "id", "");
            if (id.isEmpty() || id.length() > 100 || id.equals(e.cfg.deviceId())) return;
            int port = (int) Json.num(m, "port", 0);
            if (port < 1 || port > 65535) return;
            String name = Config.cleanName(Json.str(m, "name", ""), "Unknown");
            String platform = Config.cleanName(Json.str(m, "platform", "Unknown"), "Unknown");
            String host = from.getHostAddress();
            e.peers.seen(id, name, host, port, false, platform);
            e.cfg.updateKnownAddress(id, name, host, port, platform);
        } catch (RuntimeException ignored) {
            // not one of ours / malformed: ignore
        }
    }

    private void announce() {
        while (running) {
            try {
                byte[] data = Json.write(Json.map(
                        "app", "LANTransfer", "product", "KitsuneLink", "v", 1,
                        "id", e.cfg.deviceId(), "name", e.cfg.deviceName(), "platform", lt.Platform.label(), "port", e.tcpPort)).getBytes(StandardCharsets.UTF_8);
                for (InetAddress target : targets()) {
                    try {
                        sock.send(new DatagramPacket(data, data.length, target, e.discoveryPort));
                    } catch (IOException ignored) {
                        // that network may be down; try the others
                    }
                }
            } catch (Exception ex) {
                Engine.log("Discovery announce error: " + ex);
            }
            try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
        }
    }

    private Set<InetAddress> targets() throws SocketException {
        Set<InetAddress> out = new LinkedHashSet<>();
        try { out.add(InetAddress.getByName("255.255.255.255")); } catch (UnknownHostException ignored) { }
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp() || ni.isLoopback()) continue;
            for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                if (ia.getBroadcast() != null) out.add(ia.getBroadcast());
            }
        }
        return out;
    }
}

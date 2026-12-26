package lt.net;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Short-lived, untrusted connection metadata exchanged by the rendezvous
 * and invitation layers. It is deliberately not an authenticated identity.
 */
public record PeerCandidate(String deviceId, Kind kind, String address, int port, long expiresAtEpochMillis) {
    public enum Kind { HOST, SERVER_REFLEXIVE }

    public PeerCandidate {
        if (deviceId == null || deviceId.isBlank() || deviceId.length() > 100)
            throw new IllegalArgumentException("Invalid candidate device ID");
        Objects.requireNonNull(kind, "kind");
        if (address == null || address.isBlank() || address.length() > 128)
            throw new IllegalArgumentException("Invalid candidate address");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid candidate port");
        if (expiresAtEpochMillis <= 0) throw new IllegalArgumentException("Invalid candidate expiry");
        try {
            if (address.indexOf(':') >= 0) {
                if (address.indexOf('%') >= 0 || !(InetAddress.getByName(address) instanceof java.net.Inet6Address))
                    throw new IllegalArgumentException("Candidate address must be a numeric IPv6 address");
            } else {
                String[] octets = address.split("\\.", -1);
                if (octets.length != 4) throw new IllegalArgumentException("Candidate address must be a numeric IP address");
                byte[] raw = new byte[4];
                for (int i = 0; i < 4; i++) {
                    if (!octets[i].matches("[0-9]{1,3}")) throw new IllegalArgumentException("Candidate address must be a numeric IP address");
                    int part = Integer.parseInt(octets[i]);
                    if (part > 255) throw new IllegalArgumentException("Invalid IPv4 candidate address");
                    raw[i] = (byte) part;
                }
                if (!InetAddress.getByAddress(raw).getHostAddress().equals(address))
                    throw new IllegalArgumentException("Candidate IPv4 address is not canonical");
            }
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("Candidate address must be a numeric IP address", ex);
        }
    }

    public boolean isExpired(long nowEpochMillis) { return nowEpochMillis >= expiresAtEpochMillis; }

    public InetSocketAddress socketAddress() {
        return new InetSocketAddress(address, port);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("deviceId", deviceId);
        value.put("kind", kind.name().toLowerCase(java.util.Locale.ROOT));
        value.put("address", address);
        value.put("port", port);
        value.put("expiresAt", expiresAtEpochMillis);
        return value;
    }

    public static PeerCandidate fromMap(Map<String, Object> value, long nowEpochMillis) {
        Objects.requireNonNull(value, "value");
        String id = string(value, "deviceId");
        String kindText = string(value, "kind");
        Kind kind;
        try { kind = Kind.valueOf(kindText.toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException ex) { throw new IllegalArgumentException("Unknown candidate kind", ex); }
        String address = string(value, "address");
        int port = integer(value, "port");
        long expiry = longValue(value, "expiresAt");
        if (expiry <= nowEpochMillis || expiry - nowEpochMillis > 10 * 60 * 1000L)
            throw new IllegalArgumentException("Candidate is expired or has an excessive lifetime");
        return new PeerCandidate(id, kind, address, port, expiry);
    }

    private static String string(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof String s) || s.isBlank()) throw new IllegalArgumentException("Invalid candidate " + key);
        return s;
    }
    private static int integer(Map<String, Object> m, String key) {
        long value = longValue(m, key);
        if (value < 1 || value > 65535) throw new IllegalArgumentException("Invalid candidate " + key);
        return (int) value;
    }
    private static long longValue(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof Number n)) throw new IllegalArgumentException("Invalid candidate " + key);
        return n.longValue();
    }
}

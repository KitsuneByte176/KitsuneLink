package lt.net;

import java.io.IOException;
import java.net.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Gathers a UDP server-reflexive candidate for a short-lived invitation.
 * The returned socket stays bound so NET-4 can probe from the same NAT mapping.
 * This endpoint is UDP-only and must never be passed to a TCP LTF2 connector.
 */
public final class StunCandidateGatherer {
    private static final String DEFAULT_SERVERS = "stun.l.google.com:19302,stun.cloudflare.com:3478";

    public record Result(PeerCandidate candidate, DatagramSocket socket) implements AutoCloseable {
        public Result {
            if (candidate == null || candidate.kind() != PeerCandidate.Kind.SERVER_REFLEXIVE ||
                    socket == null || socket.isClosed() || !socket.isBound()) {
                throw new IllegalArgumentException("A server-reflexive candidate and its bound UDP socket are required");
            }
        }
        @Override public void close() { socket.close(); }
    }

    private StunCandidateGatherer() {}

    public static Result discover(String deviceId, long candidateExpiry, int timeoutPerServerMillis)
            throws IOException {
        if (deviceId == null || deviceId.isBlank() || candidateExpiry <= System.currentTimeMillis()) {
            throw new IllegalArgumentException("Invalid STUN candidate identity or expiry");
        }
        List<InetSocketAddress> servers = configuredServers();
        DatagramSocket socket = new DatagramSocket(null);
        try {
            socket.bind(new InetSocketAddress(0));
            StunClient.Endpoint mapped = StunClient.discoverAny(socket, servers, timeoutPerServerMillis);
            if (!isPublicEndpoint(mapped.address())) {
                throw new IOException("STUN returned a non-public UDP mapping; it is not useful as an internet candidate");
            }
            PeerCandidate candidate = new PeerCandidate(deviceId, PeerCandidate.Kind.SERVER_REFLEXIVE,
                    mapped.address().getHostAddress().split("%", 2)[0], mapped.port(), candidateExpiry);
            return new Result(candidate, socket);
        } catch (IOException | RuntimeException failure) {
            socket.close();
            throw failure;
        }
    }

    static List<InetSocketAddress> configuredServers() throws IOException {
        String configured = System.getProperty("kitsunelink.stun.servers", DEFAULT_SERVERS);
        List<InetSocketAddress> result = new ArrayList<>();
        for (String item : configured.split(",")) {
            String value = item.trim();
            if (value.isEmpty()) continue;
            String host;
            int port;
            if (value.startsWith("[")) {
                int end = value.indexOf(']');
                if (end < 0 || end + 1 >= value.length() || value.charAt(end + 1) != ':')
                    throw new IOException("Invalid bracketed STUN server: " + value);
                host = value.substring(1, end);
                port = parsePort(value.substring(end + 2));
            } else {
                int colon = value.lastIndexOf(':');
                if (colon <= 0 || value.indexOf(':') != colon)
                    throw new IOException("STUN server must be host:port (bracket IPv6 literals): " + value);
                host = value.substring(0, colon);
                port = parsePort(value.substring(colon + 1));
            }
            try {
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    if (result.size() >= 8) break;
                    result.add(new InetSocketAddress(address, port));
                }
            } catch (UnknownHostException unavailable) {
                // A failed DNS lookup for one provider must not prevent trying
                // the remaining independently configured STUN servers.
            }
            if (result.size() >= 8) break;
        }
        if (result.isEmpty()) throw new IOException("No STUN servers are configured");
        return List.copyOf(result);
    }

    private static int parsePort(String text) throws IOException {
        try {
            int port = Integer.parseInt(text);
            if (port < 1 || port > 65535) throw new NumberFormatException();
            return port;
        } catch (NumberFormatException failure) {
            throw new IOException("Invalid STUN server port", failure);
        }
    }

    private static boolean isPublicEndpoint(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() ||
                address.isLinkLocalAddress() || address.isSiteLocalAddress() ||
                address.isMulticastAddress()) return false;
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int a = raw[0] & 255, b = raw[1] & 255;
            if (a == 0 || a == 10 || a == 127 || a >= 224 ||
                    (a == 100 && b >= 64 && b <= 127) ||
                    (a == 169 && b == 254) ||
                    (a == 172 && b >= 16 && b <= 31) ||
                    (a == 192 && (b == 0 || b == 2 || b == 168)) ||
                    (a == 198 && (b == 18 || b == 19 || b == 51)) ||
                    (a == 203 && b == 0 && (raw[2] & 255) == 113)) return false;
        } else if (raw.length == 16) {
            int first = raw[0] & 255;
            if ((first & 0xfe) == 0xfc) return false; // IPv6 unique-local
        }
        return true;
    }
}

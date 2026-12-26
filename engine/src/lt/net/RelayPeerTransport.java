package lt.net;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLParameters;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.Objects;

/** Client half of the optional KLR1 opaque-byte relay protocol. */
public final class RelayPeerTransport implements PeerTransport {
    private final Socket socket;
    private final InputStream input;
    private final OutputStream output;
    private final String remote;

    private RelayPeerTransport(Socket socket, InputStream input, OutputStream output) {
        this.socket = socket;
        this.input = input;
        this.output = output;
        this.remote = socket.getRemoteSocketAddress() == null ? "relay" : socket.getRemoteSocketAddress().toString();
    }

    public static RelayPeerTransport connectTls(String host, int port, byte[] roomToken,
                                                 int role, SSLSocketFactory factory,
                                                 int timeoutMillis) throws IOException {
        Objects.requireNonNull(factory, "factory");
        Socket raw = new Socket();
        SSLSocket socket = null;
        try {
            raw.connect(new InetSocketAddress(host, port), timeoutMillis);
            socket = (SSLSocket) factory.createSocket(raw, host, port, true);
            socket.setSoTimeout(timeoutMillis);
            SSLParameters tlsParameters = socket.getSSLParameters();
            tlsParameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(tlsParameters);
            socket.setEnabledProtocols(Arrays.stream(socket.getSupportedProtocols())
                    .filter(p -> p.equals("TLSv1.3") || p.equals("TLSv1.2")).toArray(String[]::new));
            socket.startHandshake();
            return connect(socket, roomToken, role, timeoutMillis);
        } catch (IOException | RuntimeException failure) {
            try { if (socket != null) socket.close(); else raw.close(); }
            catch (IOException ignored) { }
            throw failure;
        }
    }

    /** Use an already connected socket; intended for tests and custom TLS trust policies. */
    public static RelayPeerTransport connect(Socket socket, byte[] roomToken,
                                               int role, int timeoutMillis) throws IOException {
        Objects.requireNonNull(socket, "socket");
        if (roomToken == null || roomToken.length != 32) throw new IllegalArgumentException("Relay room token must be 32 bytes");
        if (role < 0 || role > 1) throw new IllegalArgumentException("Relay role must be 0 or 1");
        if (timeoutMillis < 100 || timeoutMillis > 300_000) throw new IllegalArgumentException("Invalid relay timeout");
        socket.setSoTimeout(timeoutMillis);
        BufferedOutputStream bufferedOutput = new BufferedOutputStream(socket.getOutputStream());
        BufferedInputStream bufferedInput = new BufferedInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(bufferedOutput);
        DataInputStream in = new DataInputStream(bufferedInput);
        out.write(new byte[]{'K','L','R','1'});
        out.writeByte(role);
        out.write(roomToken);
        out.flush();
        int status = in.readUnsignedByte();
        if (status != 0) {
            socket.close();
            throw new IOException(status == 1 ? "Relay room role is already occupied" : "Relay room could not be paired");
        }
        socket.setSoTimeout(120_000);
        // Keep the buffered streams: read-ahead may already contain the first LTF2 bytes.
        return new RelayPeerTransport(socket, bufferedInput, bufferedOutput);
    }

    @Override public InputStream input() { return input; }
    @Override public OutputStream output() { return output; }
    @Override public void setReadTimeout(int milliseconds) throws IOException {
        if (milliseconds < 0) throw new IllegalArgumentException("timeout must not be negative");
        socket.setSoTimeout(milliseconds);
    }
    @Override public String remoteAddress() { return remote; }
    @Override public void close() throws IOException { socket.close(); }
}

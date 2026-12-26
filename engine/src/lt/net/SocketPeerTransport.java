package lt.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Objects;

/** Existing TCP socket transport, retained as the default LAN implementation. */
public final class SocketPeerTransport implements PeerTransport {
    private final Socket socket;

    public SocketPeerTransport(Socket socket) {
        this.socket = Objects.requireNonNull(socket, "socket");
    }

    public Socket socket() { return socket; }

    @Override public InputStream input() throws IOException { return socket.getInputStream(); }
    @Override public OutputStream output() throws IOException { return socket.getOutputStream(); }
    @Override public void setReadTimeout(int milliseconds) throws IOException {
        if (milliseconds < 0) throw new IllegalArgumentException("timeout must not be negative");
        socket.setSoTimeout(milliseconds);
    }
    @Override public String remoteAddress() {
        return socket.getInetAddress() == null ? "unknown" : socket.getInetAddress().getHostAddress();
    }
    @Override public void close() throws IOException { socket.close(); }
}

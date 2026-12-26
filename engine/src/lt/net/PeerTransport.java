package lt.net;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * A bidirectional byte-stream transport used by the authenticated LTF2 session.
 *
 * Implementations must preserve byte order and provide reliable delivery. Packet
 * transports (for example raw UDP) must first provide a reliable stream adapter;
 * they must never be passed directly to SecureChannel.
 */
public interface PeerTransport extends Closeable {
    InputStream input() throws IOException;
    OutputStream output() throws IOException;

    /** Apply a read-idle timeout, in milliseconds. Zero means infinite. */
    void setReadTimeout(int milliseconds) throws IOException;

    /** Numeric remote address for diagnostics and rate limiting; never an identity. */
    String remoteAddress();

    @Override
    void close() throws IOException;
}

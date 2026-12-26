package lt.net;

import dev.onvoid.webrtc.client.DataChannel;
import dev.onvoid.webrtc.client.Message;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Adapts an already-negotiated ordered/reliable WebRTC DataChannel to LTF2's
 * reliable byte-stream contract. SCTP messages are deliberately small and are
 * reassembled into a bounded stream queue; LTF2 retains its normal encryption,
 * framing, identity handshake and transfer integrity checks.
 *
 * This class does not perform SDP/ICE negotiation. The caller must only create
 * it after an authenticated signaling exchange and an OPEN "kitsunelink-ltf2"
 * channel with ordered/reliable delivery.
 */
public final class WebRtcDataChannelPeerTransport implements PeerTransport {
    private static final int MESSAGE_BYTES = 16 * 1024;
    private static final int MAX_QUEUED_MESSAGES = 256; // 4 MiB bounded receive queue
    private static final byte[] EOF = new byte[0];

    private final DataChannel channel;
    private final ArrayBlockingQueue<byte[]> incoming = new ArrayBlockingQueue<>(MAX_QUEUED_MESSAGES);
    private final AtomicReference<IOException> failure = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final InputStream input = new ChannelInputStream();
    private final OutputStream output = new ChannelOutputStream();
    private volatile int readTimeoutMillis = 60_000;

    public WebRtcDataChannelPeerTransport(DataChannel channel) throws IOException {
        this.channel = Objects.requireNonNull(channel, "channel");
        if (!"kitsunelink-ltf2".equals(channel.label())) {
            throw new IOException("Unexpected WebRTC data channel label");
        }
        channel.onMessage(message -> receive(message));
        channel.onStateChange(state -> {
            String name = String.valueOf(state);
            if ("CLOSED".equals(name) || "CLOSING".equals(name)) {
                signalEnd(new IOException("WebRTC data channel closed"));
            }
        });
    }

    private void receive(Message message) {
        if (closed.get()) return;
        if (message.isText()) {
            fail(new IOException("Text message received on binary LTF2 channel"));
            return;
        }
        byte[] bytes = message.bytes();
        if (bytes.length == 0 || bytes.length > MESSAGE_BYTES || !incoming.offer(bytes)) {
            fail(new IOException("WebRTC receive queue overflow or invalid message size"));
        }
    }

    private void fail(IOException error) {
        failure.compareAndSet(null, error);
        signalEnd(error);
    }

    private void signalEnd(IOException error) {
        if (error != null) failure.compareAndSet(null, error);
        incoming.clear();
        incoming.offer(EOF);
    }

    @Override public InputStream input() { return input; }
    @Override public OutputStream output() { return output; }
    @Override public void setReadTimeout(int milliseconds) {
        if (milliseconds < 0) throw new IllegalArgumentException("timeout must not be negative");
        readTimeoutMillis = milliseconds;
    }
    @Override public String remoteAddress() { return "webrtc-data-channel"; }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        signalEnd(null);
        try { channel.close(); } catch (RuntimeException ignored) { }
    }

    private final class ChannelInputStream extends InputStream {
        private byte[] current;
        private int offset;

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] target, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, target.length);
            if (len == 0) return 0;
            while (current == null || offset >= current.length) {
                if (closed.get()) return -1;
                IOException error = failure.get();
                if (error != null && incoming.isEmpty()) throw error;
                try {
                    current = readTimeoutMillis == 0
                            ? incoming.take()
                            : incoming.poll(readTimeoutMillis, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while reading WebRTC data channel", interrupted);
                }
                if (current == null) throw new SocketTimeoutException("WebRTC data channel read timed out");
                offset = 0;
                if (current == EOF || current.length == 0) {
                    IOException terminal = failure.get();
                    if (terminal != null) throw terminal;
                    return -1;
                }
            }
            int count = Math.min(len, current.length - offset);
            System.arraycopy(current, offset, target, off, count);
            offset += count;
            return count;
        }

        @Override public void close() { WebRtcDataChannelPeerTransport.this.close(); }
    }

    private final class ChannelOutputStream extends OutputStream {
        @Override public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override public void write(byte[] source, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, source.length);
            if (closed.get()) throw new IOException("WebRTC data channel is closed");
            int cursor = off;
            int end = off + len;
            while (cursor < end) {
                int count = Math.min(MESSAGE_BYTES, end - cursor);
                byte[] message = Arrays.copyOfRange(source, cursor, cursor + count);
                try {
                    channel.send(message).get(30, TimeUnit.SECONDS);
                } catch (Exception sendFailure) {
                    throw new IOException("WebRTC data channel send failed", sendFailure);
                }
                cursor += count;
            }
        }

        @Override public void flush() throws IOException {
            if (closed.get()) throw new IOException("WebRTC data channel is closed");
        }

        @Override public void close() { WebRtcDataChannelPeerTransport.this.close(); }
    }
}

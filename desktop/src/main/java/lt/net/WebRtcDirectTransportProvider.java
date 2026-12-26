package lt.net;

import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.RTCSdpType;
import dev.onvoid.webrtc.client.AudioMode;
import dev.onvoid.webrtc.client.Gathering;
import dev.onvoid.webrtc.client.Negotiation;
import dev.onvoid.webrtc.client.Peer;
import dev.onvoid.webrtc.client.PeerOptions;
import dev.onvoid.webrtc.client.PeerState;
import dev.onvoid.webrtc.client.WebRtc;
import lt.Engine;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Desktop WebRTC provider; loaded by the core engine through ServiceLoader. */
public final class WebRtcDirectTransportProvider implements DirectTransportProvider {
    private static final int MAX_SDP_CHARS = 256 * 1024;

    @Override
    public Session answer(String authenticatedPeerId, String remoteOfferSdp,
                          Consumer<PeerTransport> incomingTransport) throws IOException {
        if (authenticatedPeerId == null || authenticatedPeerId.isBlank() ||
                remoteOfferSdp == null || remoteOfferSdp.isBlank() ||
                remoteOfferSdp.length() > MAX_SDP_CHARS) {
            throw new IOException("Invalid WebRTC offer or peer identity");
        }
        WebRtc runtime = null;
        try {
            runtime = WebRtc.builder()
                    .audio(AudioMode.HEADLESS)
                    .operationTimeout(Duration.ofSeconds(20))
                    .closeTimeout(Duration.ofSeconds(5))
                    .build();
            Peer peer = runtime.createPeer(PeerOptions.builder()
                    .name("kitsunelink-" + authenticatedPeerId.substring(0, Math.min(8, authenticatedPeerId.length())))
                    .negotiation(Negotiation.MANUAL)
                    .iceServer("stun:stun.l.google.com:19302")
                    .iceServer("stun:stun.cloudflare.com:3478")
                    .gatheringTimeout(Duration.ofSeconds(8))
                    .channelSendLimit(4L * 1024 * 1024)
                    .channelReceiveLimit(4L * 1024 * 1024)
                    .build());
            SessionImpl session = new SessionImpl(runtime, peer);
            peer.onError(error -> Engine.log("WebRTC direct peer error: " + error.getClass().getSimpleName()));
            peer.onStateChange(state -> {
                if (state == PeerState.CLOSED) {
                    CompletableFuture.runAsync(session::close);
                }
            });
            CompletableFuture.delayedExecutor(60, TimeUnit.SECONDS).execute(() -> {
                if (peer.state() != PeerState.CONNECTED) session.close();
            });
            peer.onChannel(channel -> {
                if (!"kitsunelink-ltf2".equals(channel.label())) {
                    channel.close();
                    return;
                }
                channel.onStateChange(state -> {
                    if (String.valueOf(state).equals("CLOSED")) {
                        CompletableFuture.runAsync(session::close);
                    }
                });
                try {
                    incomingTransport.accept(new WebRtcDataChannelPeerTransport(channel));
                } catch (IOException invalidChannel) {
                    Engine.log("Rejected WebRTC data channel: " + invalidChannel.getMessage());
                    channel.close();
                    CompletableFuture.runAsync(session::close);
                }
            });
            RTCSessionDescription answer = peer.negotiator()
                    .answer(new RTCSessionDescription(RTCSdpType.OFFER, remoteOfferSdp), Gathering.COMPLETE)
                    .get(25, TimeUnit.SECONDS);
            if (answer == null || answer.sdp == null || answer.sdp.isBlank() ||
                    answer.sdp.length() > MAX_SDP_CHARS) {
                session.close();
                throw new IOException("WebRTC did not produce a valid SDP answer");
            }
            session.answerSdp = answer.sdp;
            return session;
        } catch (Exception failure) {
            if (runtime != null) runtime.close();
            if (failure instanceof IOException io) throw io;
            throw new IOException("Could not negotiate direct WebRTC data channel", failure);
        }
    }

    private static final class SessionImpl implements Session {
        private final WebRtc runtime;
        private final Peer peer;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile String answerSdp;
        private volatile Runnable onClosed = () -> { };

        private SessionImpl(WebRtc runtime, Peer peer) {
            this.runtime = runtime;
            this.peer = peer;
        }

        @Override public String answerSdp() {
            String value = answerSdp;
            if (value == null) throw new IllegalStateException("WebRTC answer is not ready");
            return value;
        }

        @Override public synchronized String restart(String remoteOfferSdp) throws IOException {
            if (closed.get()) throw new IOException("Direct WebRTC session is closed");
            if (remoteOfferSdp == null || remoteOfferSdp.isBlank() || remoteOfferSdp.length() > MAX_SDP_CHARS)
                throw new IOException("Invalid ICE restart offer");
            try {
                RTCSessionDescription answer = peer.negotiator()
                        .answer(new RTCSessionDescription(RTCSdpType.OFFER, remoteOfferSdp), Gathering.COMPLETE)
                        .get(25, TimeUnit.SECONDS);
                if (answer == null || answer.sdp == null || answer.sdp.isBlank() ||
                        answer.sdp.length() > MAX_SDP_CHARS) {
                    throw new IOException("WebRTC did not produce an ICE restart answer");
                }
                return answer.sdp;
            } catch (IOException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IOException("Could not complete ICE restart", failure);
            }
        }

        @Override public void onClosed(Runnable callback) {
            onClosed = callback == null ? () -> { } : callback;
            if (closed.get()) onClosed.run();
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try { peer.close(); } catch (RuntimeException ignored) { }
            try { runtime.close(); } catch (RuntimeException ignored) { }
            try { onClosed.run(); } catch (RuntimeException ignored) { }
        }
    }
}

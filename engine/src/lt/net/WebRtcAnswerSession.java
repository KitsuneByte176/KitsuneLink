package lt.net;

import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.RTCSdpType;
import dev.onvoid.webrtc.client.AudioMode;
import dev.onvoid.webrtc.client.Gathering;
import dev.onvoid.webrtc.client.Negotiation;
import dev.onvoid.webrtc.client.Peer;
import dev.onvoid.webrtc.client.PeerOptions;
import dev.onvoid.webrtc.client.WebRtc;
import lt.Engine;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Answers one mobile-created WebRTC data-channel offer. Signaling is carried
 * only over the already authenticated and encrypted LTF2 control session.
 */
public final class WebRtcAnswerSession implements AutoCloseable {
    public static final String CHANNEL_LABEL = "kitsunelink-ltf2";
    public static final int MAX_SDP_CHARS = 256 * 1024;

    private final WebRtc runtime;
    private final Peer peer;

    private WebRtcAnswerSession(WebRtc runtime, Peer peer) {
        this.runtime = runtime;
        this.peer = peer;
    }

    public static WebRtcAnswerSession answer(Engine engine, String remoteOffer) throws IOException {
        if (remoteOffer == null || remoteOffer.isBlank() || remoteOffer.length() > MAX_SDP_CHARS) {
            throw new IOException("Invalid or oversized WebRTC offer");
        }
        WebRtc runtime = null;
        try {
            runtime = WebRtc.builder()
                    .audio(AudioMode.HEADLESS)
                    .operationTimeout(Duration.ofSeconds(20))
                    .closeTimeout(Duration.ofSeconds(5))
                    .build();
            Peer peer = runtime.createPeer(PeerOptions.builder()
                    .name("kitsunelink-direct")
                    .negotiation(Negotiation.MANUAL)
                    .iceServer("stun:stun.l.google.com:19302")
                    .gatheringTimeout(Duration.ofSeconds(8))
                    .channelSendLimit(4L * 1024 * 1024)
                    .channelReceiveLimit(4L * 1024 * 1024)
                    .build());
            WebRtcAnswerSession session = new WebRtcAnswerSession(runtime, peer);
            peer.onError(error -> Engine.log("WebRTC direct peer error: " + error.getClass().getSimpleName()));
            peer.onChannel(channel -> {
                if (!CHANNEL_LABEL.equals(channel.label())) {
                    channel.close();
                    return;
                }
                try {
                    engine.acceptWebRtcTransport(new WebRtcDataChannelPeerTransport(channel));
                } catch (IOException invalidChannel) {
                    Engine.log("Rejected WebRTC data channel: " + invalidChannel.getMessage());
                    channel.close();
                }
            });
            RTCSessionDescription answer = peer.negotiator()
                    .answer(new RTCSessionDescription(RTCSdpType.OFFER, remoteOffer), Gathering.COMPLETE)
                    .get(25, TimeUnit.SECONDS);
            if (answer == null || answer.sdp == null || answer.sdp.isBlank() ||
                    answer.sdp.length() > MAX_SDP_CHARS) {
                session.close();
                throw new IOException("WebRTC did not produce a valid answer");
            }
            return new WebRtcAnswerSession(runtime, peer);
        } catch (IOException failure) {
            if (runtime != null) runtime.close();
            throw failure;
        } catch (Exception failure) {
            if (runtime != null) runtime.close();
            throw new IOException("Could not negotiate direct WebRTC data channel", failure);
        }
    }

    public String answerSdp() {
        // The negotiator's answer is returned by answer(); see answerWithSdp below.
        throw new UnsupportedOperationException("Use answerWithSdp");
    }

    public static Answered answerWithSdp(Engine engine, String remoteOffer) throws IOException {
        if (remoteOffer == null || remoteOffer.isBlank() || remoteOffer.length() > MAX_SDP_CHARS) {
            throw new IOException("Invalid or oversized WebRTC offer");
        }
        WebRtc runtime = null;
        try {
            runtime = WebRtc.builder()
                    .audio(AudioMode.HEADLESS)
                    .operationTimeout(Duration.ofSeconds(20))
                    .closeTimeout(Duration.ofSeconds(5))
                    .build();
            Peer peer = runtime.createPeer(PeerOptions.builder()
                    .name("kitsunelink-direct")
                    .negotiation(Negotiation.MANUAL)
                    .iceServer("stun:stun.l.google.com:19302")
                    .gatheringTimeout(Duration.ofSeconds(8))
                    .channelSendLimit(4L * 1024 * 1024)
                    .channelReceiveLimit(4L * 1024 * 1024)
                    .build());
            WebRtcAnswerSession session = new WebRtcAnswerSession(runtime, peer);
            peer.onError(error -> Engine.log("WebRTC direct peer error: " + error.getClass().getSimpleName()));
            peer.onChannel(channel -> {
                if (!CHANNEL_LABEL.equals(channel.label())) {
                    channel.close();
                    return;
                }
                try {
                    engine.acceptWebRtcTransport(new WebRtcDataChannelPeerTransport(channel));
                } catch (IOException invalidChannel) {
                    Engine.log("Rejected WebRTC data channel: " + invalidChannel.getMessage());
                    channel.close();
                }
            });
            RTCSessionDescription answer = peer.negotiator()
                    .answer(new RTCSessionDescription(RTCSdpType.OFFER, remoteOffer), Gathering.COMPLETE)
                    .get(25, TimeUnit.SECONDS);
            if (answer == null || answer.sdp == null || answer.sdp.isBlank() ||
                    answer.sdp.length() > MAX_SDP_CHARS) {
                session.close();
                throw new IOException("WebRTC did not produce a valid answer");
            }
            return new Answered(session, answer.sdp);
        } catch (Exception failure) {
            if (runtime != null) runtime.close();
            if (failure instanceof IOException io) throw io;
            throw new IOException("Could not negotiate direct WebRTC data channel", failure);
        }
    }

    public record Answered(WebRtcAnswerSession session, String sdp) { }

    @Override public void close() {
        try { peer.close(); } catch (RuntimeException ignored) { }
        try { runtime.close(); } catch (RuntimeException ignored) { }
    }
}

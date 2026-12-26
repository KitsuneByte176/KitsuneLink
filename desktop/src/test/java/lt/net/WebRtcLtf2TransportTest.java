package lt.net;

import dev.onvoid.webrtc.client.AudioMode;
import dev.onvoid.webrtc.client.DataChannel;
import dev.onvoid.webrtc.client.Peer;
import dev.onvoid.webrtc.client.PeerOptions;
import dev.onvoid.webrtc.client.Signaling;
import dev.onvoid.webrtc.client.SignalingPair;
import dev.onvoid.webrtc.client.WebRtc;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class WebRtcLtf2TransportTest {
    @Test
    void authenticatedLtf2FramesSurviveReliableOrderedWebRtcDataChannel() throws Exception {
        try (WebRtc runtime = WebRtc.builder().audio(AudioMode.HEADLESS).build()) {
            SignalingPair signaling = Signaling.loopback();
            Peer phone = runtime.createPeer(PeerOptions.builder()
                    .name("phone-test")
                    .signaling(signaling.first())
                    .build());
            Peer desktop = runtime.createPeer(PeerOptions.builder()
                    .name("desktop-test")
                    .polite(true)
                    .signaling(signaling.second())
                    .build());

            CompletableFuture<DataChannel> incoming = new CompletableFuture<>();
            desktop.onChannel(channel -> {
                if ("kitsunelink-ltf2".equals(channel.label())) incoming.complete(channel);
            });
            DataChannel outgoing = phone.createChannel("kitsunelink-ltf2");
            outgoing.whenOpen().get(15, TimeUnit.SECONDS);
            DataChannel accepted = incoming.get(15, TimeUnit.SECONDS);

            PeerTransport phoneTransport = new WebRtcDataChannelPeerTransport(outgoing);
            PeerTransport desktopTransport = new WebRtcDataChannelPeerTransport(accepted);
            KeyPairGenerator keys = KeyPairGenerator.getInstance("Ed25519");
            SecureChannel.Identity phoneIdentity = new SecureChannel.Identity(
                    "phone-webrtc-test", "Phone test", keys.generateKeyPair());
            SecureChannel.Identity desktopIdentity = new SecureChannel.Identity(
                    "desktop-webrtc-test", "Desktop test", keys.generateKeyPair());

            CompletableFuture<SecureChannel> desktopHandshake = CompletableFuture.supplyAsync(() -> {
                try {
                    return SecureChannel.server(desktopTransport, desktopIdentity, "1234567890", true);
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            });
            SecureChannel phoneSession = SecureChannel.client(
                    phoneTransport, phoneIdentity, "1234567890", true, "desktop-webrtc-test");
            SecureChannel desktopSession = desktopHandshake.get(15, TimeUnit.SECONDS);
            try {
                phoneSession.sendJson(Map.<String, Object>of("op", "webrtc.loopback", "ok", true));
                Map<String, Object> request = desktopSession.recvJson();
                assertEquals("webrtc.loopback", request.get("op"));
                assertEquals(Boolean.TRUE, request.get("ok"));

                byte[] payload = new byte[700 * 1024];
                for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31);
                phoneSession.send(SecureChannel.T_DATA, payload, 0, payload.length);
                SecureChannel.Frame received = desktopSession.recv();
                assertEquals(SecureChannel.T_DATA, received.type());
                assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(payload),
                        MessageDigest.getInstance("SHA-256").digest(received.body()));
                assertTrue(Arrays.equals(payload, received.body()));
            } finally {
                phoneSession.close();
                desktopSession.close();
                phone.close();
                desktop.close();
            }
        }
    }
}

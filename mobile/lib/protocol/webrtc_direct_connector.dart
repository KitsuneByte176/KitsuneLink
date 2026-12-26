import 'dart:async';

import 'package:flutter_webrtc/flutter_webrtc.dart';

import '../security/secure_identity_store.dart';
import 'ltf2_client.dart';
import 'signed_peer_announcement.dart';
import 'webrtc_data_channel_transport.dart';

/// Negotiates a direct ordered/reliable WebRTC DataChannel over an already
/// authenticated LTF2 control session, then runs a fresh LTF2 handshake over
/// that channel. Returns null when ICE cannot establish a direct path; the
/// caller may then continue using the authenticated TCP/TLS-relay session.
/// Once the data channel opens, authentication failures are surfaced and are
/// never downgraded to the control connection.
abstract final class WebRtcDirectConnector {
  static const _channelLabel = 'kitsunelink-ltf2';
  static const _maxSdpChars = 256 * 1024;

  static Future<Ltf2Session?> tryConnect({
    required Ltf2Session signalingSession,
    required String pairingCode,
    required MobileIdentity identity,
    required SecureIdentityStore identityStore,
    required FirstContactApproval approveFirstContact,
    required SignedPeerAnnouncement announcement,
    required String expectedPeerId,
    void Function(String status)? onStatus,
  }) async {
    RTCPeerConnection? peer;
    RTCDataChannel? channel;
    WebRtcDataChannelLtf2Transport? transport;
    var channelOpened = false;
    try {
      peer = await createPeerConnection({
        'sdpSemantics': 'unified-plan',
        'iceServers': [
          {'urls': 'stun:stun.l.google.com:19302'},
        ],
      });
      channel = await peer.createDataChannel(
        _channelLabel,
        RTCDataChannelInit()..ordered = true,
      );
      final opened = Completer<void>();
      channel.onDataChannelState = (state) {
        if (state == RTCDataChannelState.RTCDataChannelOpen && !opened.isCompleted) {
          opened.complete();
        } else if (state == RTCDataChannelState.RTCDataChannelClosed &&
            !opened.isCompleted) {
          opened.completeError(StateError('WebRTC data channel closed before opening'));
        };
      };
      if (channel.state == RTCDataChannelState.RTCDataChannelOpen) {
        opened.complete();
      }

      onStatus?.call('Negotiating a direct WebRTC route…');
      final offer = await peer.createOffer();
      await peer.setLocalDescription(offer);
      final gathering = Completer<void>();
      peer.onIceGatheringState = (state) {
        if (state == RTCIceGatheringState.RTCIceGatheringStateComplete &&
            !gathering.isCompleted) {
          gathering.complete();
        }
      };
      if (peer.iceGatheringState == RTCIceGatheringState.RTCIceGatheringStateComplete) {
        gathering.complete();
      } else {
        await gathering.future.timeout(const Duration(seconds: 9));
      }
      final localDescription = await peer.getLocalDescription();
      final localSdp = localDescription?.sdp;
      if (localSdp == null || localSdp.isEmpty || localSdp.length > _maxSdpChars) {
        throw const FormatException('Invalid or oversized local WebRTC offer');
      }

      onStatus?.call('Exchanging encrypted WebRTC connection details…');
      final response = await signalingSession.request({
        'op': 'network.webrtc.offer',
        'sdp': localSdp,
      });
      if (response['ok'] != true ||
          response['op'] != 'network.webrtc.answer' ||
          response['sdp'] is! String ||
          (response['sdp'] as String).isEmpty ||
          (response['sdp'] as String).length > _maxSdpChars) {
        throw const FormatException('Desktop did not return a valid WebRTC answer');
      }
      await peer.setRemoteDescription(
        RTCSessionDescription(response['sdp'] as String, 'answer'),
      );

      onStatus?.call('Checking direct ICE path…');
      await opened.future.timeout(const Duration(seconds: 18));
      channelOpened = true;
      transport = WebRtcDataChannelLtf2Transport(
        channel,
        onClose: () async {
          await peer?.close();
          await peer?.dispose();
        },
      );

      onStatus?.call('Direct path established; authenticating the direct LTF2 channel…');
      // The first control session may have consumed a one-time pairing code
      // and saved the permanent credential in OS secure storage.
      final directPairingCode =
          await identityStore.readPeerCode(expectedPeerId) ?? pairingCode;
      final directSession = await Ltf2Client.connectOverTransport(
        transport: transport,
        pairingCode: directPairingCode,
        identity: identity,
        identityStore: identityStore,
        approveFirstContact: approveFirstContact,
        expectedPeerId: expectedPeerId,
        expectedPeerSigningKey: announcement.signingPublicKey,
      );
      await signalingSession.close();
      onStatus?.call('Direct WebRTC file-transfer path ready.');
      return directSession;
    } catch (error) {
      if (channelOpened) {
        transport?.abort();
        rethrow;
      }
      try { await peer?.close(); } catch (_) { }
      try { await peer?.dispose(); } catch (_) { }
      onStatus?.call('Direct WebRTC path unavailable; keeping TCP/relay connection.');
      return null;
    }
  }
}

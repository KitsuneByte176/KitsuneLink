import 'dart:async';

import 'package:flutter_webrtc/flutter_webrtc.dart';

import '../security/secure_identity_store.dart';
import 'ltf2_client.dart';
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
    required List<int> expectedPeerSigningKey,
    required String expectedPeerId,
    void Function(String status)? onStatus,
  }) async {
    RTCPeerConnection? peer;
    WebRtcDataChannelLtf2Transport? transport;
    Timer? keepaliveTimer;
    var channelOpened = false;
    try {
      final connection = await createPeerConnection({
        'sdpSemantics': 'unified-plan',
        'iceServers': [
          {'urls': 'stun:stun.l.google.com:19302'},
          {'urls': 'stun:stun.cloudflare.com:3478'},
        ],
      });
      peer = connection;
      final dataChannel = await connection.createDataChannel(
        _channelLabel,
        RTCDataChannelInit()..ordered = true,
      );
      final opened = Completer<void>();
      dataChannel.onDataChannelState = (state) {
        if (state == RTCDataChannelState.RTCDataChannelOpen && !opened.isCompleted) {
          opened.complete();
        } else if (state == RTCDataChannelState.RTCDataChannelClosed &&
            !opened.isCompleted) {
          opened.completeError(StateError('WebRTC data channel closed before opening'));
        }
      };
      if (dataChannel.state == RTCDataChannelState.RTCDataChannelOpen) {
        opened.complete();
      }

      onStatus?.call('Negotiating a direct WebRTC route…');
      final offer = await connection.createOffer();
      await connection.setLocalDescription(offer);
      final gathering = Completer<void>();
      connection.onIceGatheringState = (state) {
        if (state == RTCIceGatheringState.RTCIceGatheringStateComplete &&
            !gathering.isCompleted) {
          gathering.complete();
        }
      };
      if (connection.iceGatheringState == RTCIceGatheringState.RTCIceGatheringStateComplete) {
        gathering.complete();
      } else {
        await gathering.future.timeout(const Duration(seconds: 9));
      }
      final localDescription = await connection.getLocalDescription();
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
      await connection.setRemoteDescription(
        RTCSessionDescription(response['sdp'] as String, 'answer'),
      );

      onStatus?.call('Checking direct ICE path…');
      await opened.future.timeout(const Duration(seconds: 18));
      channelOpened = true;
      transport = WebRtcDataChannelLtf2Transport(
        dataChannel,
        onClose: () async {
          await connection.close();
          await connection.dispose();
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
        expectedPeerSigningKey: expectedPeerSigningKey,
      );
      directSession.attachFallback(signalingSession);
      var signalingTail = Future<void>.value();
      Future<Map<String, dynamic>> serializedSignalRequest(
        Map<String, Object?> request,
      ) {
        final result = Completer<Map<String, dynamic>>();
        signalingTail = signalingTail.then((_) async {
          try {
            result.complete(await signalingSession.request(request));
          } catch (error, stack) {
            result.completeError(error, stack);
          }
        });
        return result.future;
      }

      var restartInProgress = false;
      var signalingClosing = false;
      Future<void> restartIce() async {
        if (signalingClosing || restartInProgress) return;
        restartInProgress = true;
        try {
          onStatus?.call('Network changed; rebuilding the direct ICE path…');
          await connection.restartIce();
          final restartOffer = await connection.createOffer();
          await connection.setLocalDescription(restartOffer);
          await _waitForIceGathering(connection);
          final restartSdp = (await connection.getLocalDescription())?.sdp;
          if (restartSdp == null || restartSdp.isEmpty || restartSdp.length > _maxSdpChars) {
            throw const FormatException('Invalid ICE restart offer');
          }
          final restartResponse = await serializedSignalRequest({
            'op': 'network.webrtc.restart',
            'sdp': restartSdp,
          });
          if (restartResponse['ok'] != true ||
              restartResponse['op'] != 'network.webrtc.restart.answer' ||
              restartResponse['sdp'] is! String) {
            throw const FormatException('Desktop rejected the ICE restart');
          }
          await connection.setRemoteDescription(
            RTCSessionDescription(restartResponse['sdp'] as String, 'answer'),
          );
          onStatus?.call('Direct WebRTC path recovered.');
        } catch (_) {
          onStatus?.call('Direct WebRTC recovery failed; the current transfer may need to resume.');
        } finally {
          restartInProgress = false;
        }
      }

      connection.onIceConnectionState = (state) {
        if (state == RTCIceConnectionState.RTCIceConnectionStateDisconnected ||
            state == RTCIceConnectionState.RTCIceConnectionStateFailed) {
          unawaited(restartIce());
        }
      };
      keepaliveTimer = Timer.periodic(const Duration(seconds: 25), (_) async {
        try {
          await serializedSignalRequest({'op': 'network.webrtc.keepalive'});
        } catch (_) {
          keepaliveTimer?.cancel();
        }
      });
      directSession.addCloseCallback(() async {
        signalingClosing = true;
        keepaliveTimer?.cancel();
        // Do not let a keepalive read race with the first fallback transfer request.
        await signalingTail;
      });
      onStatus?.call('Direct WebRTC file-transfer path ready.');
      return directSession;
    } on Ltf2TransportException {
      if (channelOpened) {
        // The original LTF2 control session is already authenticated. A
        // transient failure while opening the secondary direct session is a
        // transport failure, so keep the control path for the transfer.
        transport?.abort();
        onStatus?.call('Direct WebRTC channel dropped during setup; keeping the authenticated TCP/relay path.');
        return null;
      }
      // Before the data channel opens, this error can only be from the
      // authenticated signaling/control path itself. It is not a usable
      // fallback, so surface the failure rather than returning a dead session.
      try { await peer?.close(); } catch (_) { }
      try { await peer?.dispose(); } catch (_) { }
      rethrow;
    } catch (error) {
      if (channelOpened) {
        transport?.abort();
        await signalingSession.close();
        rethrow;
      }
      try { await peer?.close(); } catch (_) { }
      try { await peer?.dispose(); } catch (_) { }
      onStatus?.call('Direct WebRTC path unavailable; keeping TCP/relay connection.');
      return null;
    }
  }

  static Future<void> _waitForIceGathering(RTCPeerConnection peer) async {
    if (peer.iceGatheringState ==
        RTCIceGatheringState.RTCIceGatheringStateComplete) return;
    final gathered = Completer<void>();
    peer.onIceGatheringState = (state) {
      if (state == RTCIceGatheringState.RTCIceGatheringStateComplete &&
          !gathered.isCompleted) {
        gathered.complete();
      }
    };
    if (peer.iceGatheringState ==
        RTCIceGatheringState.RTCIceGatheringStateComplete) {
      gathered.complete();
    }
    await gathered.future.timeout(const Duration(seconds: 9));
  }
}

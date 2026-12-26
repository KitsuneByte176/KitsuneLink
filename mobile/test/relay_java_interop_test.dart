import 'dart:io';
import 'dart:typed_data';

import 'package:file_picker/file_picker.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_client.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_transfer_sender.dart';
import 'package:kitsunelink_mobile/protocol/network_invitation.dart';
import 'package:kitsunelink_mobile/protocol/rendezvous_client.dart';
import 'package:kitsunelink_mobile/protocol/signed_peer_announcement.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

void main() {
  final enabled = Platform.environment['KITSUNELINK_RELAY_INTEROP'] == '1';

  test(
    'real Java RelayServer + Java SecureChannel receive a Flutter file',
    () async {
      final code = Platform.environment['KITSUNELINK_PAIRING_CODE']!;
      final certPath = Platform.environment['KITSUNELINK_RELAY_CERT']!;
      final invitationText = await File(
        Platform.environment['KITSUNELINK_INVITATION_FILE']!,
      ).readAsString();
      final invitation = NetworkInvitation.parse(invitationText);
      expect(invitation.token, _decodeHex(Platform.environment['KITSUNELINK_RELAY_TOKEN']!));
      final context = SecurityContext(withTrustedRoots: false)
        ..setTrustedCertificates(certPath);
      final announcements = await RendezvousClient.fetchVerified(
        host: invitation.rendezvousHost,
        port: invitation.rendezvousPort,
        invitationToken: invitation.token,
        expectedPeerId: invitation.peerId,
        pinnedSigningPublicKey: invitation.signingPublicKey,
        nowEpochMillis: DateTime.now().millisecondsSinceEpoch,
        replayGuard: AnnouncementReplayGuard(),
        securityContext: context,
      );
      expect(announcements, hasLength(1));
      final identity = MobileIdentity(
        deviceId: '0123456789abcdef0123456789abcdef',
        signingSeed: List<int>.generate(32, (i) => i + 1),
      );
      final store = SecureIdentityStore(_MemorySecretStore());
      final temp = await Directory.systemTemp.createTemp('kitsunelink-java-relay-interop-');
      Ltf2Session? session;
      try {
        final routeStatuses = <String>[];
        session = await Ltf2Client.connectDirectFirst(
          announcement: announcements.single,
          expectedPeerId: invitation.peerId,
          pairingCode: code,
          identity: identity,
          identityStore: store,
          approveFirstContact: ({
            required peerId,
            required peerName,
            required fingerprint,
          }) async => true,
          relayHost: invitation.relayHost,
          relayPort: invitation.relayPort,
          relayRoomToken: invitation.token,
          relaySecurityContext: context,
          onStatus: routeStatuses.add,
        );
        final file = File('${temp.path}/java-relay-interop.bin');
        final bytes = Uint8List.fromList(
          List<int>.generate(700000, (i) => (i * 31 + 17) & 255),
        );
        await file.writeAsBytes(bytes, flush: true);
        await Ltf2TransferSender.sendFiles(
          session: session,
          selected: [
            PlatformFile(name: 'java-relay-interop.bin', size: bytes.length, path: file.path),
          ],
          onProgress: (_, __) {},
        );
        expect(routeStatuses.any((status) => status.contains('trying the encrypted relay')), isTrue);
        stdout.writeln('FLUTTER_INTEROP_OK');
      } finally {
        await session?.close();
        await temp.delete(recursive: true);
      }
    },
    skip: !enabled,
    timeout: const Timeout(Duration(seconds: 90)),
  );
}

List<int> _decodeHex(String value) {
  if (value.length != 64 || !RegExp(r'^[0-9a-fA-F]{64}$').hasMatch(value)) {
    throw const FormatException('Relay test token must be 32 bytes of hex');
  }
  return List<int>.generate(
    32,
    (i) => int.parse(value.substring(i * 2, i * 2 + 2), radix: 16),
  );
}

class _MemorySecretStore implements SecretStore {
  final Map<String, String> _values = {};
  @override
  Future<String?> read(String key) async => _values[key];
  @override
  Future<void> write(String key, String value) async {
    _values[key] = value;
  }
  @override
  Future<void> delete(String key) async {
    _values.remove(key);
  }
}

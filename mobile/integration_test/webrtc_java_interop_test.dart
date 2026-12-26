import 'dart:io';
import 'dart:typed_data';

import 'package:file_picker/file_picker.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_client.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_transfer_sender.dart';
import 'package:kitsunelink_mobile/protocol/webrtc_direct_connector.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

void main() {
  IntegrationTestWidgetsFlutterBinding.ensureInitialized();

  testWidgets(
    'Flutter WebRTC DataChannel carries an authenticated LTF2 file to Java desktop',
    (tester) async {
      final port = int.parse(Platform.environment['KITSUNELINK_WEBRTC_PORT']!);
      final pairingCode = Platform.environment['KITSUNELINK_PAIRING_CODE']!;
      final publicKeyPath = Platform.environment['KITSUNELINK_WEBRTC_KEY_FILE']!;
      final expectedPeerSigningKey = await File(publicKeyPath).readAsBytes();
      final identity = MobileIdentity(
        deviceId: '0123456789abcdef0123456789abcdef',
        signingSeed: List<int>.generate(32, (i) => i + 1),
      );
      final identityStore = SecureIdentityStore(_MemorySecretStore());
      Ltf2Session? session;
      Ltf2Session? signalingSession;
      final statuses = <String>[];
      final temp = await Directory.systemTemp.createTemp('kitsunelink-webrtc-interop-');
      try {
        final controlSession = await Ltf2Client.connect(
          host: '127.0.0.1',
          port: port,
          pairingCode: pairingCode,
          identity: identity,
          identityStore: identityStore,
          expectedPeerId: 'desktop-webrtc-ci',
          approveFirstContact: ({
            required peerId,
            required peerName,
            required fingerprint,
          }) async => true,
        );
        signalingSession = controlSession;
        final directSession = await WebRtcDirectConnector.tryConnect(
          signalingSession: controlSession,
          pairingCode: pairingCode,
          identity: identity,
          identityStore: identityStore,
          approveFirstContact: ({
            required peerId,
            required peerName,
            required fingerprint,
          }) async => true,
          expectedPeerId: 'desktop-webrtc-ci',
          expectedPeerSigningKey: expectedPeerSigningKey,
          onStatus: statuses.add,
        );
        expect(
          directSession,
          isNotNull,
          reason: 'WebRTC did not establish a direct LTF2 data channel: $statuses',
        );
        session = directSession;

        final file = File('${temp.path}/flutter-webrtc-direct.bin');
        final bytes = Uint8List.fromList(
          List<int>.generate(700000, (i) => (i * 31 + 17) & 255),
        );
        await file.writeAsBytes(bytes, flush: true);
        await Ltf2TransferSender.sendFiles(
          session: session!,
          selected: [
            PlatformFile(
              name: 'flutter-webrtc-direct.bin',
              size: bytes.length,
              path: file.path,
            ),
          ],
          onProgress: (_, __) {},
        );
        expect(
          statuses.any((status) => status.contains('Direct WebRTC file-transfer path ready')),
          isTrue,
        );
      } finally {
        await session?.close();
        await signalingSession?.close();
        await temp.delete(recursive: true);
      }
    },
    timeout: const Timeout(Duration(seconds: 120)),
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

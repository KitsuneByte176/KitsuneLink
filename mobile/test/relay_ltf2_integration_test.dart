import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:file_picker/file_picker.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/ltf2.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_client.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_crypto.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_transfer_sender.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_wire.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

void main() {
  test('Flutter sends a real file over a TLS relay byte stream and encrypted LTF2 session', () async {
    final cert = await File('test/fixtures/relay-test-cert.pem').readAsBytes();
    final key = await File('test/fixtures/relay-test-key.pem').readAsBytes();
    final serverContext = SecurityContext(withTrustedRoots: false)
      ..useCertificateChainBytes(cert)
      ..usePrivateKeyBytes(key);
    final clientContext = SecurityContext(withTrustedRoots: false)
      ..setTrustedCertificatesBytes(cert);
    final listener = await SecureServerSocket.bind(
      InternetAddress.loopbackIPv4, 0, serverContext,
    );
    final serverDone = Completer<void>();
    final serverIdentitySeed = List<int>.generate(32, (i) => 100 + i);
    listener.listen((socket) {
      _serveDesktopPeer(socket, serverIdentitySeed).then((_) {
        if (!serverDone.isCompleted) serverDone.complete();
      }, onError: (Object error, StackTrace stack) {
        if (!serverDone.isCompleted) serverDone.completeError(error, stack);
      });
    });

    final mobileIdentity = MobileIdentity(
      deviceId: '0123456789abcdef0123456789abcdef',
      signingSeed: List<int>.generate(32, (i) => i + 1),
    );
    final store = SecureIdentityStore(_MemorySecretStore());
    Ltf2Session? session;
    final temp = await Directory.systemTemp.createTemp('kitsunelink-relay-test-');
    try {
      session = await Ltf2Client.connectRelay(
        relayHost: '127.0.0.1',
        relayPort: listener.port,
        roomToken: List<int>.generate(32, (i) => i),
        securityContext: clientContext,
        pairingCode: 'ABCDE12345',
        identity: mobileIdentity,
        identityStore: store,
        approveFirstContact: ({required peerId, required peerName, required fingerprint}) async => true,
        expectedPeerId: 'desktop-test-identity',
      );
      final file = File('${temp.path}/payload.bin');
      final payload = Uint8List.fromList(List<int>.generate(700000, (i) => (i * 31) & 255));
      await file.writeAsBytes(payload, flush: true);
      await Ltf2TransferSender.sendFiles(
        session: session,
        selected: [PlatformFile(name: 'payload.bin', size: payload.length, path: file.path)],
        onProgress: (_, __) {},
      );
      await serverDone.future.timeout(const Duration(seconds: 15));
    } finally {
      await session?.close();
      await listener.close();
      await temp.delete(recursive: true);
    }
  });
}

Future<void> _serveDesktopPeer(SecureSocket socket, List<int> signingSeed) async {
  final reader = _TestReader(socket);
  try {
    final relayHello = await reader.readExact(37);
    if (ascii.decode(relayHello.sublist(0, 4)) != 'KLR1' ||
        relayHello[4] != 0 ||
        relayHello.sublist(5).length != 32) {
      throw StateError('invalid relay room join');
    }
    socket.add([0]); // The test relay pairs the mobile with this desktop peer.
    await socket.flush();

    final clientHelloBytes = await reader.readRaw(4096);
    final clientHello = Ltf2Wire.parseHello(clientHelloBytes);
    final serverEphemeral = await Ltf2Crypto.createEphemeralX25519();
    final serverSigningPair = await Ltf2Crypto.signingKeyPairFromSeed(signingSeed);
    final serverSigningPublic = await Ltf2Crypto.ed25519PublicKey(serverSigningPair);
    final random = Random.secure();
    final serverHelloBytes = Ltf2Wire.encodeHello(Ltf2Hello(
      id: 'desktop-test-identity',
      name: 'Test desktop',
      nonce: List<int>.generate(16, (_) => random.nextInt(256)),
      ephemeralPublicKey: Ltf2Crypto.x25519X509(
        await Ltf2Crypto.x25519PublicKey(serverEphemeral),
      ),
      encryption: true,
      signingPublicKey: serverSigningPublic,
    ));
    socket.add(Ltf2Wire.encodeRawMessage(serverHelloBytes));
    await socket.flush();

    final clientProof = await reader.readRaw(64);
    final clientSignature = await reader.readRaw(64);
    final transcriptHash = sha256.convert([...clientHelloBytes, ...serverHelloBytes]).bytes;
    final codeKey = await Ltf2Crypto.deriveCodeKey('ABCDE12345');
    final expectedClientProof = await Ltf2Crypto.pairingProof(
      codeKey: codeKey, role: 'C', transcriptHash: transcriptHash,
    );
    if (!_same(clientProof, expectedClientProof)) {
      throw StateError('client pairing proof did not match');
    }
    if (!await Ltf2Crypto.verifyTranscript(
      encodedPublicKey: clientHello.signingPublicKey,
      transcript: transcriptHash,
      signature: clientSignature,
    )) {
      throw StateError('client signing key proof did not match');
    }
    final serverProof = await Ltf2Crypto.pairingProof(
      codeKey: codeKey, role: 'S', transcriptHash: transcriptHash,
    );
    final serverSignature = await Ltf2Crypto.signTranscript(
      seed: signingSeed, transcript: transcriptHash,
    );
    socket.add(Ltf2Wire.encodeRawMessage(serverProof));
    socket.add(Ltf2Wire.encodeRawMessage(serverSignature));
    await socket.flush();

    final shared = await Ltf2Crypto.x25519SharedSecret(
      localKeyPair: serverEphemeral,
      remoteRawPublicKey: Ltf2Crypto.x25519RawFromX509(clientHello.ephemeralPublicKey),
    );
    final receiveKey = await Ltf2Crypto.deriveDirectionKey(
      codeKey: codeKey, sharedSecret: shared, transcriptHash: transcriptHash, direction: 'c2s',
    );
    final sendKey = await Ltf2Crypto.deriveDirectionKey(
      codeKey: codeKey, sharedSecret: shared, transcriptHash: transcriptHash, direction: 's2c',
    );
    var receiveCounter = 0;
    var sendCounter = 0;

    final confirmation = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final confirmationJson = jsonDecode(utf8.decode(confirmation.body)) as Map<String, dynamic>;
    if (confirmation.type != Ltf2.jsonFrameType || confirmationJson['op'] != 'pairing.confirm') {
      throw StateError('missing pairing confirmation');
    }
    await _sendEncryptedFrame(socket, sendKey, sendCounter++, Ltf2.jsonFrameType, utf8.encode(jsonEncode({'ok': true})));

    final offerFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final offer = jsonDecode(utf8.decode(offerFrame.body)) as Map<String, dynamic>;
    if (offer['op'] != 'offer' || offer['count'] != 1) throw StateError('invalid file offer');
    await _sendEncryptedFrame(socket, sendKey, sendCounter++, Ltf2.jsonFrameType,
        utf8.encode(jsonEncode({'ok': true, 'accept': true, 'resume': false})));

    final metadataFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final metadata = jsonDecode(utf8.decode(metadataFrame.body)) as Map<String, dynamic>;
    if (metadata['t'] != 'file' || metadata['path'] != 'payload.bin') {
      throw StateError('invalid file metadata');
    }
    final expectedSize = metadata['size'] as int;
    final chunks = BytesBuilder(copy: false);
    var received = 0;
    while (received < expectedSize) {
      final frame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
      if (frame.type != Ltf2.dataFrameType) throw StateError('expected encrypted file data');
      chunks.add(frame.body);
      received += frame.body.length;
    }
    final bytes = chunks.takeBytes();
    if (bytes.length != expectedSize || sha256.convert(bytes).toString() != metadata['sha256']) {
      throw StateError('received file SHA-256 did not match');
    }
    final endFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final end = jsonDecode(utf8.decode(endFrame.body)) as Map<String, dynamic>;
    if (end['t'] != 'end' || end['sha256'] != metadata['sha256']) {
      throw StateError('file end marker did not match');
    }
    final doneFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final done = jsonDecode(utf8.decode(doneFrame.body)) as Map<String, dynamic>;
    if (done['t'] != 'done') throw StateError('missing transfer completion marker');
    await _sendEncryptedFrame(socket, sendKey, sendCounter++, Ltf2.jsonFrameType,
        utf8.encode(jsonEncode({'ok': true})));
  } finally {
    await reader.close();
    await socket.close();
  }
}

Future<_TestFrame> _readEncryptedFrame(_TestReader reader, List<int> key, int counter) async {
  final lengthBytes = await reader.readExact(4);
  final length = ByteData.sublistView(Uint8List.fromList(lengthBytes)).getUint32(0, Endian.big);
  if (length < 17 || length > Ltf2.maxFrameBytes + 64) throw FormatException('invalid encrypted frame length');
  final ciphertext = await reader.readExact(length);
  final plaintext = await Ltf2Crypto.decryptFrame(key: key, counter: counter, ciphertextAndTag: ciphertext);
  return _TestFrame(plaintext.first, Uint8List.fromList(plaintext.sublist(1)));
}

Future<void> _sendEncryptedFrame(
  SecureSocket socket, List<int> key, int counter, int type, List<int> body,
) async {
  final plaintext = Uint8List(body.length + 1)..[0] = type;
  plaintext.setRange(1, plaintext.length, body);
  final encrypted = await Ltf2Crypto.encryptFrame(key: key, counter: counter, plaintext: plaintext);
  final packet = Uint8List(4 + encrypted.length);
  ByteData.sublistView(packet).setUint32(0, encrypted.length, Endian.big);
  packet.setRange(4, packet.length, encrypted);
  socket.add(packet);
  await socket.flush();
}

bool _same(List<int> a, List<int> b) {
  if (a.length != b.length) return false;
  var difference = 0;
  for (var i = 0; i < a.length; i++) difference |= a[i] ^ b[i];
  return difference == 0;
}

class _TestFrame {
  const _TestFrame(this.type, this.body);
  final int type;
  final Uint8List body;
}

class _TestReader {
  _TestReader(Stream<List<int>> input) : _iterator = StreamIterator<List<int>>(input);
  final StreamIterator<List<int>> _iterator;
  final List<int> _buffer = [];
  bool _done = false;

  Future<List<int>> readExact(int count) async {
    while (_buffer.length < count && !_done) {
      _done = !await _iterator.moveNext().timeout(const Duration(seconds: 20));
      if (!_done) _buffer.addAll(_iterator.current);
    }
    if (_buffer.length < count) throw const SocketException('unexpected test socket EOF');
    final result = _buffer.sublist(0, count);
    _buffer.removeRange(0, count);
    return result;
  }

  Future<List<int>> readRaw(int max) async {
    final header = await readExact(4);
    final length = ByteData.sublistView(Uint8List.fromList(header)).getUint32(0, Endian.big);
    if (length > max) throw FormatException('oversized test handshake message');
    return readExact(length);
  }

  Future<void> close() => _iterator.cancel();
}

class _MemorySecretStore implements SecretStore {
  final Map<String, String> _values = {};
  @override Future<String?> read(String key) async => _values[key];
  @override Future<void> write(String key, String value) async => _values[key] = value;
  @override Future<void> delete(String key) async => _values.remove(key);
}

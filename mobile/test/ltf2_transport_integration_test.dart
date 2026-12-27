import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';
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
  test('mobile LTF2 sender transfers a real file over the transport abstraction', () async {
    final pair = _MemoryTransport.pair();
    final mobileIdentity = MobileIdentity(
      deviceId: '0123456789abcdef0123456789abcdef',
      signingSeed: List<int>.generate(32, (i) => i + 1),
    );
    final store = SecureIdentityStore(_MemorySecretStore());
    final serverSeed = List<int>.generate(32, (i) => 100 + i);
    final serverDone = Completer<void>();
    _serveDesktopPeer(pair.server, serverSeed).then((_) {
      if (!serverDone.isCompleted) serverDone.complete();
    }, onError: (Object error, StackTrace stack) {
      if (!serverDone.isCompleted) serverDone.completeError(error, stack);
    });
    final temp = await Directory.systemTemp.createTemp('kitsunelink-ltf2-test-');
    Ltf2Session? session;
    try {
      session = await Ltf2Client.connectOverTransport(
        transport: pair.client,
        pairingCode: 'ABCDE12345',
        identity: mobileIdentity,
        identityStore: store,
        expectedPeerId: 'desktop-test-identity',
        approveFirstContact: ({required peerId, required peerName, required fingerprint}) async => true,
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
      await temp.delete(recursive: true);
    }
  });

  test('mobile sender falls back to the retained authenticated session when direct transport fails', () async {
    final controlPair = _MemoryTransport.pair();
    final directPair = _MemoryTransport.pair();
    final identity = MobileIdentity(
      deviceId: '0123456789abcdef0123456789abcdef',
      signingSeed: List<int>.generate(32, (i) => i + 1),
    );
    final store = SecureIdentityStore(_MemorySecretStore());
    final serverSeed = List<int>.generate(32, (i) => 100 + i);
    final controlServerDone = Completer<void>();
    final directServerDone = Completer<void>();

    _serveDesktopPeer(controlPair.server, serverSeed).then((_) {
      if (!controlServerDone.isCompleted) controlServerDone.complete();
    }, onError: (Object error, StackTrace stack) {
      if (!controlServerDone.isCompleted) controlServerDone.completeError(error, stack);
    });
    _serveDesktopPeer(directPair.server, serverSeed).then((_) {
      if (!directServerDone.isCompleted) directServerDone.complete();
    }, onError: (Object _, StackTrace __) {
      if (!directServerDone.isCompleted) directServerDone.complete();
    });

    final temp = await Directory.systemTemp.createTemp('kitsunelink-ltf2-fallback-');
    Ltf2Session? controlSession;
    Ltf2Session? directSession;
    try {
      controlSession = await Ltf2Client.connectOverTransport(
        transport: controlPair.client,
        pairingCode: 'ABCDE12345',
        identity: identity,
        identityStore: store,
        expectedPeerId: 'desktop-test-identity',
        approveFirstContact: ({required peerId, required peerName, required fingerprint}) async => true,
      );
      directSession = await Ltf2Client.connectOverTransport(
        transport: directPair.client,
        pairingCode: 'ABCDE12345',
        identity: identity,
        identityStore: store,
        expectedPeerId: 'desktop-test-identity',
        approveFirstContact: ({required peerId, required peerName, required fingerprint}) async => true,
      );
      directSession.attachFallback(controlSession);

      // Simulate the direct data path disappearing after its authenticated
      // LTF2 handshake. The retained control session must still complete.
      await directPair.server._input.close();
      final file = File('${temp.path}/fallback-payload.bin');
      final payload = Uint8List.fromList(List<int>.generate(700000, (i) => (i * 17 + 9) & 255));
      await file.writeAsBytes(payload, flush: true);
      await Ltf2TransferSender.sendFiles(
        session: directSession,
        selected: [PlatformFile(name: 'payload.bin', size: payload.length, path: file.path)],
        onProgress: (_, __) {},
      );
      await controlServerDone.future.timeout(const Duration(seconds: 15));
      await directServerDone.future.timeout(const Duration(seconds: 15));
    } finally {
      await directSession?.close();
      await controlSession?.close();
      await temp.delete(recursive: true);
    }
  });

}

Future<void> _serveDesktopPeer(Ltf2ByteTransport transport, List<int> signingSeed) async {
  final reader = _TestReader(transport.input);
  try {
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
    transport.add(Ltf2Wire.encodeRawMessage(serverHelloBytes));
    await transport.flush();

    final clientProof = await reader.readRaw(64);
    final clientSignature = await reader.readRaw(64);
    final transcriptHash = sha256.convert([...clientHelloBytes, ...serverHelloBytes]).bytes;
    final codeKey = await Ltf2Crypto.deriveCodeKey('ABCDE12345');
    final expectedClientProof = await Ltf2Crypto.pairingProof(
      codeKey: codeKey, role: 'C', transcriptHash: transcriptHash,
    );
    if (!_same(clientProof, expectedClientProof)) throw StateError('client pairing proof mismatch');
    if (!await Ltf2Crypto.verifyTranscript(
      encodedPublicKey: clientHello.signingPublicKey,
      transcript: transcriptHash,
      signature: clientSignature,
    )) throw StateError('client identity signature mismatch');

    final serverProof = await Ltf2Crypto.pairingProof(
      codeKey: codeKey, role: 'S', transcriptHash: transcriptHash,
    );
    final serverSignature = await Ltf2Crypto.signTranscript(
      seed: signingSeed, transcript: transcriptHash,
    );
    transport.add(Ltf2Wire.encodeRawMessage(serverProof));
    transport.add(Ltf2Wire.encodeRawMessage(serverSignature));
    await transport.flush();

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
    await _sendEncryptedFrame(transport, sendKey, sendCounter++, Ltf2.jsonFrameType,
        utf8.encode(jsonEncode({'ok': true})));

    final offerFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final offer = jsonDecode(utf8.decode(offerFrame.body)) as Map<String, dynamic>;
    if (offer['op'] != 'offer' || offer['count'] != 1) throw StateError('invalid file offer');
    await _sendEncryptedFrame(transport, sendKey, sendCounter++, Ltf2.jsonFrameType,
        utf8.encode(jsonEncode({'ok': true, 'accept': true, 'resume': false})));

    final metadataFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final metadata = jsonDecode(utf8.decode(metadataFrame.body)) as Map<String, dynamic>;
    if (metadata['t'] != 'file' || metadata['path'] != 'payload.bin') throw StateError('invalid file metadata');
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
      throw StateError('transferred file SHA-256 mismatch');
    }
    final endFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final end = jsonDecode(utf8.decode(endFrame.body)) as Map<String, dynamic>;
    if (end['t'] != 'end' || end['sha256'] != metadata['sha256']) throw StateError('invalid file end marker');
    final doneFrame = await _readEncryptedFrame(reader, receiveKey, receiveCounter++);
    final done = jsonDecode(utf8.decode(doneFrame.body)) as Map<String, dynamic>;
    if (done['t'] != 'done') throw StateError('missing transfer completion marker');
    await _sendEncryptedFrame(transport, sendKey, sendCounter++, Ltf2.jsonFrameType,
        utf8.encode(jsonEncode({'ok': true})));
  } finally {
    await reader.close();
  }
}

Future<_TestFrame> _readEncryptedFrame(_TestReader reader, List<int> key, int counter) async {
  final header = await reader.readExact(4);
  final length = ByteData.sublistView(Uint8List.fromList(header)).getUint32(0, Endian.big);
  if (length < 17 || length > Ltf2.maxFrameBytes + 64) throw FormatException('invalid frame length');
  final encrypted = await reader.readExact(length);
  final plaintext = await Ltf2Crypto.decryptFrame(key: key, counter: counter, ciphertextAndTag: encrypted);
  return _TestFrame(plaintext.first, Uint8List.fromList(plaintext.sublist(1)));
}

Future<void> _sendEncryptedFrame(
  Ltf2ByteTransport transport, List<int> key, int counter, int type, List<int> body,
) async {
  final plaintext = Uint8List(body.length + 1)..[0] = type;
  plaintext.setRange(1, plaintext.length, body);
  final encrypted = await Ltf2Crypto.encryptFrame(key: key, counter: counter, plaintext: plaintext);
  final packet = Uint8List(4 + encrypted.length);
  ByteData.sublistView(packet).setUint32(0, encrypted.length, Endian.big);
  packet.setRange(4, packet.length, encrypted);
  transport.add(packet);
  await transport.flush();
}

bool _same(List<int> a, List<int> b) {
  if (a.length != b.length) return false;
  var diff = 0;
  for (var i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff == 0;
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
    if (_buffer.length < count) throw const SocketException('test stream ended');
    final result = _buffer.sublist(0, count);
    _buffer.removeRange(0, count);
    return result;
  }
  Future<List<int>> readRaw(int max) async {
    final header = await readExact(4);
    final length = ByteData.sublistView(Uint8List.fromList(header)).getUint32(0, Endian.big);
    if (length > max) throw FormatException('oversized handshake message');
    return readExact(length);
  }
  Future<void> close() => _iterator.cancel();
}

class _MemoryTransport implements Ltf2ByteTransport {
  _MemoryTransport._();
  late _MemoryTransport peer;
  final StreamController<List<int>> _input = StreamController<List<int>>();
  static ({_MemoryTransport client, _MemoryTransport server}) pair() {
    final client = _MemoryTransport._(), server = _MemoryTransport._();
    client.peer = server; server.peer = client;
    return (client: client, server: server);
  }
  @override Stream<List<int>> get input => _input.stream;
  @override void add(List<int> bytes) => peer._input.add(Uint8List.fromList(bytes));
  @override Future<void> flush() async {}
  @override Future<void> close() async => abort();
  @override void abort() {
    if (!peer._input.isClosed) unawaited(peer._input.close());
  }
}

class _MemorySecretStore implements SecretStore {
  final Map<String, String> _values = {};
  @override Future<String?> read(String key) async => _values[key];
  @override Future<void> write(String key, String value) async { _values[key] = value; }
  @override Future<void> delete(String key) async { _values.remove(key); }
}

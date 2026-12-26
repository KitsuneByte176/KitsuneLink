import 'dart:async';
import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';
import 'dart:io';

import 'package:cryptography/cryptography.dart';

import '../security/secure_identity_store.dart';
import 'ltf2.dart';
import 'ltf2_crypto.dart';
import 'ltf2_wire.dart';
import 'signed_peer_announcement.dart';
import 'udp_path_probe.dart';

typedef FirstContactApproval = Future<bool> Function({
  required String peerId,
  required String peerName,
  required String fingerprint,
});

class Ltf2PeerIdentity {
  const Ltf2PeerIdentity({
    required this.id,
    required this.name,
    required this.encodedSigningPublicKey,
    required this.fingerprint,
  });
  final String id;
  final String name;
  final List<int> encodedSigningPublicKey;
  final String fingerprint;
}

/// Ordered byte-stream contract used by LTF2. Raw datagram transports must
/// not implement this interface unless they first provide reliable ordering.
abstract interface class Ltf2ByteTransport {
  Stream<List<int>> get input;
  void add(List<int> bytes);
  Future<void> flush();
  Future<void> close();
  void abort();
}

/// Compatibility adapter for the existing TCP socket path.
class SocketLtf2ByteTransport implements Ltf2ByteTransport {
  SocketLtf2ByteTransport(this.socket);
  final Socket socket;
  @override Stream<List<int>> get input => socket;
  @override void add(List<int> bytes) => socket.add(bytes);
  @override Future<void> flush() => socket.flush();
  @override Future<void> close() => socket.close();
  @override void abort() => socket.destroy();
}

/// TLS-backed ordered byte stream for the optional opaque relay.
class SecureSocketLtf2ByteTransport implements Ltf2ByteTransport {
  SecureSocketLtf2ByteTransport(this.socket);
  final SecureSocket socket;
  @override Stream<List<int>> get input => socket;
  @override void add(List<int> bytes) => socket.add(bytes);
  @override Future<void> flush() => socket.flush();
  @override Future<void> close() => socket.close();
  @override void abort() => socket.destroy();
}

/// Client-side LTF2 handshake. A first-contact key is pinned only after the
/// server proves possession by signing the authenticated transcript.
abstract final class Ltf2Client {
  static Future<Ltf2Session> connect({
    required String host,
    required int port,
    required String pairingCode,
    required MobileIdentity identity,
    required SecureIdentityStore identityStore,
    required FirstContactApproval approveFirstContact,
    String? expectedPeerId,
    String deviceName = 'KitsuneLink Mobile',
  }) async {
    if (host.isEmpty || port < 1 || port > 65535) {
      throw ArgumentError('Invalid desktop address');
    }
    final socket = await Socket.connect(
      host,
      port,
      timeout: const Duration(seconds: 10),
    );
    return connectOverTransport(
      transport: SocketLtf2ByteTransport(socket),
      pairingCode: pairingCode,
      identity: identity,
      identityStore: identityStore,
      approveFirstContact: approveFirstContact,
      expectedPeerId: expectedPeerId,
      deviceName: deviceName,
    );
  }

  /// Returns only host candidates, which represent the current TCP/LTF2
  /// endpoint. Server-reflexive candidates are STUN-discovered UDP mappings
  /// and must be used only by UDP connectivity checks, never Socket.connect.
  static List<PeerCandidate> selectDirectTcpCandidates({
    required SignedPeerAnnouncement announcement,
    required String expectedPeerId,
    required int nowEpochMillis,
  }) {
    if (announcement.deviceId != expectedPeerId ||
        announcement.expiresAtEpochMillis <= nowEpochMillis ||
        announcement.candidates.isEmpty ||
        announcement.candidates.length > SignedPeerAnnouncement.maxCandidates) {
      throw const FormatException('Signed peer announcement is invalid or expired');
    }
    final selected = <PeerCandidate>[];
    for (final candidate in announcement.candidates) {
      candidate.validate(nowEpochMillis);
      if (candidate.deviceId != expectedPeerId) {
        throw const FormatException('Candidate belongs to a different peer');
      }
      if (candidate.kind == PeerCandidateKind.host) selected.add(candidate);
    }
    selected.sort((a, b) => a.kind.index.compareTo(b.kind.index));
    return List.unmodifiable(selected);
  }

  /// Sends a bounded UDP reachability check to the peer's signed STUN mapping.
  /// This is diagnostic only: it does not establish a bidirectional ICE path
  /// or provide a reliable stream for LTF2 file data.
  static Future<bool> probeServerReflexiveCandidate(
    PeerCandidate candidate, {
    Duration timeout = const Duration(milliseconds: 1200),
  }) async {
    if (candidate.kind != PeerCandidateKind.serverReflexive) return false;
    candidate.validate(DateTime.now().millisecondsSinceEpoch);
    final address = InternetAddress.tryParse(candidate.address);
    if (address == null || candidate.port < 1 || candidate.port > 65535) {
      throw const FormatException('Invalid server-reflexive UDP candidate');
    }
    final bindAddress = address.type == InternetAddressType.IPv6
        ? InternetAddress.anyIPv6
        : InternetAddress.anyIPv4;
    RawDatagramSocket? socket;
    try {
      socket = await RawDatagramSocket.bind(bindAddress, 0);
      return await UdpPathProbe.probe(
        socket: socket,
        remoteAddress: address,
        remotePort: candidate.port,
        timeout: timeout,
      );
    } finally {
      socket?.close();
    }
  }

  /// Tries a bounded UDP reachability check against the signed server-reflexive
  /// endpoint, then attempts direct TCP host candidates and finally the TLS
  /// relay. A successful UDP check is diagnostic only, not an LTF2 data path.
  /// Authentication failures after a direct TCP socket connects are never silently downgraded.
  static Future<Ltf2Session> connectDirectFirst({
    required SignedPeerAnnouncement announcement,
    required String expectedPeerId,
    required String pairingCode,
    required MobileIdentity identity,
    required SecureIdentityStore identityStore,
    required FirstContactApproval approveFirstContact,
    required String relayHost,
    required int relayPort,
    required List<int> relayRoomToken,
    SecurityContext? relaySecurityContext,
    void Function(String status)? onStatus,
    String deviceName = 'KitsuneLink Mobile',
  }) async {
    final now = DateTime.now().millisecondsSinceEpoch;
    final usable = selectDirectTcpCandidates(
      announcement: announcement,
      expectedPeerId: expectedPeerId,
      nowEpochMillis: now,
    );
    Object? lastConnectFailure;
    // Bound the direct attempt budget. UDP candidate checks run only after
    // LTF2 authentication, over the retained STUN sockets; do not probe an
    // unauthenticated rendezvous endpoint before the user approves the peer.
    for (final candidate in usable.take(4)) {
      onStatus?.call('Trying direct connection to ${candidate.address}:${candidate.port}…');
      Socket socket;
      try {
        socket = await Socket.connect(
          candidate.address,
          candidate.port,
          timeout: const Duration(seconds: 4),
        );
      } on SocketException catch (error) {
        lastConnectFailure = error;
        continue;
      } on TimeoutException catch (error) {
        lastConnectFailure = error;
        continue;
      }
      // A TCP peer answered. From here on, a failed LTF2 authentication must
      // be surfaced rather than trying a different route and masking attacks.
      onStatus?.call('Direct path reached; authenticating KitsuneLink identity…');
      return connectOverTransport(
        transport: SocketLtf2ByteTransport(socket),
        pairingCode: pairingCode,
        identity: identity,
        identityStore: identityStore,
        approveFirstContact: approveFirstContact,
        expectedPeerId: expectedPeerId,
        expectedPeerSigningKey: announcement.signingPublicKey,
        deviceName: deviceName,
      );
    }
    onStatus?.call('Direct paths failed; trying the encrypted relay…');
    try {
      return await connectRelay(
        relayHost: relayHost,
        relayPort: relayPort,
        roomToken: relayRoomToken,
        securityContext: relaySecurityContext,
        pairingCode: pairingCode,
        identity: identity,
        identityStore: identityStore,
        approveFirstContact: approveFirstContact,
        expectedPeerId: expectedPeerId,
        expectedPeerSigningKey: announcement.signingPublicKey,
        deviceName: deviceName,
      );
    } catch (relayFailure) {
      throw SocketException('Direct connection failed ($lastConnectFailure); relay fallback failed ($relayFailure)');
    }
  }

  /// Joins a relay room as the initiating/mobile peer (role 0). The TLS
  /// certificate is validated by the supplied/default platform trust context.
  static Future<Ltf2Session> connectRelay({
    required String relayHost,
    required int relayPort,
    required List<int> roomToken,
    SecurityContext? securityContext,
    required String pairingCode,
    required MobileIdentity identity,
    required SecureIdentityStore identityStore,
    required FirstContactApproval approveFirstContact,
    String? expectedPeerId,
    List<int>? expectedPeerSigningKey,
    String deviceName = 'KitsuneLink Mobile',
  }) async {
    if (relayHost.isEmpty || relayPort < 1 || relayPort > 65535 ||
        roomToken.length != 32) {
      throw ArgumentError('Invalid relay endpoint or 32-byte room token');
    }
    final socket = await SecureSocket.connect(
      relayHost,
      relayPort,
      context: securityContext,
      timeout: const Duration(seconds: 15),
    );
    final transport = SecureSocketLtf2ByteTransport(socket);
    final reader = _SocketReader(transport.input);
    try {
      transport.add([...utf8.encode('KLR1'), 0, ...roomToken]);
      await transport.flush();
      final status = (await reader.readExact(1)).single;
      if (status != 0) {
        throw const Ltf2AuthenticationException('The relay room is unavailable or already used.');
      }
      return await _connectUsingReader(
        transport: transport,
        reader: reader,
        pairingCode: pairingCode,
        identity: identity,
        identityStore: identityStore,
        approveFirstContact: approveFirstContact,
        expectedPeerId: expectedPeerId,
        expectedPeerSigningKey: expectedPeerSigningKey,
        deviceName: deviceName,
      );
    } catch (_) {
      transport.abort();
      rethrow;
    }
  }

  static Future<Ltf2Session> connectOverTransport({
    required Ltf2ByteTransport transport,
    required String pairingCode,
    required MobileIdentity identity,
    required SecureIdentityStore identityStore,
    required FirstContactApproval approveFirstContact,
    String? expectedPeerId,
    List<int>? expectedPeerSigningKey,
    String deviceName = 'KitsuneLink Mobile',
  }) {
    return _connectUsingReader(
      transport: transport,
      reader: _SocketReader(transport.input),
      pairingCode: pairingCode,
      identity: identity,
      identityStore: identityStore,
      approveFirstContact: approveFirstContact,
      expectedPeerId: expectedPeerId,
      expectedPeerSigningKey: expectedPeerSigningKey,
      deviceName: deviceName,
    );
  }

  static Future<Ltf2Session> _connectUsingReader({
    required Ltf2ByteTransport transport,
    required _SocketReader reader,
    required String pairingCode,
    required MobileIdentity identity,
    required SecureIdentityStore identityStore,
    required FirstContactApproval approveFirstContact,
    String? expectedPeerId,
    List<int>? expectedPeerSigningKey,
    String deviceName = 'KitsuneLink Mobile',
  }) async {
    try {
      final ephemeral = await Ltf2Crypto.createEphemeralX25519();
      final signingPair = await Ltf2Crypto.signingKeyPairFromSeed(identity.signingSeed);
      final signingPublic = await Ltf2Crypto.ed25519PublicKey(signingPair);
      final random = Random.secure();
      final clientHello = Ltf2Wire.encodeHello(Ltf2Hello(
        id: identity.deviceId,
        name: deviceName,
        nonce: List<int>.generate(16, (_) => random.nextInt(256)),
        ephemeralPublicKey: Ltf2Crypto.x25519X509(
          await Ltf2Crypto.x25519PublicKey(ephemeral),
        ),
        encryption: true,
        signingPublicKey: signingPublic,
      ));
      final clientRaw = Ltf2Wire.encodeRawMessage(clientHello);
      transport.add(clientRaw);
      await transport.flush();

      final serverRaw = await reader.readRaw(4096);
      final serverHello = Ltf2Wire.parseHello(serverRaw);
      if (expectedPeerId != null && expectedPeerId != serverHello.id) {
        throw const Ltf2AuthenticationException(
          'The address now belongs to a different KitsuneLink device.',
        );
      }
      if (expectedPeerSigningKey != null &&
          !_constantTimeEquals(expectedPeerSigningKey, serverHello.signingPublicKey)) {
        throw const Ltf2AuthenticationException(
          'The desktop signing key does not match the signed invitation.',
        );
      }
      final pinned = await identityStore.readPeerPin(serverHello.id);
      if (pinned != null && !_constantTimeEquals(pinned, serverHello.signingPublicKey)) {
        throw const Ltf2AuthenticationException(
          'The desktop identity key changed. Pairing was blocked.',
        );
      }
      final fingerprint = await _fingerprint(serverHello.signingPublicKey);
      if (pinned == null) {
        final approved = await approveFirstContact(
          peerId: serverHello.id,
          peerName: serverHello.name,
          fingerprint: fingerprint,
        );
        if (!approved) {
          throw const Ltf2AuthenticationException('First-contact approval was declined.');
        }
      }

      final codeKey = await Ltf2Crypto.deriveCodeKey(pairingCode);
      final transcriptHash = await _sha256([...clientHello, ...serverRaw]);
      final clientProof = await Ltf2Crypto.pairingProof(
        codeKey: codeKey, role: 'C', transcriptHash: transcriptHash,
      );
      transport.add(Ltf2Wire.encodeRawMessage(clientProof));
      final clientSignature = await Ltf2Crypto.signTranscript(
        seed: identity.signingSeed,
        transcript: transcriptHash,
      );
      transport.add(Ltf2Wire.encodeRawMessage(clientSignature));
      await transport.flush();

      final serverProof = await reader.readRaw(64);
      final expectedProof = await Ltf2Crypto.pairingProof(
        codeKey: codeKey, role: 'S', transcriptHash: transcriptHash,
      );
      if (!_constantTimeEquals(serverProof, expectedProof)) {
        throw const Ltf2AuthenticationException('Wrong pairing code.');
      }
      final serverSignature = await reader.readRaw(256);
      final validSignature = await Ltf2Crypto.verifyTranscript(
        encodedPublicKey: serverHello.signingPublicKey,
        transcript: transcriptHash,
        signature: serverSignature,
      );
      if (!validSignature) {
        throw const Ltf2AuthenticationException('Desktop identity signature is invalid.');
      }
      if (pinned == null &&
          !await identityStore.pinPeerKeyAfterApproval(
            serverHello.id, serverHello.signingPublicKey,
          )) {
        throw const Ltf2AuthenticationException('Desktop identity pin changed during pairing.');
      }

      final shared = await Ltf2Crypto.x25519SharedSecret(
        localKeyPair: ephemeral,
        remoteRawPublicKey: Ltf2Crypto.x25519RawFromX509(
          serverHello.ephemeralPublicKey,
        ),
      );
      final sendKey = await Ltf2Crypto.deriveDirectionKey(
        codeKey: codeKey,
        sharedSecret: shared,
        transcriptHash: transcriptHash,
        direction: 'c2s',
      );
      final receiveKey = await Ltf2Crypto.deriveDirectionKey(
        codeKey: codeKey,
        sharedSecret: shared,
        transcriptHash: transcriptHash,
        direction: 's2c',
      );
      // Mobile always requests encryption, so the negotiated session is encrypted.
      final session = Ltf2Session._(
        transport: transport,
        reader: reader,
        peer: Ltf2PeerIdentity(
          id: serverHello.id,
          name: serverHello.name,
          encodedSigningPublicKey: serverHello.signingPublicKey,
          fingerprint: fingerprint,
        ),
        sendKey: sendKey,
        receiveKey: receiveKey,
      );
      // The desktop accepts this operation for both permanent and temporary
      // codes. For a one-time code it atomically consumes the code and returns
      // the long-lived credential, which is saved only in OS secure storage.
      final confirmation = await session.request({'op': 'pairing.confirm'});
      if (confirmation['ok'] != true) {
        await session.close();
        throw Ltf2AuthenticationException(
          confirmation['error']?.toString() ?? 'Desktop pairing confirmation failed.',
        );
      }
      final permanentCode = confirmation['permanentCode'];
      if (permanentCode is String && permanentCode.isNotEmpty) {
        // A one-time code is consumed by the desktop and replaced with its
        // permanent credential. Persist only the credential returned inside
        // the authenticated, encrypted session.
        await identityStore.savePeerCode(serverHello.id, permanentCode);
      } else {
        // Existing permanent-code pairings do not return the credential from
        // the engine. Retain the code the user just proved, in OS secure storage,
        // so subsequent connections do not require re-entry.
        await identityStore.savePeerCode(serverHello.id, pairingCode);
      }
      return session;
    } catch (_) {
      transport.abort();
      rethrow;
    } finally {
      // Identity seeds are owned by SecureIdentityStore/UI and are not modified here.
    }
  }

  static Future<Uint8List> _sha256(List<int> bytes) async {
    final digest = await Sha256().hash(bytes);
    return Uint8List.fromList(digest.bytes);
  }

  static Future<String> _fingerprint(List<int> encodedKey) async {
    final digest = await _sha256(encodedKey);
    return digest.map((b) => b.toRadixString(16).padLeft(2, '0'))
        .join().toUpperCase().replaceAllMapped(
          RegExp(r'.{2}'), (m) => '${m[0]}:',
        ).replaceFirst(RegExp(r':$'), '');
  }

  static bool _constantTimeEquals(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    var diff = 0;
    for (var i = 0; i < a.length; i++) {
      diff |= a[i] ^ b[i];
    }
    return diff == 0;
  }
}

class Ltf2TransportException implements Exception {
  const Ltf2TransportException(this.cause);
  final Object cause;
  @override
  String toString() => 'LTF2 transport failed: $cause';
}

class Ltf2AuthenticationException implements Exception {
  const Ltf2AuthenticationException(this.message);
  final String message;
  @override
  String toString() => message;
}

class Ltf2Frame {
  const Ltf2Frame({required this.type, required this.body});
  final int type;
  final Uint8List body;
}

/// Encrypted LTF2 frame transport. The caller must implement the existing
/// engine JSON commands and data-transfer state machine above this boundary.
class Ltf2Session {
  Ltf2Session._({
    required Ltf2ByteTransport transport,
    required _SocketReader reader,
    required this.peer,
    required List<int> sendKey,
    required List<int> receiveKey,
  }) : _transport = transport,
       _reader = reader,
       _sendKey = Uint8List.fromList(sendKey),
       _receiveKey = Uint8List.fromList(receiveKey);

  final Ltf2ByteTransport _transport;
  final _SocketReader _reader;
  final Uint8List _sendKey, _receiveKey;
  final Ltf2PeerIdentity peer;
  int _sendCounter = 0, _receiveCounter = 0;
  bool _closed = false;
  Ltf2Session? _fallbackSession;
  final List<FutureOr<void> Function()> _closeCallbacks = [];
  final _sendLock = _AsyncLock();

  /// Attach the still-authenticated control path as a one-time transfer fallback.
  void attachFallback(Ltf2Session fallback) {
    if (_closed || _fallbackSession != null) {
      throw StateError('Cannot attach a fallback to this LTF2 session');
    }
    _fallbackSession = fallback;
  }

  /// Transfer ownership of the fallback to the caller after a direct-path failure.
  Ltf2Session? takeFallback() {
    final fallback = _fallbackSession;
    _fallbackSession = null;
    return fallback;
  }

  void addCloseCallback(FutureOr<void> Function() callback) {
    if (_closed) {
      unawaited(Future<void>.sync(callback));
    } else {
      _closeCallbacks.add(callback);
    }
  }

  Future<void> sendJson(Map<String, Object?> message) =>
      sendFrame(Ltf2.jsonFrameType, utf8.encode(jsonEncode(message)));

  Future<Map<String, dynamic>> receiveJson() async {
    final frame = await receiveFrame();
    if (frame.type != Ltf2.jsonFrameType) {
      throw const FormatException('Expected an LTF2 JSON frame');
    }
    final decoded = jsonDecode(utf8.decode(frame.body));
    if (decoded is! Map<String, dynamic>) {
      throw const FormatException('Invalid LTF2 JSON response');
    }
    return decoded;
  }

  Future<Map<String, dynamic>> request(Map<String, Object?> message) async {
    await sendJson(message);
    return receiveJson();
  }

  Future<void> sendFrame(int type, List<int> body) async {
    if (_closed) throw StateError('LTF2 session is closed');
    if (type < 0 || type > 255 || body.length + 1 > Ltf2.maxFrameBytes) {
      throw ArgumentError('Invalid or oversized LTF2 frame');
    }
    await _sendLock.synchronized(() async {
      final plaintext = Uint8List(body.length + 1)..[0] = type;
      plaintext.setRange(1, plaintext.length, body);
      final encrypted = await Ltf2Crypto.encryptFrame(
        key: _sendKey,
        counter: _sendCounter,
        plaintext: plaintext,
      );
      final packet = Uint8List(4 + encrypted.length);
      ByteData.sublistView(packet).setUint32(0, encrypted.length, Endian.big);
      packet.setRange(4, packet.length, encrypted);
      try {
        _transport.add(packet);
        await _transport.flush();
      } catch (error) {
        throw Ltf2TransportException(error);
      }
      _sendCounter++;
    });
  }

  Future<Ltf2Frame> receiveFrame() async {
    if (_closed) throw StateError('LTF2 session is closed');
    final lengthBytes = await _reader.readExact(4);
    final length = ByteData.sublistView(Uint8List.fromList(lengthBytes))
        .getUint32(0, Endian.big);
    if (length < 17 || length > Ltf2.maxFrameBytes + 64) {
      throw const FormatException('Invalid LTF2 encrypted frame length');
    }
    final encrypted = await _reader.readExact(length);
    final plaintext = await Ltf2Crypto.decryptFrame(
      key: _receiveKey,
      counter: _receiveCounter,
      ciphertextAndTag: encrypted,
    );
    if (plaintext.isEmpty) throw const FormatException('Empty LTF2 frame');
    _receiveCounter++;
    return Ltf2Frame(type: plaintext[0], body: Uint8List.fromList(plaintext.sublist(1)));
  }

  Future<void> close() async {
    if (_closed) return;
    _closed = true;
    _sendKey.fillRange(0, _sendKey.length, 0);
    _receiveKey.fillRange(0, _receiveKey.length, 0);
    await _reader.close();
    _transport.abort();
    for (final callback in _closeCallbacks) {
      try { await callback(); } catch (_) { }
    }
    _closeCallbacks.clear();
    final fallback = _fallbackSession;
    _fallbackSession = null;
    await fallback?.close();
  }
}

class _SocketReader {
  _SocketReader(Stream<List<int>> input) : _iterator = StreamIterator<List<int>>(input);
  final StreamIterator<List<int>> _iterator;
  final List<int> _buffer = [];
  bool _done = false;

  Future<List<int>> readExact(int count) async {
    if (count < 0 || count > Ltf2.maxFrameBytes + 4096) {
      throw const FormatException('Invalid LTF2 read length');
    }
    while (_buffer.length < count && !_done) {
      try {
        _done = !await _iterator.moveNext().timeout(const Duration(seconds: 60));
        if (!_done) _buffer.addAll(_iterator.current);
      } catch (error) {
        if (error is SocketException || error is TimeoutException || error is StateError) {
          throw Ltf2TransportException(error);
        }
        rethrow;
      }
    }
    if (_buffer.length < count) {
      throw const Ltf2TransportException(SocketException('Unexpected end of LTF2 stream'));
    }
    final result = _buffer.sublist(0, count);
    _buffer.removeRange(0, count);
    return result;
  }

  Future<List<int>> readRaw(int max) async {
    final header = await readExact(4);
    final length = ByteData.sublistView(Uint8List.fromList(header)).getUint32(0, Endian.big);
    if (length > max) throw const FormatException('Oversized LTF2 handshake message');
    return readExact(length);
  }

  Future<void> close() => _iterator.cancel();
}

class _AsyncLock {
  Future<void> _tail = Future<void>.value();
  Future<T> synchronized<T>(Future<T> Function() action) {
    final result = Completer<T>();
    _tail = _tail.then((_) async {
      try {
        result.complete(await action());
      } catch (error, stack) {
        result.completeError(error, stack);
      }
    });
    return result.future;
  }
}

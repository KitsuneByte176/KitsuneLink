import 'dart:convert';
import 'dart:math';
import 'dart:io';
import 'dart:typed_data';

import '../security/secure_identity_store.dart';
import 'ltf2_crypto.dart';

enum PeerCandidateKind { host, serverReflexive }

class PeerCandidate {
  const PeerCandidate({
    required this.deviceId,
    required this.kind,
    required this.address,
    required this.port,
    required this.expiresAtEpochMillis,
  });

  final String deviceId;
  final PeerCandidateKind kind;
  final String address;
  final int port;
  final int expiresAtEpochMillis;

  void validate(int now) {
    if (deviceId.isEmpty || deviceId.length > 100 ||
        address.isEmpty || address.length > 128 ||
        port < 1 || port > 65535 ||
        expiresAtEpochMillis <= now ||
        expiresAtEpochMillis - now > SignedPeerAnnouncement.maxLifetimeMillis) {
      throw const FormatException('Invalid or expired peer candidate');
    }
    final parsed = InternetAddress.tryParse(address);
    if (parsed == null || address.contains('%') ||
        (parsed.type == InternetAddressType.IPv4 && parsed.address != address)) {
      throw const FormatException('Peer candidate must use a numeric IP address');
    }
  }
}

/// Device-signed rendezvous metadata. Signalling infrastructure can forward
/// this envelope but cannot change its device identity or advertised endpoints.
class SignedPeerAnnouncement {
  const SignedPeerAnnouncement._({
    required this.deviceId,
    required this.issuedAtEpochMillis,
    required this.expiresAtEpochMillis,
    required this.nonce,
    required this.candidates,
    required this.signingPublicKey,
    required this.signature,
  });

  static const maxCandidates = 16;
  static const maxLifetimeMillis = 5 * 60 * 1000;
  static const _magic = [0x4b, 0x4c, 0x41, 0x31];
  static const _version = 1;
  static const _maxEnvelopeBytes = 8192;

  final String deviceId;
  final int issuedAtEpochMillis;
  final int expiresAtEpochMillis;
  final Uint8List nonce;
  final List<PeerCandidate> candidates;
  final Uint8List signingPublicKey;
  final Uint8List signature;

  static Future<SignedPeerAnnouncement> create({
    required MobileIdentity identity,
    required List<PeerCandidate> candidates,
    required int nowEpochMillis,
  }) async {
    _validate(identity.deviceId, candidates, nowEpochMillis);
    final random = Random.secure();
    final nonce = Uint8List.fromList(
      List<int>.generate(16, (_) => random.nextInt(256)),
    );
    final expires = nowEpochMillis + maxLifetimeMillis;
    final publicKey = await _publicKey(identity.signingSeed);
    final canonical = _canonical(
      identity.deviceId, nowEpochMillis, expires, nonce, candidates, publicKey,
    );
    final signature = await Ltf2Crypto.signTranscript(
      seed: identity.signingSeed,
      transcript: canonical,
    );
    return SignedPeerAnnouncement._(
      deviceId: identity.deviceId,
      issuedAtEpochMillis: nowEpochMillis,
      expiresAtEpochMillis: expires,
      nonce: nonce,
      candidates: List.unmodifiable(candidates),
      signingPublicKey: publicKey,
      signature: signature,
    );
  }

  Uint8List encode() {
    final canonical = _canonical(
      deviceId, issuedAtEpochMillis, expiresAtEpochMillis,
      nonce, candidates, signingPublicKey,
    );
    final out = BytesBuilder(copy: false)
      ..add(_u32(canonical.length))
      ..add(canonical)
      ..add(_u16(signature.length))
      ..add(signature);
    final result = out.takeBytes();
    if (result.length > _maxEnvelopeBytes) {
      throw const FormatException('Peer announcement is too large');
    }
    return result;
  }

  static Future<SignedPeerAnnouncement> decodeAndVerify({
    required List<int> encoded,
    required String expectedDeviceId,
    required List<int> pinnedSigningPublicKey,
    required int nowEpochMillis,
  }) async {
    if (encoded.length < 64 || encoded.length > _maxEnvelopeBytes) {
      throw const FormatException('Invalid peer announcement size');
    }
    final reader = _Reader(encoded);
    final canonicalLength = reader.u32();
    if (canonicalLength < 32 || canonicalLength > _maxEnvelopeBytes - 6) {
      throw const FormatException('Invalid announcement payload length');
    }
    final canonical = reader.read(canonicalLength);
    final signatureLength = reader.u16();
    if (signatureLength != 64) {
      throw const FormatException('Invalid announcement signature length');
    }
    final signature = reader.read(signatureLength);
    if (!reader.done) throw const FormatException('Trailing announcement bytes');

    final body = _Reader(canonical);
    if (!_same(body.read(4), _magic) || body.u8() != _version) {
      throw const FormatException('Unsupported announcement format');
    }
    final deviceId = body.string(100);
    final issued = body.i64();
    final expires = body.i64();
    final nonce = Uint8List.fromList(body.read(16));
    final count = body.u8();
    if (count < 1 || count > maxCandidates) {
      throw const FormatException('Invalid candidate count');
    }
    final candidates = <PeerCandidate>[];
    for (var i = 0; i < count; i++) {
      final candidateId = body.string(100);
      final kind = body.u8();
      if (kind >= PeerCandidateKind.values.length) {
        throw const FormatException('Invalid candidate type');
      }
      candidates.add(PeerCandidate(
        deviceId: candidateId,
        kind: PeerCandidateKind.values[kind],
        address: body.string(128),
        port: body.u16(),
        expiresAtEpochMillis: body.i64(),
      ));
    }
    final keyLength = body.u16();
    if (keyLength < 32 || keyLength > 256) {
      throw const FormatException('Invalid signing key length');
    }
    final publicKey = Uint8List.fromList(body.read(keyLength));
    if (!body.done) throw const FormatException('Trailing signed announcement data');
    if (deviceId != expectedDeviceId ||
        !_same(publicKey, pinnedSigningPublicKey)) {
      throw const FormatException('Announcement identity does not match pinned peer');
    }
    if (issued > nowEpochMillis + 30000 || expires <= nowEpochMillis ||
        expires <= issued || expires - issued > maxLifetimeMillis) {
      throw const FormatException('Announcement is expired or outside its validity window');
    }
    for (final candidate in candidates) {
      if (candidate.deviceId != deviceId ||
          candidate.expiresAtEpochMillis > expires) {
        throw const FormatException('Candidate identity or expiry mismatch');
      }
      candidate.validate(nowEpochMillis);
    }
    if (!await Ltf2Crypto.verifyTranscript(
      encodedPublicKey: publicKey,
      transcript: canonical,
      signature: signature,
    )) {
      throw const FormatException('Announcement signature is invalid');
    }
    return SignedPeerAnnouncement._(
      deviceId: deviceId,
      issuedAtEpochMillis: issued,
      expiresAtEpochMillis: expires,
      nonce: nonce,
      candidates: List.unmodifiable(candidates),
      signingPublicKey: publicKey,
      signature: Uint8List.fromList(signature),
    );
  }

  static void _validate(String id, List<PeerCandidate> candidates, int now) {
    if (candidates.isEmpty || candidates.length > maxCandidates) {
      throw ArgumentError('Announcement must contain 1..16 candidates');
    }
    for (final candidate in candidates) {
      if (candidate.deviceId != id) {
        throw ArgumentError('Candidate does not belong to signing device');
      }
      candidate.validate(now);
    }
  }

  static Future<Uint8List> _publicKey(List<int> seed) async {
    final pair = await Ltf2Crypto.signingKeyPairFromSeed(seed);
    return Ltf2Crypto.ed25519PublicKey(pair);
  }

  static Uint8List _canonical(
    String id, int issued, int expires, List<int> nonce,
    List<PeerCandidate> candidates, List<int> publicKey,
  ) {
    if (nonce.length != 16 || candidates.isEmpty ||
        candidates.length > maxCandidates) {
      throw ArgumentError('Invalid signed announcement fields');
    }
    final out = BytesBuilder(copy: false)
      ..add(_magic)
      ..add([_version])
      ..add(_string(id, 100))
      ..add(_i64(issued))
      ..add(_i64(expires))
      ..add(nonce)
      ..add([candidates.length]);
    for (final candidate in candidates) {
      out
        ..add(_string(candidate.deviceId, 100))
        ..add([candidate.kind.index])
        ..add(_string(candidate.address, 128))
        ..add(_u16(candidate.port))
        ..add(_i64(candidate.expiresAtEpochMillis));
    }
    out..add(_u16(publicKey.length))..add(publicKey);
    return out.takeBytes();
  }

  static List<int> _string(String value, int maxBytes) {
    final bytes = utf8.encode(value);
    if (bytes.isEmpty || bytes.length > maxBytes) {
      throw ArgumentError('Announcement string is invalid');
    }
    return [..._u16(bytes.length), ...bytes];
  }
  static List<int> _u16(int v) => [(v >> 8) & 255, v & 255];
  static List<int> _u32(int v) => [(v >> 24) & 255, (v >> 16) & 255, (v >> 8) & 255, v & 255];
  static List<int> _i64(int v) {
    final b = ByteData(8)..setInt64(0, v, Endian.big);
    return b.buffer.asUint8List();
  }
  static bool _same(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    var diff = 0;
    for (var i = 0; i < a.length; i++) { diff |= a[i] ^ b[i]; }
    return diff == 0;
  }
}

class _Reader {
  _Reader(this.bytes);
  final List<int> bytes;
  int offset = 0;
  bool get done => offset == bytes.length;
  List<int> read(int n) {
    if (n < 0 || n > bytes.length - offset) {
      throw const FormatException('Truncated signed announcement');
    }
    final out = bytes.sublist(offset, offset + n);
    offset += n;
    return out;
  }
  int u8() => read(1).single;
  int u16() { final b = read(2); return (b[0] << 8) | b[1]; }
  int u32() { final b = read(4); return (b[0] << 24) | (b[1] << 16) | (b[2] << 8) | b[3]; }
  int i64() {
    final b = Uint8List.fromList(read(8));
    return ByteData.sublistView(b).getInt64(0, Endian.big);
  }
  String string(int max) {
    final length = u16();
    if (length < 1 || length > max) throw const FormatException('Invalid announcement string length');
    final bytesValue = read(length);
    final value = utf8.decode(bytesValue, allowMalformed: false);
    if (!listEquals(utf8.encode(value), bytesValue)) {
      throw const FormatException('Invalid UTF-8');
    }
    return value;
  }
}

bool listEquals(List<int> a, List<int> b) {
  if (a.length != b.length) return false;
  for (var i = 0; i < a.length; i++) {
    if (a[i] != b[i]) return false;
  }
  return true;
}


/// Bounded in-memory replay protection. Invoke only after signature, pin and
/// expiry checks have succeeded.
class AnnouncementReplayGuard {
  final Map<String, int> _seenUntil = {};

  bool accept(SignedPeerAnnouncement announcement, int nowEpochMillis) {
    _seenUntil.removeWhere((_, expiry) => expiry <= nowEpochMillis);
    final key = '${announcement.deviceId}:${base64.encode(announcement.nonce)}';
    if (_seenUntil.containsKey(key)) return false;
    if (_seenUntil.length >= 4096) {
      final oldest = _seenUntil.keys.first;
      _seenUntil.remove(oldest);
    }
    _seenUntil[key] = announcement.expiresAtEpochMillis;
    return true;
  }

  int get length => _seenUntil.length;
}

import 'dart:convert';
import 'dart:math';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';

class MobileIdentity {
  const MobileIdentity({required this.deviceId, required this.signingSeed});
  final String deviceId;
  /// Raw 32-byte Ed25519 seed. Keep in memory only while signing handshakes.
  final List<int> signingSeed;
}

abstract interface class SecretStore {
  Future<String?> read(String key);
  Future<void> write(String key, String value);
  Future<void> delete(String key);
}

class PlatformSecretStore implements SecretStore {
  PlatformSecretStore([FlutterSecureStorage? storage])
      : _storage = storage ?? const FlutterSecureStorage();
  final FlutterSecureStorage _storage;
  @override
  Future<String?> read(String key) => _storage.read(key: key);
  @override
  Future<void> write(String key, String value) => _storage.write(key: key, value: value);
  @override
  Future<void> delete(String key) => _storage.delete(key: key);
}

/// Stable device identity and peer pins stored in OS-backed secure storage.
class SecureIdentityStore {
  SecureIdentityStore(this._store);
  final SecretStore _store;
  static const _recordKey = 'kitsunelink.identity.record.v1';
  static const _ed25519SpkiPrefix = <int>[
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
  ];

  Future<MobileIdentity> loadOrCreate() async {
    final saved = await _store.read(_recordKey);
    if (saved != null) {
      try {
        final record = jsonDecode(saved);
        if (record is! Map<String, dynamic> || record['version'] != 1 ||
            record['deviceId'] is! String || record['signingSeed'] is! String) {
          throw const FormatException('Invalid identity record');
        }
        final id = record['deviceId'] as String;
        final seed = base64.decode(record['signingSeed'] as String);
        if (!RegExp(r'^[a-f0-9]{32}$').hasMatch(id) || seed.length != 32) {
          throw const FormatException('Invalid identity fields');
        }
        return MobileIdentity(deviceId: id, signingSeed: seed);
      } on FormatException {
        throw StateError('Stored KitsuneLink identity is invalid; refusing to silently rotate it.');
      }
    }
    final random = Random.secure();
    final idBytes = List<int>.generate(16, (_) => random.nextInt(256));
    final seed = List<int>.generate(32, (_) => random.nextInt(256));
    final id = idBytes.map((b) => b.toRadixString(16).padLeft(2, '0')).join();
    await _store.write(_recordKey, jsonEncode({
      'version': 1, 'deviceId': id, 'signingSeed': base64.encode(seed),
    }));
    return MobileIdentity(deviceId: id, signingSeed: seed);
  }

  String _pinKey(String peerId) {
    if (!RegExp(r'^[A-Za-z0-9._:-]{1,100}$').hasMatch(peerId)) {
      throw ArgumentError.value(peerId, 'peerId', 'Invalid peer ID');
    }
    return 'kitsunelink.peer-pin.v1.$peerId';
  }

  Future<List<int>?> readPeerPin(String peerId) async {
    final saved = await _store.read(_pinKey(peerId));
    if (saved == null) return null;
    try {
      final key = base64.decode(saved);
      if (key.length != 44 ||
          !_startsWith(key, _ed25519SpkiPrefix)) {
        throw const FormatException('Invalid Ed25519 public key');
      }
      return key;
    } on FormatException {
      throw StateError('Stored peer identity pin is invalid; refusing the connection.');
    }
  }

  /// First pin is allowed only after explicit user confirmation in the UI.
  /// Existing pins can never be silently replaced by a changed remote key.
  Future<bool> pinPeerKeyAfterApproval(String peerId, List<int> encodedKey) async {
    if (encodedKey.length != 44 || !_startsWith(encodedKey, _ed25519SpkiPrefix)) {
      throw ArgumentError.value(encodedKey, 'encodedKey', 'Expected an Ed25519 X.509 public key');
    }
    final existing = await readPeerPin(peerId);
    if (existing != null) return _constantTimeEquals(existing, encodedKey);
    await _store.write(_pinKey(peerId), base64.encode(encodedKey));
    return true;
  }

  String _codeKey(String peerId) {
    if (!RegExp(r'^[A-Za-z0-9._:-]{1,100}

  static bool _startsWith(List<int> bytes, List<int> prefix) {
    if (bytes.length < prefix.length) return false;
    for (var i = 0; i < prefix.length; i++) {
      if (bytes[i] != prefix[i]) return false;
    }
    return true;
  }

  static bool _constantTimeEquals(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    var difference = 0;
    for (var i = 0; i < a.length; i++) {
      difference |= a[i] ^ b[i];
    }
    return difference == 0;
  }
}
).hasMatch(peerId)) {
      throw ArgumentError.value(peerId, 'peerId', 'Invalid peer ID');
    }
    return 'kitsunelink.peer-code.v1.$peerId';
  }

  Future<String?> readPeerCode(String peerId) async {
    final code = await _store.read(_codeKey(peerId));
    if (code == null) return null;
    final normalized = code.replaceAll(RegExp(r'[^A-Za-z0-9]'), '').toUpperCase();
    if (normalized.length != 10) {
      throw StateError('Stored pairing credential is invalid; refusing to use it.');
    }
    return normalized;
  }

  Future<void> savePeerCode(String peerId, String code) async {
    final normalized = code.replaceAll(RegExp(r'[^A-Za-z0-9]'), '').toUpperCase();
    if (normalized.length != 10) {
      throw ArgumentError.value(code, 'code', 'Expected a 10-character KitsuneLink pairing code');
    }
    await _store.write(_codeKey(peerId), normalized);
  }

  Future<void> forgetPeer(String peerId) async {
    await _store.delete(_pinKey(peerId));
    await _store.delete(_codeKey(peerId));
  }

  static bool _startsWith(List<int> bytes, List<int> prefix) {
    if (bytes.length < prefix.length) return false;
    for (var i = 0; i < prefix.length; i++) {
      if (bytes[i] != prefix[i]) return false;
    }
    return true;
  }

  static bool _constantTimeEquals(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    var difference = 0;
    for (var i = 0; i < a.length; i++) {
      difference |= a[i] ^ b[i];
    }
    return difference == 0;
  }
}

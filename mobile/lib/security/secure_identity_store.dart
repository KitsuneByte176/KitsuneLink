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
}

class PlatformSecretStore implements SecretStore {
  PlatformSecretStore([FlutterSecureStorage? storage])
      : _storage = storage ?? const FlutterSecureStorage();
  final FlutterSecureStorage _storage;
  @override
  Future<String?> read(String key) => _storage.read(key: key);
  @override
  Future<void> write(String key, String value) => _storage.write(key: key, value: value);
}

/// Stores the stable device ID and Ed25519 seed in one versioned OS-keychain record.
class SecureIdentityStore {
  SecureIdentityStore(this._store);
  final SecretStore _store;
  static const _recordKey = 'kitsunelink.identity.record.v1';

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
      'version': 1,
      'deviceId': id,
      'signingSeed': base64.encode(seed),
    }));
    return MobileIdentity(deviceId: id, signingSeed: seed);
  }
}

import 'dart:convert';
import 'dart:math';

import 'package:flutter_secure_storage/flutter_secure_storage.dart';

/// Public identity metadata plus a private Ed25519 seed held only in OS storage.
class MobileIdentity {
  const MobileIdentity({required this.deviceId, required this.signingSeed});
  final String deviceId;

  /// Raw 32-byte Ed25519 seed. Keep in memory only while signing handshakes.
  final List<int> signingSeed;
}

/// Small seam for tests; production implementation delegates to OS credential APIs.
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
  Future<void> write(String key, String value) =>
      _storage.write(key: key, value: value);
}

/// Stable device identity storage. Private material is never placed in prefs/files.
class SecureIdentityStore {
  SecureIdentityStore(this._store);
  final SecretStore _store;

  static const _idKey = 'kitsunelink.identity.device-id.v1';
  static const _seedKey = 'kitsunelink.identity.ed25519-seed.v1';

  Future<MobileIdentity> loadOrCreate() async {
    final savedId = await _store.read(_idKey);
    final savedSeed = await _store.read(_seedKey);
    if (savedId != null || savedSeed != null) {
      if (savedId == null || savedSeed == null ||
          !RegExp(r'^[a-f0-9]{32}$').hasMatch(savedId)) {
        throw StateError('Stored KitsuneLink identity is incomplete or invalid; refusing to silently rotate it.');
      }
      final decoded = base64.decode(savedSeed);
      if (decoded.length != 32) {
        throw StateError('Stored KitsuneLink identity key is invalid; refusing to silently rotate it.');
      }
      return MobileIdentity(deviceId: savedId, signingSeed: decoded);
    }

    final random = Random.secure();
    final idBytes = List<int>.generate(16, (_) => random.nextInt(256));
    final seed = List<int>.generate(32, (_) => random.nextInt(256));
    final id = idBytes.map((byte) => byte.toRadixString(16).padLeft(2, '0')).join();

    // Write key first; if the second write fails, next launch fails closed.
    await _store.write(_seedKey, base64.encode(seed));
    await _store.write(_idKey, id);
    return MobileIdentity(deviceId: id, signingSeed: seed);
  }
}

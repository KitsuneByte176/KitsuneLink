import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

class MemorySecretStore implements SecretStore {
  final values = <String, String>{};
  @override
  Future<String?> read(String key) async => values[key];
  @override
  Future<void> write(String key, String value) async { values[key] = value; }
}

void main() {
  test('creates a stable identity and reuses it after reload', () async {
    final storage = MemorySecretStore();
    final first = await SecureIdentityStore(storage).loadOrCreate();
    final second = await SecureIdentityStore(storage).loadOrCreate();
    expect(first.deviceId, second.deviceId);
    expect(first.signingSeed, second.signingSeed);
    expect(first.deviceId, matches(RegExp(r'^[a-f0-9]{32}$')));
    expect(first.signingSeed, hasLength(32));
  });

  test('fails closed on partial identity rather than rotating it', () async {
    final storage = MemorySecretStore();
    storage.values['kitsunelink.identity.device-id.v1'] = '0123456789abcdef0123456789abcdef';
    expect(
      () => SecureIdentityStore(storage).loadOrCreate(),
      throwsA(isA<StateError>()),
    );
  });
}

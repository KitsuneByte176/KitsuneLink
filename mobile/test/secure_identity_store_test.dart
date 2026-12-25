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
    expect(storage.values.keys, ['kitsunelink.identity.record.v1']);
  });

  test('fails closed on a malformed identity record', () async {
    final storage = MemorySecretStore();
    storage.values['kitsunelink.identity.record.v1'] = '{"version":1,"deviceId":"bad"}';
    expect(() => SecureIdentityStore(storage).loadOrCreate(), throwsA(isA<StateError>()));
  });
}

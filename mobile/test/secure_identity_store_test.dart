import 'dart:convert';
import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

class MemorySecretStore implements SecretStore {
  final values = <String, String>{};
  @override
  Future<String?> read(String key) async => values[key];
  @override
  Future<void> write(String key, String value) async { values[key] = value; }
  @override
  Future<void> delete(String key) async { values.remove(key); }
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

  test('pins a peer key once and rejects key substitution', () async {
    final store = SecureIdentityStore(MemorySecretStore());
    final prefix = [0x30,0x2a,0x30,0x05,0x06,0x03,0x2b,0x65,0x70,0x03,0x21,0x00];
    final firstKey = [...prefix, ...List<int>.filled(32, 0x11)];
    final changedKey = [...prefix, ...List<int>.filled(32, 0x22)];
    expect(await store.pinPeerKeyAfterApproval('desktop-1', firstKey), isTrue);
    expect(await store.readPeerPin('desktop-1'), firstKey);
    expect(await store.pinPeerKeyAfterApproval('desktop-1', changedKey), isFalse);
    expect(await store.readPeerPin('desktop-1'), firstKey);
  });

  test('peer revocation removes the stored pin', () async {
    final store = SecureIdentityStore(MemorySecretStore());
    final key = [
      0x30,0x2a,0x30,0x05,0x06,0x03,0x2b,0x65,0x70,0x03,0x21,0x00,
      ...List<int>.filled(32, 0x33),
    ];
    await store.pinPeerKeyAfterApproval('desktop-2', key);
    await store.forgetPeer('desktop-2');
    expect(await store.readPeerPin('desktop-2'), isNull);
  });
}

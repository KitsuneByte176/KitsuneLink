import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_crypto.dart';

void main() {
  group('LTF2 cryptographic primitives', () {
    test('normalizes desktop pairing-code punctuation and case', () {
      expect(Ltf2Crypto.normalizePairingCode('abcde-fghij'), 'ABCDEFGHIJ');
      expect(Ltf2Crypto.normalizePairingCode(' AB12-xy '), 'AB12XY');
    });

    test('derives a 256-bit pairing key', () async {
      final a = await Ltf2Crypto.deriveCodeKey('ABCDE-FGHIJ');
      final b = await Ltf2Crypto.deriveCodeKey('abcdefghij');
      expect(a, hasLength(32));
      expect(a, b);
      expect(a.map((v) => v.toRadixString(16).padLeft(2, '0')).join(),
          '141f228701a31cae2ab8c1936c27275f942b3931404ebb66193fc8ef7b867cb5');
    });

    test('signs and verifies the exact transcript bytes', () async {
      final seed = List<int>.generate(32, (i) => i);
      final publicKey = await Ltf2Crypto.ed25519PublicKey(
        await Ltf2Crypto.signingKeyPairFromSeed(seed),
      );
      final transcript = List<int>.generate(73, (i) => (i * 7) & 0xff);
      final signature = await Ltf2Crypto.signTranscript(seed: seed, transcript: transcript);
      expect(publicKey, hasLength(44));
      expect(signature, hasLength(64));
      expect(await Ltf2Crypto.verifyTranscript(
        encodedPublicKey: publicKey, transcript: transcript, signature: signature,
      ), isTrue);
      expect(await Ltf2Crypto.verifyTranscript(
        encodedPublicKey: publicKey, transcript: [...transcript, 0], signature: signature,
      ), isFalse);
    });

    test('wraps and unwraps X25519 public keys in Java X.509 format', () async {
      final pair = await Ltf2Crypto.createEphemeralX25519();
      final raw = await Ltf2Crypto.x25519PublicKey(pair);
      final encoded = Ltf2Crypto.x25519X509(raw);
      expect(encoded, hasLength(44));
      expect(Ltf2Crypto.x25519RawFromX509(encoded), raw);
    });

    test('derives distinct client-to-server and server-to-client keys', () async {
      final codeKey = List<int>.generate(32, (i) => i);
      final shared = List<int>.generate(32, (i) => 255 - i);
      final transcript = List<int>.generate(32, (i) => i * 3);
      final c2s = await Ltf2Crypto.deriveDirectionKey(
        codeKey: codeKey, sharedSecret: shared, transcriptHash: transcript, direction: 'c2s',
      );
      final s2c = await Ltf2Crypto.deriveDirectionKey(
        codeKey: codeKey, sharedSecret: shared, transcriptHash: transcript, direction: 's2c',
      );
      expect(c2s, hasLength(32));
      expect(s2c, hasLength(32));
      expect(c2s, isNot(s2c));
    });

    test('AES-GCM uses counter nonces and rejects tampering', () async {
      final key = List<int>.generate(32, (i) => i);
      final plain = [1, 2, 3, 4, 5, 0, 255];
      final encrypted = await Ltf2Crypto.encryptFrame(key: key, counter: 0, plaintext: plain);
      expect(encrypted, hasLength(plain.length + 16));
      expect(await Ltf2Crypto.decryptFrame(
        key: key, counter: 0, ciphertextAndTag: encrypted,
      ), plain);
      final tampered = [...encrypted]..[0] ^= 1;
      await expectLater(
        Ltf2Crypto.decryptFrame(key: key, counter: 0, ciphertextAndTag: tampered),
        throwsFormatException,
      );
      await expectLater(
        Ltf2Crypto.decryptFrame(key: key, counter: 1, ciphertextAndTag: encrypted),
        throwsFormatException,
      );
    });

    test('X25519 peers derive the same shared secret', () async {
      final a = await Ltf2Crypto.createEphemeralX25519();
      final b = await Ltf2Crypto.createEphemeralX25519();
      final aSecret = await Ltf2Crypto.x25519SharedSecret(
        localKeyPair: a, remoteRawPublicKey: await Ltf2Crypto.x25519PublicKey(b),
      );
      final bSecret = await Ltf2Crypto.x25519SharedSecret(
        localKeyPair: b, remoteRawPublicKey: await Ltf2Crypto.x25519PublicKey(a),
      );
      expect(aSecret, bSecret);
    });
  });
}

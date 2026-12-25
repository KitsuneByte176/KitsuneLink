import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_wire.dart';

void main() {
  group('LTF2 handshake wire codec', () {
    test('round-trips Java modified UTF-8 identity fields', () {
      final hello = Ltf2Hello(
        id: 'phone-123',
        name: 'Dhruv\u0000 phone 🚀',
        nonce: List<int>.generate(16, (i) => i),
        ephemeralPublicKey: List<int>.filled(44, 0x11),
        encryption: true,
        signingPublicKey: List<int>.filled(44, 0x22),
      );
      final decoded = Ltf2Wire.parseHello(Ltf2Wire.encodeHello(hello));
      expect(decoded.id, hello.id);
      expect(decoded.name, hello.name);
      expect(decoded.nonce, hello.nonce);
      expect(decoded.ephemeralPublicKey, hello.ephemeralPublicKey);
      expect(decoded.encryption, isTrue);
      expect(decoded.signingPublicKey, hello.signingPublicKey);
    });

    test('uses a four-byte big-endian length for raw handshake messages', () {
      expect(Ltf2Wire.encodeRawMessage([1, 2, 3]), [0, 0, 0, 3, 1, 2, 3]);
    });

    test('rejects trailing and truncated hello data', () {
      final hello = Ltf2Hello(
        id: 'desktop',
        name: 'Desktop',
        nonce: List<int>.filled(16, 0),
        ephemeralPublicKey: List<int>.filled(44, 1),
        encryption: true,
        signingPublicKey: List<int>.filled(44, 2),
      );
      final encoded = Ltf2Wire.encodeHello(hello);
      expect(() => Ltf2Wire.parseHello([...encoded, 0]), throwsFormatException);
      expect(() => Ltf2Wire.parseHello(encoded.sublist(0, encoded.length - 1)), throwsFormatException);
    });

    test('rejects invalid public key lengths before writing', () {
      final hello = Ltf2Hello(
        id: 'desktop',
        name: 'Desktop',
        nonce: List<int>.filled(16, 0),
        ephemeralPublicKey: [1],
        encryption: true,
        signingPublicKey: List<int>.filled(44, 2),
      );
      expect(() => Ltf2Wire.encodeHello(hello), throwsArgumentError);
    });
  });
}

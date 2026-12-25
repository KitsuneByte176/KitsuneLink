import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/ltf2.dart';

void main() {
  group('LTF2 source-verified constants', () {
    test('identifies the desktop protocol magic', () {
      expect(Ltf2.magic, [0x4c, 0x54, 0x46, 0x32]);
      expect(String.fromCharCodes(Ltf2.magic), 'LTF2');
    });

    test('matches desktop frame and pairing parameters', () {
      expect(Ltf2.maxFrameBytes, 4 * 1024 * 1024);
      expect(Ltf2.jsonFrameType, 1);
      expect(Ltf2.dataFrameType, 3);
      expect(Ltf2.endFrameType, 4);
      expect(Ltf2.pbkdf2Iterations, 120000);
      expect(Ltf2.pairingSaltUtf8, 'LANTransfer-pairing-v1');
    });
  });
}

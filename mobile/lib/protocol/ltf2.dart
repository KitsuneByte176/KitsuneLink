/// Conservative, source-verified constants for the desktop LTF2 protocol.
///
/// This file intentionally does not implement authentication or encryption.
/// Those must be implemented against SecureChannel.java and cross-tested
/// before the mobile app is allowed to pair or transfer data.
abstract final class Ltf2 {
  static const magic = <int>[0x4c, 0x54, 0x46, 0x32]; // LTF2
  static const maxFrameBytes = 4 * 1024 * 1024;
  static const jsonFrameType = 1;
  static const dataFrameType = 3;
  static const endFrameType = 4;
  static const pbkdf2Iterations = 120000;
  static const pairingSaltUtf8 = 'LANTransfer-pairing-v1';
  static const readTimeoutSeconds = 15;
  static const establishedSocketTimeoutSeconds = 60;
}

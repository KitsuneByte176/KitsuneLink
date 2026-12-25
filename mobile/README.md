# KitsuneLink Mobile (Flutter)

This is the native Android/iOS application workspace. It is a first-party Flutter client, not a WebView wrapper.

## Current status

M0 foundation only:
- Flutter application shell.
- Passive discovery of desktop KitsuneLink broadcasts on UDP 45454, with malformed-packet and metadata-bound tests.
- Stable mobile device ID and Ed25519 seed stored as a single record using Android encrypted secure storage / iOS Keychain through `flutter_secure_storage`.
- Secure peer-key pin storage rejects silent key substitution and supports explicit pin removal/revocation.
- Source-verified LTF2 constants, Java modified-UTF handshake encoding, hello parsing, and wire-format regression tests.
- Secure LTF2 handshake, peer-key approval/pinning, encrypted session frames, transfers, and file access are not enabled yet.

Do not use this scaffold to connect to untrusted devices. The UI deliberately does not expose a connect action until protocol interoperability is implemented and tested.

## Development

Install Flutter stable. Generate the native platform folders once, then from this directory run:

```sh
flutter create . --platforms=android,ios --project-name kitsunelink_mobile
flutter pub get
dart format lib test
flutter analyze
flutter test
```

Android builds require the Android SDK. iOS builds require macOS, Xcode, and Apple signing setup for device distribution.

## Security implementation gates

The mobile client must match `engine/src/lt/net/SecureChannel.java` byte-for-byte at the protocol boundary. It must implement PBKDF2-HMAC-SHA256 pairing proof, X25519, Ed25519 transcript signatures, direction-separated AES-256-GCM framing and counters, peer-key pinning, one-time-code semantics, permissions, revocation, and resume. Never substitute an unauthenticated transport or store private identity material in preferences.

The constants in `lib/protocol/ltf2.dart` are copied from the current engine source and covered by tests. They are not a complete protocol implementation.

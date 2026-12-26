# KitsuneLink Mobile (Flutter)

This is the native Android/iOS application workspace. It is a first-party Flutter client, not a WebView wrapper.

## Implemented foundation

- Flutter application shell and passive desktop discovery on UDP 45454.
- Stable mobile device ID and Ed25519 seed stored using Android encrypted secure storage / iOS Keychain through `flutter_secure_storage`.
- Peer identity pin storage rejects silent key substitution and supports explicit removal.
- Java-compatible LTF2 hello codec, including modified UTF-8 and length-prefixed messages.
- LTF2 cryptographic primitives: PBKDF2-HMAC-SHA256, Ed25519 transcript signatures, X25519 agreement, HMAC pairing proofs and directional keys, AES-256-GCM frame encryption.
- Client-side LTF2 handshake and encrypted frame session, with first-contact approval callback and key pinning after successful server signature.
- Encrypted JSON frame helpers for the existing request/response protocol.
- Initial phone-to-desktop sender for multiple selected files, including SHA-256 metadata, encrypted data frames, desktop accept/decline handling, and the desktop's existing partial-file resume responses.
- Unit tests for discovery, identity storage, peer pinning, wire codec and crypto primitives.
- CI workflow builds an Android debug APK and an unsigned iOS simulator app, and runs Dart analysis/tests.

## Not yet release-complete

The app is not yet a complete file-transfer client. The remaining work includes:

- Interoperability tests against the Java engine using real client/server sockets and fixed cross-language test vectors. Do not treat matching-looking code as proof of wire compatibility.
- Complete mobile operation layer: the current sender covers selected files to desktop, but phone-side receiving, folder upload, cancellation, queue priority, clipboard and remaining permission/revocation UX still need implementation.
- Native file picker / destination handling, Android foreground-service and iOS background-transfer constraints, notifications, and lifecycle recovery.
- Android multicast-lock and iOS local-network permission behavior on physical devices.
- App signing, release packaging, store metadata, privacy disclosures and physical-device testing on supported OS versions.

The mobile UI currently exposes a test-build phone-to-desktop file-send flow. It must not be treated as release-ready until the Java/Dart handshake and full transfer have passed automated real-socket interoperability tests and physical Android/iPhone testing. Discovery is untrusted metadata, not authentication.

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

## Protocol security requirements

The mobile client must match `engine/src/lt/net/SecureChannel.java` byte-for-byte at the protocol boundary. It must preserve PBKDF2 pairing proof, transcript signatures, one-time-code reservation/confirmation, peer-key pinning, direction-separated encrypted frames/counters, permissions, revocation and resume. Never substitute an unauthenticated transport or store private identity material in preferences.

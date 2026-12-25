# KitsuneLink Mobile Apps — Android and iOS Roadmap

## Product decision

KitsuneLink will provide installable Android and iOS applications in addition to its existing mobile-browser interface. The mobile apps are first-class clients, not wrappers around the phone web page.

## Recommended implementation

Use Flutter/Dart for one shared Android/iOS UI and application layer. Keep platform-specific integrations behind narrow adapters:
- Android: Android Keystore, Storage Access Framework, Android photo/file picker, notification and background-transfer facilities where permitted.
- iOS: Keychain, document picker, Local Network privacy permission, background URLSession where suitable, and user-visible background-task limitations.
- Shared: device discovery, pairing UX, transfer queue, resumable transfer state, history, settings, themes, and diagnostics.

The existing Java engine remains the desktop transfer host. The mobile app connects directly over the local network and must interoperate with the existing KitsuneLink engine.

## Security and protocol requirements

Do not weaken or bypass the existing LTF2 SecureChannel protocol. The mobile client must implement and test the compatible handshake and frame format:
- Pairing-code PBKDF2-HMAC-SHA256 derivation with the exact existing normalization, salt, and iteration count.
- X25519 ephemeral key agreement.
- Ed25519 device identity signatures and pinned identity keys.
- Direction-separated AES-256-GCM frame encryption and existing frame counters/types/limits.
- One-time pairing-code reservation/confirmation semantics and peer identity checks.
- Permission enforcement, revocation, and fail-closed behavior.

Use Android Keystore and iOS Keychain for persistent private identity material. Never store pairing codes, private keys, or session secrets in ordinary preferences, logs, crash reports, or command-line arguments.

Before enabling real transfers, create protocol test vectors and cross-implementation tests against the Java engine. Include wrong-code, changed-key, replay/counter, malformed-frame, revoked-peer, oversized-frame, disconnect, and resume cases. Do not claim interoperability until Android and iOS clients have passed these tests against the desktop engine.

## Mobile app scope

### M0 — Architecture and protocol compatibility
- Flutter project structure, supported SDK/toolchain versions, app identifiers, and CI.
- Document the current engine API and LTF2 wire protocol from source.
- Protocol test vectors and a Dart implementation plan.
- LAN discovery and connection UX design, including manual host entry fallback.

### M1 — Secure pairing and identity
- Generate and persist a stable mobile device identity.
- Pair with a desktop using existing pairing-code flow.
- Display and verify peer fingerprints; support revocation and re-pairing.
- Store secrets only in OS-backed secure storage.

### M2 — Core transfers
- Send files and receive files with progress, cancellation, and history.
- Resumable uploads/downloads with server-confirmed offsets and restart recovery.
- Use native document/file pickers and platform-safe destination handling.
- Enforce per-device permissions and safe filename/path handling.

### M3 — Mobile experience
- Device list, QR/manual connection, transfer queue, history, notifications, settings, themes, and accessibility.
- Background/foreground behavior that respects Android and iOS lifecycle rules.
- Clear explanation when the OS suspends or restricts background transfers.

### M4 — Additional capabilities
- Clipboard sharing only with explicit opt-in and platform permission.
- Share browsing/download, voice notes, drawing, and other capabilities only where the OS APIs and permissions support them.
- Diagnostics and speed test with clear measurement limitations.

## Platform support and release gates

- Android: build and test installable APK; prepare signed AAB for Play distribution.
- iOS: build and test on physical iPhone; prepare signed archive for TestFlight/App Store distribution. iOS builds require macOS/Xcode and Apple signing credentials.
- CI: Flutter format/analyze/tests on Linux; Android build on Linux; iOS simulator/build validation on macOS.
- Manual release gates: physical Android and iPhone LAN discovery, pairing, transfer, interruption/resume, permission prompts, background/foreground behavior, upgrade, and data preservation.
- Publish neither mobile store package until security, interoperability, privacy disclosures, signing, and platform tests pass.

## Important constraints

- iOS and Android impose different background execution and local-network permission rules. Do not promise unrestricted background transfers; implement platform-correct behavior and explain pauses/restarts.
- The existing browser-based phone interface remains available as a fallback while native apps are developed.
- Desktop Windows, macOS, and Linux builds remain independently supported and tested.
- No mobile app implementation or store readiness is implied by this roadmap document alone.

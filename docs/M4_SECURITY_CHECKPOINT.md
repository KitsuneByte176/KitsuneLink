# KitsuneLink M4 — Security foundation checkpoint

## Implemented in this checkpoint

- A persistent Ed25519 device signing keypair is generated on first launch and stored with the existing configuration.
- Existing M3 device IDs and settings are retained; the identity key is added without replacing the configuration.
- The configuration file and security audit log are restricted to owner read/write on POSIX filesystems where supported.
- Handshakes now use protocol marker `LTF2`, exchange Ed25519 public keys, and sign the complete ordered handshake transcript.
- Both sides verify the remote signature after pairing-code proof. This binds the advertised device ID, device name, ephemeral X25519 key, encryption preference, and identity public key to the authenticated handshake.
- A peer's first public key is pinned only after successful pairing-code authentication. Later key changes are rejected.
- SHA-256 fingerprints are exposed in local device and peer API data.
- Security events currently recorded include first-time key pinning, unexpected key changes, authentication failures, and device revocation.
- Existing X25519 key agreement and AES-GCM frame encryption remain in place.

## Compatibility and migration

The M4 handshake marker is `LTF2`. M3 clients and servers do not speak this handshake and must be upgraded together; the connection fails closed rather than silently falling back to the unsigned M3 handshake. Existing configuration, peer IDs, and pairing records are retained. A known M3 peer receives its first identity-key pin after a successful M4 authenticated connection.

## Security limitations still open

This is a security foundation checkpoint, not completion of all M4 requirements.

- Private keys are stored in the configuration file, protected by filesystem permissions where supported. Integration with Windows DPAPI, macOS Keychain, and Linux Secret Service/libsecret is not implemented yet.
- A first-time fingerprint is TOFU (trust on first use): it is pinned after pairing-code authentication. An out-of-band fingerprint confirmation UI is still required to defend against a compromised pairing workflow.
- Granular permissions now separate incoming file receive, shared-folder browsing, shared-file download, sync upload, clipboard, and sync deletion. Existing M3 profiles migrate by inheriting download from browse and upload from receive.
- Per-share folder allowlists and a separate remote sync-job creation permission remain outstanding.
- Pairing-session expiry, attempt-level audit detail, QR pairing, and a user-facing trusted-device fingerprint verification flow remain outstanding.
- Cross-platform physical-device testing is still required.

## Verification performed

- `engine/build.sh` — passed.
- `engine/test/run-regressions.sh` — passed, including `DeviceIdentityRegression` and `PeerPermissionRegression`.
- `engine/test/run-network-regressions.sh` — passed.
- `engine/test/run-recovery-regressions.sh` — passed.
- Desktop JavaFX package build — not verified; Maven is not installed in the available build environment.

All tests were executed in the available Linux environment with Java 17. These results do not establish Windows, macOS, Android, or physical multi-device compatibility.

## Follow-up work in this checkpoint

- Added independent `allowDownload` and `allowUpload` device permissions.
- Enforced download permission for shared-file reads and sync reads.
- Enforced upload permission for sync writes, directory creation, and sync deletion (with the separate delete permission still required for destructive operations).
- Exposed the new permissions in the desktop device profile editor and API state.
- Added a regression test for M3 permission migration, independent permission changes, persistence across restart, and profile serialization.


## Additional hardening in the follow-up checkpoint

- Re-apply owner-only POSIX permissions (`0600`) to the configuration file and security audit log on every startup, including upgrades where the files already existed. Symbolic links are not chmod-followed by this helper.
- Validate that the persisted Ed25519 public and private keys are a matching pair before accepting the local device identity. A mismatch now fails startup closed instead of presenting an identity that cannot authenticate correctly.
- Extend `DeviceIdentityRegression` to verify owner-only config permissions on POSIX filesystems and rejection of a mismatched stored keypair.

## Follow-up verification

- `engine/build.sh` — passed.
- `engine/test/run-regressions.sh` — passed.
- `engine/test/run-network-regressions.sh` — passed.
- `engine/test/run-recovery-regressions.sh` — passed.
- Maven availability — not present in this environment; JavaFX desktop packaging remains unverified.

## Remaining M4 work

This follow-up does not complete M4. OS-native key protection (DPAPI/Keychain/Secret Service), per-share allowlists, remote sync-job creation permission, pairing expiry and rate limiting, and an out-of-band fingerprint confirmation UI remain open. On Windows and macOS, native ACL/credential-store validation is still required.


## 0.5.2 follow-up — per-share device access control

- Added persistent per-share device allowlists. A share can be restricted to an explicit set of paired device IDs; an empty allowlist preserves the legacy-compatible all-paired-devices behavior.
- Filtered restricted shares from remote share discovery.
- Enforced the allowlist again at the resource resolver for directory listing, metadata lookup, and file reads, so hiding a share from discovery is not the only control.
- Added `POST /api/shares/permissions` with `{ "name": "Share name", "allowedPeers": ["device-id"] }`. Passing an empty array removes the restriction. The local `/api/state` share data exposes `allowedPeers` and `peerAllowlistRestricted`.
- Added `ShareAllowlistRegression` for default compatibility, allow/deny behavior, clearing the restriction, and persistence across restart.

### 0.5.2 verification

- `engine/build.sh` — passed.
- `engine/test/run-regressions.sh` — passed, including the new share allowlist regression.
- `engine/test/run-network-regressions.sh` — passed.
- `engine/test/run-recovery-regressions.sh` — passed.
- JavaFX desktop packaging and Windows/macOS/Android physical-device testing remain unverified.

### Remaining M4 requirements

- OS-native private-key protection (Windows DPAPI, macOS Keychain, Linux Secret Service).
- Pairing-session expiry and stronger per-attempt throttling/audit detail.
- Out-of-band fingerprint confirmation UI.
- Separate remote sync-job creation permission, if/when remote job creation is exposed as a protocol operation.
- Desktop UI for editing per-share allowlists.
- Cross-platform ACL and credential-store verification.


## 0.5.3 follow-up — explicit fingerprint verification and access controls

- Added a local API action that marks a pinned peer fingerprint as independently verified only when the owner submits the matching SHA-256 fingerprint. Comparisons are normalized and constant-time; mismatches are audited and never change trust state.
- Added persistent verification state and timestamp to peer configuration and exposed verification status in peer state.
- Added a device-profile UI flow to compare and verify a peer fingerprint out of band.
- Added a shared-item access editor to the desktop Shares tab. It lists currently paired, non-revoked devices and updates the existing per-share allowlist API.
- Improved pairing failure handling: per-IP failure state is bounded, attempts are audited with source IP and attempt number, throttling is explicitly audited, and rejection delay increases with repeated failures. Unauthenticated handshake sockets already have a 60-second read timeout and are covered by bounded server session capacity.
- Added regression coverage for correct and incorrect fingerprint verification and persistence across restart.

### 0.5.3 verification

- `bash engine/build.sh` — passed (Java 17 engine build).
- `bash engine/test/run-regressions.sh` — passed.
- `bash engine/test/run-network-regressions.sh` — passed.
- `bash engine/test/run-recovery-regressions.sh` — passed.
- Desktop Maven build — not run: Maven and JavaFX dependencies are unavailable in this environment. Desktop UI changes therefore still require a real desktop build.

### M4 items still requiring external platform integration or verification

- Native private-key storage is not yet integrated: Windows DPAPI, macOS Keychain, and Linux Secret Service/libsecret remain open. Current private-key persistence relies on owner-only POSIX config-file permissions where supported; that is not an adequate substitute for native credential storage on every platform.
- Windows/macOS ACL and credential-store validation, plus Android credential-storage design, require platform-specific builds and testing.
- QR pairing is optional roadmap work, not a blocker for the M4 security foundation.
- Sync-job creation is currently a loopback/local desktop API action, not a remote protocol operation; therefore there is no remote sync-job-creation permission to enforce until such a protocol operation is introduced.
- Full physical-device testing across Windows, Linux, macOS, and Android remains outstanding.

**Status: M4 is substantially hardened but is not declared complete until native credential protection and platform verification are completed.**

## 0.5.4 follow-up — native credential-store integration

- Added an OS credential-store adapter for Linux Secret Service (`secret-tool`), macOS Keychain (Security.framework through the Swift runtime), and Windows DPAPI CurrentUser protection.
- On systems where the platform helper is available, the Ed25519 PKCS#8 private key is stored outside `config.json`; only the public key remains in configuration.
- Existing installations migrate the private key into the native store on first startup without changing the device identity or fingerprint.
- The adapter transports secret bytes over standard input/output rather than command-line arguments.
- If a previously established identity has a public key but its private key is missing from both the native store and legacy configuration, startup fails closed rather than silently generating a replacement identity.
- Systems without the relevant native helper retain the legacy owner-only configuration-file fallback. This fallback is explicitly not equivalent to native credential storage.

### 0.5.4 verification

- Java 17 engine compilation — passed.
- Full engine regression suite — passed, including identity persistence, mismatch rejection, fingerprint verification, and missing-private-key fail-closed behavior.
- Network regression suite — passed.
- Recovery regression suite — passed.
- Native credential adapter regression suite — passed against a local `secret-tool` test double, validating stdin/stdout transport, persistence, migration, and restart behavior. The actual Secret Service daemon is not installed in this environment, so a real DBus-backed store was not exercised. Windows DPAPI and macOS Keychain paths require native-platform execution and remain unverified. Desktop Maven/JavaFX packaging and physical-device testing also remain external verification items.

## 0.5.5 security hardening follow-up

- Corrected Linux Secret Service empty-store handling: `secret-tool lookup`'s non-zero no-match response is treated as an absent item, then the first-launch write is attempted. If the Secret Service daemon is unavailable, new installations retain the documented owner-only config fallback; established identities without a recoverable private key still fail closed.
- Hardened native credential helper process handling: stderr is discarded to prevent pipe deadlocks and secret/host details leaking into logs, stdout is bounded, and helper execution has a 15-second timeout with forced process cleanup.
- Hardened `config.json` loading against symbolic-link paths and changed config saves to use unique temporary files rather than a predictable `config.json.tmp` path.
- Hardened `security.log` appends against symbolic-link redirection using `NOFOLLOW_LINKS`.
- Expanded security audit events to include local pairing-code rotation, saved peer pairing-credential changes, forgotten/revoked devices, and per-share access-list changes.
- Added regression coverage for empty Linux credential stores, noisy helper stderr, safe fallback for new installs, fail-closed recovery for established identities, config/audit symlink handling, and rejection of the legacy `LTF1` handshake marker.
- Pairing handshake reads are bounded by the existing 15-second socket timeout; authenticated idle sessions use a 60-second read timeout. The pairing code itself remains reusable until manually rotated so already-paired devices can reconnect; the time-bounded unit is the handshake session, not the long-lived pairing credential.

### 0.5.5 verification

- Java 17 engine compilation — passed.
- Full engine regression suite — passed.
- Native credential helper regression suite — passed using a local `secret-tool` test double (including empty-store and noisy-stderr cases).
- TCP integration regression — passed, including legacy handshake rejection, wrong-code rejection, revocation, bounded sessions, and clean shutdown.
- Recovery regression suite — passed, including interrupted folder-pull recovery and permission revocation.
- Actual DBus Secret Service, Windows DPAPI, macOS Keychain, JavaFX packaging, and physical-device tests remain external verification requirements.

**M4 implementation status:** The desktop-engine implementation and available Linux regression coverage now cover the defined M4 requirements. This is not a cross-platform security certification: actual native credential-store behavior and OS ACLs still require execution on Windows, macOS, and a Linux desktop session with Secret Service.

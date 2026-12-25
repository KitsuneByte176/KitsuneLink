# M15 — Security, performance and validation (0.15.0)

## Scope

M15 is a validation and hardening checkpoint, not a claim of completed real-device certification. It preserves the M14 upgrade/profile behavior and validates the engine's security boundaries and bounded runtime behavior with repeatable regression suites.

## Completed checks

- Full engine regression suite: encrypted file/folder transfers, transfer protocol bounds and declared totals, symlink-safe paths/configuration, peer permissions/revocation, device identity and audit behavior, startup rollback, bounded worker shutdown, diagnostics history, configuration migration/recovery, and encrypted two-engine sync/restart persistence.
- TCP integration regression: incorrect pairing code rejection, revoked-device rejection, bounded sessions, and socket closure on stop.
- Native credential-store regression using a controlled fake Secret Service helper: secret round-trip, noisy-stderr handling without deadlock, unavailable-store fallback for a new identity, and fail-closed behavior for an established identity.
- Java 17-compatible engine compilation and executable JAR build.
- Source release preflight, version consistency, archive integrity, and SHA-256 verification.

## Test environment and limits

- Local validation ran on Linux with OpenJDK 21. Compilation targets Java 17.
- The native credential-store tests use a fake helper; they do not certify GNOME Secret Service, macOS Keychain, or Windows DPAPI on physical systems.
- No physical multi-device LAN soak test, packet-loss test, power-loss test, or sustained throughput benchmark was available in this environment.
- Native app-image creation and interactive JavaFX validation require Maven/JavaFX and platform runners. Those results must come from the configured CI matrix and real devices; they are not inferred from engine tests.

## Release boundary

M15 improves confidence in the security and regression baseline. It does not certify production readiness or replace M16's final documentation/release-candidate review and external platform verification.

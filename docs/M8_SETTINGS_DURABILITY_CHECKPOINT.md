# M8 — Transactional Settings Persistence (0.8.2)

## Delivered

- Settings persistence failures are no longer silently swallowed; callers receive a clear `IllegalStateException`.
- Config retains a snapshot of the last successfully persisted settings. A failed write restores that snapshot in memory.
- The previous on-disk configuration is preserved when a temporary write or replacement fails.
- Temporary files are removed in the failure path.
- A package-private writer boundary allows deterministic failure injection without changing the public configuration API.
- `ConfigRecoveryRegression` verifies injected write failure, in-memory rollback, unchanged on-disk bytes, temporary-file cleanup, corrupt backup preservation, restart recovery, and symlink rejection.

## Verification

- `bash engine/build.sh`: passed on Java 17.
- `bash engine/test/run-regressions.sh`: passed, including startup-failure policy, config failure injection, device identity, transfer, permission, diagnostics, and two-engine sync regressions.
- Maven/JavaFX desktop compilation, Windows/Linux launch smoke tests, and real user-data upgrade testing: not verified here.

## Notes

M8 improves local settings durability. It does not claim protection against storage hardware failure, filesystem corruption, or power-loss behavior on every filesystem. Those require platform-specific testing.

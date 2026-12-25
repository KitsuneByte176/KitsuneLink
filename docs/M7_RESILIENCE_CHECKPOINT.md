# M7 — Resilience and Recovery (0.8.1)

## Delivered

- Preserve malformed `config.json` before recovering defaults; abort if the original cannot be preserved.
- Unique owner-only temporary settings files, atomic replacement where supported, and a safe replacement fallback.
- Reject symbolic-link configuration paths.
- Required built-in feature startup failures abort startup and roll back previously started features and services.
- Tray and external extension failures are isolated as optional failures and do not prevent core startup.
- Regression coverage: configuration recovery and symlink safety; required/optional feature failure injection and rollback.

## Verification

- `bash engine/build.sh`: passed.
- `bash engine/test/run-regressions.sh`: passed, including `StartupFailurePolicyRegression` and `ConfigRecoveryRegression`.
- JavaFX/Maven package and Windows/Linux desktop launch smoke tests: not verified in this environment.

## Remaining release gates

Cross-platform desktop packaging/launch, migration against representative 0.7.x user homes, and final security review remain outstanding.

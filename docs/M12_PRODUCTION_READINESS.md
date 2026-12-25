# M12 — Production readiness foundation (0.12.0)

## Delivered

- Synchronized the engine API and JavaFX Maven project version at `0.12.0`.
- Expanded GitHub Actions coverage so the engine regression suite and JavaFX compile/package job are defined for Ubuntu, Windows, and macOS runners.
- Added a release source preflight that checks Java tooling, version consistency, required launch/build/test files, shell syntax, and the declared three-platform CI matrix.
- Added the preflight as a dedicated CI job.

## Verification

Run `bash scripts/release-preflight.sh`, `bash engine/build.sh`, and `bash engine/test/run-regressions.sh` from the project root.

The workflow definitions are committed as source, but this local checkpoint cannot claim hosted GitHub Actions results. Native OS credential providers, actual JavaFX desktop launch, physical LAN transfers, and platform-specific packaging still require their respective runners/devices.

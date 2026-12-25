# M16 — Final release candidate (1.0.0)

## Release contents

- Engine and JavaFX desktop project versions synchronized at `1.0.0`.
- CI native app-image artifact names synchronized at `1.0.0`.
- Existing M11–M15 security, transfer, recovery, diagnostics, portability and upgrade work retained.
- Source preflight and engine regression runner are the local release gates.

## Reproducible local checks

From the repository root:

```bash
bash scripts/release-preflight.sh
bash engine/build.sh
bash engine/test/run-regressions.sh
```

The engine targets Java 17 bytecode. A JDK 17 or newer is required. The JavaFX desktop build requires Maven 3.9+ and JavaFX dependency resolution.

## Upgrade procedure

1. Exit KitsuneLink on every device.
2. Back up the complete data directory: the existing `~/.lantransfer` directory or the path configured with `KITSUNELINK_HOME` / `LANTRANSFER_HOME`.
3. Preserve the backup until the upgraded application has been launched and existing identity, paired devices, shares, sync roots and settings have been checked.
4. Install/launch the platform app-image. Keep the previous application bundle available until smoke tests pass.
5. For rollback, close the new application and restore both the previous application bundle and the matching data-directory backup.

## Required external release gates

This repository checkpoint does not establish that the following have passed:

- Hosted GitHub Actions matrix on Windows, macOS and Linux.
- JavaFX desktop compilation and launch on all three operating systems.
- Native app-image launch, OS integration, firewall behavior and credential-store behavior on physical systems.
- Signed installers/notarization and a tested automatic-update mechanism.
- Multi-device LAN soak tests under packet loss, sleep/wake, network changes and power interruption.
- Sustained throughput, memory and CPU benchmarks on representative hardware.

Do not advertise the build as fully production-certified until these gates are run and their logs are attached to the release. M16 is the 1.0.0 source release candidate and final planned milestone, with the external certification items clearly outstanding.

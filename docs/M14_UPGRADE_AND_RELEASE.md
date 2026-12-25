# M14 — Upgrade safety and release candidate handoff (0.14.0)

## Delivered

- Synchronized engine and desktop versions at `0.14.0`.
- Fixed the engine CLI profile resolver to honor `--home` first, then `KITSUNELINK_HOME`, then the legacy `LANTRANSFER_HOME`, and finally the existing `~/.lantransfer` location. This now matches the desktop launcher's precedence and avoids silently creating a second profile during a CLI/desktop transition.
- Added `MainHomeRegression` to verify explicit override precedence, preferred/legacy environment compatibility, and preservation of the default legacy profile path.
- Added a release manifest generator that records version, OS, architecture, file count and per-file SHA-256 checksums for each native app-image.
- CI app-image artifacts are now versioned `0.14.0` and include `release-manifest.json` plus `SHA256SUMS.txt`.

## Upgrade guidance

1. Close KitsuneLink before replacing an existing application bundle.
2. Back up the existing `.lantransfer` directory (or the configured `KITSUNELINK_HOME`/`LANTRANSFER_HOME` directory) before upgrading.
3. Install/launch the new app-image. Do not delete the old data directory; the legacy default remains intentionally supported.
4. Confirm the existing device identity, paired devices, shares, sync roots and settings are present before removing any backup.
5. To roll back, close the app and restore the backed-up data directory together with the previous application bundle.

The config-upgrade regression already exercises legacy config migration, device identity preservation, shares, peer profiles, revocations, safe defaults, and unknown extension-field retention. M14 adds explicit CLI data-directory resolution coverage.

## Release boundary

M14 produces platform-specific app-image bundles in CI; these are not signed installers, do not auto-update an existing installation, and do not prove native credential-store integration. CI must complete successfully and the app-images must be launched and tested on real Windows, macOS and Linux devices before declaring 1.0 production-ready.

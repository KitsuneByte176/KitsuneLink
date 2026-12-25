# M17 changes (1.0.1)

## Changed files
- `desktop/src/main/java/lt/fx/EngineProcess.java` — launch without `--watch-stdin`; no longer stops detached engine on UI shutdown.
- `desktop/src/main/java/lt/fx/LanTransferApp.java` — close hides the window by default; supports quit mode.
- `desktop/src/main/java/lt/fx/MainWindow.java` — background preference, authenticated complete-quit action, recovery status.
- `desktop/src/main/java/lt/fx/DesktopTabs.java` — Settings checkbox and explicit complete-quit button.
- `engine/src/lt/Engine.java` — patch version 1.0.1 (existing authenticated shutdown endpoint retained).
- `desktop/pom.xml`, `release-manifest.json`, `.github/workflows/build.yml` — patch version/artifact names 1.0.1.
- `README.md` — Diagnostics shortcut and M17/theme notes.
- `docs/M17_BACKGROUND_ENGINE.md` — M17 checkpoint and limitations.

## Verified

- Engine regression suite: see validation log in this package.
- Release preflight: see validation log in this package.

## Not verified

- JavaFX desktop compilation/launch.
- Simultaneous first-launch race prevention, tray quit, incoming prompt queue, DesktopTabs split, file tickets, one-time pairing codes. These requested items remain outstanding and are not claimed as implemented.

### JavaFX files changed but not compiled
- `desktop/src/main/java/lt/fx/EngineProcess.java`
- `desktop/src/main/java/lt/fx/LanTransferApp.java`
- `desktop/src/main/java/lt/fx/MainWindow.java`
- `desktop/src/main/java/lt/fx/DesktopTabs.java`

Maven (`mvn`) and a JavaFX SDK installation were unavailable, so these four modified JavaFX desktop files were not compiled or launched. `engine/src/lt/Engine.java` was compiled as part of the engine build and regression suite.


## Native installer pipeline (packaging work)

- Added `scripts/package-native.sh` and a Windows batch entry point for host-native `jpackage` installers.
- Added CI builds for Windows EXE, Debian/Ubuntu DEB, and macOS DMG packages, with per-artifact SHA-256 files.
- Added tag-triggered GitHub Release publishing and `docs/PACKAGING.md` with install/build guidance.
- This source-side packaging pipeline has not been run end-to-end in this environment: Maven installation timed out, so no installer binary is claimed as locally built or tested. CI must pass on all three operating systems before publishing.

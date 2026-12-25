# M17 — 1.0.1 Background engine and desktop reliability

## Implemented

- Desktop-launched engine no longer uses `--watch-stdin`; closing the UI no longer closes its stdin to terminate the engine.
- Closing the main window hides it by default. The default-on background preference is stored in the existing Java Preferences appearance node, separate from the engine config schema.
- Settings exposes an explicit “Quit KitsuneLink completely” action that calls the existing authenticated `POST /api/shutdown` endpoint.
- Engine connection status clears to “Connected” on recovery and reports retrying during failure, with restart guidance after 30 seconds.
- Version metadata and CI artifact names are synchronized to 1.0.1.

## Compatibility

- Engine API and secure-channel protocol unchanged.
- `~/.lantransfer` and `config.json` schema unchanged.
- Existing api.json attach and stale-file validation logic retained.

## Not verified / outstanding

- Cross-process startup locking against two simultaneous first launches is not yet implemented.
- Tray-menu quit integration is not yet implemented.
- Incoming-transfer prompt queue/badge/status indicator refactor is not yet implemented.
- DesktopTabs nested tab classes have not yet been split into separate source files; Sync formatting refactor remains outstanding.
- Single-use remote-file tickets and one-time pairing codes are not yet implemented.
- JavaFX compilation and launch were not verified because Maven/JavaFX availability is not established in this environment.
- No UI/display tests were run.

## Desktop compile status

Maven (`mvn`) and a JavaFX SDK installation were unavailable. The following modified JavaFX source files were therefore not compiled or launched: `desktop/src/main/java/lt/fx/EngineProcess.java`, `desktop/src/main/java/lt/fx/LanTransferApp.java`, `desktop/src/main/java/lt/fx/MainWindow.java`, and `desktop/src/main/java/lt/fx/DesktopTabs.java`. The engine source compiled through `engine/build.sh` and the engine regression suite.

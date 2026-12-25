# KitsuneLink 0.6.3 — M5 Desktop Experience Checkpoint

## Dashboard improvements

- Responsive metric cards for online devices, paired devices, active transfers, and configured sync jobs.
- Live activity combines incoming transfer requests, active transfers, and sync jobs from engine state.
- Each live activity row carries its destination: double-clicking or pressing Enter/Space on transfer requests/transfers opens Transfers; doing so on a sync job opens Sync.
- Recent transfers open History by double-click or Enter/Space.
- Dashboard activity lists expose accessible descriptions for assistive technology.
- Empty-state guidance and direct navigation actions remain available.
- Existing M1–M4 engine, protocol, and desktop workspaces are preserved.

## Verification performed

- Engine rebuilt with the included Java 17 build script.
- Full engine regression suite run for this checkpoint.
- JavaFX desktop build and interactive UI smoke test were not run: Maven and JavaFX dependencies are not installed in the build environment.
- Native credential stores and OS ACLs still require execution on their respective target operating systems.

## M5 release gates still open

1. Build and launch the JavaFX desktop application on supported desktop operating systems.
2. Exercise incoming requests, dashboard navigation, and all workspaces with live engine data.
3. Verify keyboard navigation, screen-reader behavior, window resizing, and light/dark themes on actual JavaFX runtimes.
4. Verify notifications, transfer queue controls, and backup/restore workflows end to end.
5. Run Windows, macOS, and Linux integration tests.

This is an M5 development checkpoint, not an M5 completion declaration.

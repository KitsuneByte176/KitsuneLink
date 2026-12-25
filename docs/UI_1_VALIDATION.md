# UI-1 validation — 1.0.0 UI foundation

## Implemented

- Formalized the professional light/dark design language in both JavaFX stylesheets.
- Added consistent workspace, sidebar, navigation, card, button, field, focus, and status treatments while retaining existing style-class names.
- Implemented System appearance resolution: Windows personalization registry, macOS appearance preference, and common Linux GTK/terminal environment hints.
- Added a deterministic dark fallback and `-Dkitsunelink.theme=light|dark` override for test/support scenarios.
- New installations default to System; an existing saved `theme` preference is preserved.
- Added design-system documentation.

## Verification performed

- `engine/test/run-regressions.sh`: all 21 engine regression programs passed.
- ThemeManager Java 17 regression: explicit light, explicit dark, system override, and platform fallback passed.
- `scripts/release-preflight.sh`: PASS; version 1.0.0 and Linux/Windows/macOS CI definitions detected.

## Not verified in this environment

- Full JavaFX desktop compilation and runtime rendering: Maven is not installed in this environment.
- Pixel-level appearance on Windows/macOS/Linux and high-DPI displays.
- Actual OS theme switching while KitsuneLink is already open; System preference is resolved when the theme is applied, such as at startup or when the user selects System.

## Compatibility note

This milestone changes presentation and theme selection only. It does not change engine APIs, file transfer behavior, sync behavior, device permissions, identity storage, or the persisted settings schema. Existing saved light/dark preferences remain valid.

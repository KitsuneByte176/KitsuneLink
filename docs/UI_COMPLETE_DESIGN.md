# KitsuneLink — Complete UI redesign checkpoint

## Design direction
Professional desktop application with coordinated light and dark themes. The persisted preference supports System, Light and Dark; System resolves the operating-system preference with a deterministic dark fallback.

## Included
- Shared professional design tokens and controls across both themes.
- Responsive navigation that collapses to icon-only controls at narrow window widths.
- Scrollable page containers so long settings, history and diagnostics views remain reachable.
- Dashboard hero, metric cards, quick actions, live activity and recent history panels.
- Consistent surfaces, tables, form controls, buttons, dialogs, focus states and status bar.
- Header-level Send files action using the existing device send workflow.
- Window minimum dimensions reduced to support compact desktop layouts.
- Existing engine APIs and transfer workflows are unchanged.

## Validation boundary
Engine regression suite and source-level checks are run for this checkpoint. A full JavaFX compilation, screenshot review, native package launch and interactive visual QA require Maven/JavaFX runtime tooling on a supported desktop OS; these are not claimed as completed by a headless source build.


## Appearance customization

Settings → Appearance supports System, Light, Dark, and true Black palettes. The adjacent colour picker applies a user-selected accent colour across primary actions, selection states, focus indicators, progress bars, and other accent elements. Reset accent restores the default teal. Theme and accent preferences are persisted using the per-user Java Preferences store; the generated accent override is written under `~/.kitsunelink/custom-accent.css`. No transfer-engine or wire-protocol behavior is changed.

The true Black palette uses neutral black and charcoal surfaces rather than the blue-tinted midnight surfaces in Dark mode. Contrast and visual behavior still require a JavaFX runtime smoke test on supported desktop platforms.

# KitsuneLink UI-1 — Professional design system

## Direction

A professional desktop workspace with both light and dark appearances. The visual language prioritizes clarity, predictable controls, restrained teal accents, comfortable spacing, and readable status information. The redesign is additive: existing tabs, API calls, transfer behavior, security settings, and keyboard shortcuts remain intact.

## Appearance

- `Dark`: deep blue/charcoal workspace surfaces with high-contrast text and restrained teal emphasis.
- `Light`: neutral porcelain surfaces with slate text and teal emphasis.
- `System`: resolves the desktop preference on Windows, macOS, and common Linux desktop environments. If the platform preference cannot be read, it falls back to dark. `-Dkitsunelink.theme=light|dark` can override system detection for testing.
- The selected preference remains stored in Java Preferences under the existing `theme` key; existing installations keep their saved choice.

## Foundation tokens and component rules

- Typography: Inter when installed, then Segoe UI, then Arial; 13px base size.
- Accent: teal, reserved for primary actions, focus, and positive/connected states.
- Surfaces: distinct application shell, sidebar, page, and card layers.
- Shape: 9px control radius; 13–14px card radius.
- Navigation: 40px minimum row height and persistent selected state.
- Controls: visible keyboard focus, consistent minimum button height, and matching light/dark field treatment.
- Status: connected and error states remain text-labeled, not color-only.

## Compatibility guardrails

- Do not change engine API contracts or transfer code as part of UI styling work.
- Keep existing CSS class names because pages rely on them.
- Keep both stylesheets in sync for all new component classes.
- Verify both theme resources are packaged and theme selection does not clear persisted settings.

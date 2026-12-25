# M10 — Portable paths and upgrade safety (0.10.0)

## Implemented

- Canonical NFC normalization for incoming path segments.
- Portable sanitization for Windows device names (including COM/LPT superscript aliases and CONIN$/CONOUT$), forbidden characters, and trailing dots/spaces.
- Filesystem-independent collision detection using NFKC plus case folding, including in-progress `.part` files.
- Regression test for legacy configuration upgrade: keeps device ID/name, encryption preference, download path, shares, peer aliases/groups, blocked-peer state, and unknown extension data while filling safe defaults and persisting a stable second start.
- Existing CI workflow retains Ubuntu engine regressions and Ubuntu/Windows JavaFX desktop compilation.

## Verification boundaries

The local engine build and regression suite are the executable checks in this environment. Windows/macOS filesystem behavior and the Windows/Ubuntu JavaFX package jobs require their respective CI runners; they are not represented as locally executed tests.

## Remaining release checks

- Run the hosted Ubuntu and Windows desktop jobs.
- Perform manual upgrade smoke tests against representative installed 0.7.x user homes on Windows and Linux, including a backup before first launch.

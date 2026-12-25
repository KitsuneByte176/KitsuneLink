# M13 — Native desktop app-image packaging (0.13.0)

## Delivered

- Added Maven staging for runtime dependencies and a desktop JAR manifest with a relative `lib/` classpath.
- Added `scripts/package-app-image.sh` and `scripts/package-app-image.bat`. They build the JavaFX desktop and use the JDK `jpackage` tool to create an OS-native app-image.
- Added a three-OS GitHub Actions packaging matrix (Ubuntu, Windows, macOS) and per-platform build artifacts.
- App-images are self-contained application bundles with a platform-specific launcher and bundled Java runtime; they are not installers and do not configure OS services or firewall rules.

## Build locally

Requirements: JDK 17+ with `jpackage`, Maven 3.9+, and a supported desktop build environment.

- Linux/macOS: `bash scripts/package-app-image.sh`
- Windows: `scripts\\package-app-image.bat`

Output: `desktop/target/dist/`.

## Verification boundary

The source scripts and workflow are checked in, but local packaging was not run in this environment because Maven is not installed. The app-image jobs must pass on their native hosted runners, and the resulting applications still require manual launch/UI smoke tests and physical-device acceptance tests on each OS.

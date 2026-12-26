#!/usr/bin/env bash
# Build a native KitsuneLink installer on the target operating system.
# Linux: deb (requires dpkg-deb); Windows: exe (requires WiX); macOS: dmg.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
TYPE="${1:-}"
if [[ -z "$TYPE" ]]; then
  case "$(uname -s)" in
    Linux*) TYPE=deb ;;
    MINGW*|MSYS*|CYGWIN*) TYPE=exe ;;
    Darwin*) TYPE=dmg ;;
    *) echo "Unsupported host OS: $(uname -s). Pass a supported jpackage type." >&2; exit 2 ;;
  esac
fi
case "$TYPE" in
  deb|rpm|exe|msi|dmg|pkg|app-image) ;;
  *) echo "Unsupported installer type '$TYPE' (use deb, rpm, exe, msi, dmg, pkg, or app-image)." >&2; exit 2 ;;
esac
command -v mvn >/dev/null 2>&1 || { echo "Apache Maven 3.9+ is required" >&2; exit 1; }
command -v jpackage >/dev/null 2>&1 || { echo "JDK jpackage tool is required" >&2; exit 1; }
VERSION="$(sed -n 's/.*VERSION = "\([^"]*\)".*/\1/p' engine/src/lt/Engine.java | head -1)"
DESKTOP_VERSION="$(sed -n 's:.*<version>\([^<]*\)</version>.*:\1:p' desktop/pom.xml | head -1)"
[[ -n "$VERSION" && "$VERSION" == "$DESKTOP_VERSION" ]] || { echo "Engine/desktop version mismatch" >&2; exit 1; }

case "$TYPE" in
  deb) command -v dpkg-deb >/dev/null 2>&1 || { echo "dpkg-deb is required to build .deb installers" >&2; exit 1; } ;;
  rpm) command -v rpmbuild >/dev/null 2>&1 || { echo "rpmbuild is required to build .rpm installers" >&2; exit 1; } ;;
  exe|msi)
    if ! command -v candle >/dev/null 2>&1 && ! command -v wix >/dev/null 2>&1; then
      echo "WiX Toolset is required by jpackage to build Windows installers" >&2; exit 1
    fi
    ;;
esac

case "$TYPE" in
  exe|msi) ICON="$ROOT/desktop/target/branding/KitsuneLink.ico" ;;
  dmg|pkg) ICON="$ROOT/desktop/target/branding/KitsuneLink.icns" ;;
  *) ICON="$ROOT/desktop/target/branding/KitsuneLink.png" ;;
esac
mvn --batch-mode --no-transfer-progress -f desktop/pom.xml clean package -DskipTests
# Maven clean removes desktop/target, so generate the packaging icons only after it.
python scripts/generate-icons.py
[[ -f "$ICON" ]] || { echo "Required installer icon was not generated: $ICON" >&2; exit 1; }
INPUT="$ROOT/desktop/target/app-input"
mkdir -p "$INPUT"
cp "$ROOT/desktop/target/kitsunelink-desktop-$VERSION.jar" "$INPUT/"
rm -rf "$ROOT/desktop/target/dist"
mkdir -p "$ROOT/desktop/target/dist"
ARGS=(
  --type "$TYPE"
  --name KitsuneLink
  --app-version "$VERSION"
  --vendor KitsuneLink
  --description "Secure local-network file transfer and folder synchronization"
  --icon "$ICON"
  --input "$INPUT"
  --module-path "$INPUT/lib"
  --add-modules javafx.controls,javafx.media,java.net.http,jdk.httpserver,java.prefs,java.desktop,java.logging,jdk.unsupported,jdk.management,jdk.crypto.ec,webrtc.java
  --jlink-options "--strip-debug --no-man-pages --no-header-files"
  --java-options "-Xms32m"
  --java-options "-Xmx384m"
  --java-options "-XX:ActiveProcessorCount=2"
  --main-jar "kitsunelink-desktop-$VERSION.jar"
  --main-class lt.fx.LanTransferApp
  --dest "$ROOT/desktop/target/dist"
)
case "$TYPE" in
  deb)
    ARGS+=(--linux-package-name kitsunelink --linux-app-category Utility --linux-shortcut)
    ARGS+=(--linux-package-deps "libx11-6,libxext6,libxfixes3,libxdamage1,libxtst6,libxrandr2,libxcomposite1,libglib2.0-0,libgbm1,libdrm2")
    ;;
  rpm)
    ARGS+=(--linux-package-name kitsunelink --linux-app-category Utility --linux-shortcut)
    ;;
  exe|msi)
    ARGS+=(--win-menu --win-menu-group KitsuneLink --win-shortcut --win-dir-chooser --win-per-user-install)
    ;;
  dmg|pkg)
    ARGS+=(--mac-package-identifier lt.kitsunelink.desktop --mac-package-name KitsuneLink)
    ;;
esac
jpackage "${ARGS[@]}"
DIST="$ROOT/desktop/target/dist"
case "$TYPE" in
  exe) SOURCE="$(find "$DIST" -maxdepth 1 -type f -iname "*.exe" -print -quit)"; TARGET="$DIST/KitsuneLink-Setup-$VERSION.exe" ;;
  msi) SOURCE="$(find "$DIST" -maxdepth 1 -type f -iname "*.msi" -print -quit)"; TARGET="$DIST/KitsuneLink-Setup-$VERSION.msi" ;;
  deb) SOURCE="$(find "$DIST" -maxdepth 1 -type f -iname "*.deb" -print -quit)"; TARGET="$DIST/KitsuneLink-$VERSION-amd64.deb" ;;
  dmg) SOURCE="$(find "$DIST" -maxdepth 1 -type f -iname "*.dmg" -print -quit)"; TARGET="$DIST/KitsuneLink-$VERSION-macOS.dmg" ;;
  rpm) SOURCE="$(find "$DIST" -maxdepth 1 -type f -iname "*.rpm" -print -quit)"; TARGET="$DIST/KitsuneLink-$VERSION-x86_64.rpm" ;;
  *) SOURCE=""; TARGET="" ;;
esac
if [[ -n "$TARGET" ]]; then
  [[ -n "$SOURCE" && -f "$SOURCE" ]] || { echo "jpackage did not produce the expected $TYPE installer" >&2; exit 1; }
  [[ "$SOURCE" == "$TARGET" ]] || mv "$SOURCE" "$TARGET"
  echo "Installer ready: $TARGET"
else
  echo "Created KitsuneLink $VERSION $TYPE package(s) under $DIST"
fi

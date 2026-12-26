#!/usr/bin/env bash
# Build a platform-native jpackage app-image. Run on the target OS.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
command -v mvn >/dev/null 2>&1 || { echo "Apache Maven 3.9+ is required" >&2; exit 1; }
command -v jpackage >/dev/null 2>&1 || { echo "JDK jpackage tool is required" >&2; exit 1; }
VERSION="$(sed -n 's/.*VERSION = "\([^"]*\)".*/\1/p' engine/src/lt/Engine.java | head -1)"
DESKTOP_VERSION="$(sed -n 's:.*<version>\([^<]*\)</version>.*:\1:p' desktop/pom.xml | head -1)"
[[ -n "$VERSION" && "$VERSION" == "$DESKTOP_VERSION" ]] || { echo "Engine/desktop version mismatch" >&2; exit 1; }

python scripts/generate-icons.py
ICON="$ROOT/desktop/target/branding/KitsuneLink.png"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) ICON="$ROOT/desktop/target/branding/KitsuneLink.ico" ;;
  Darwin*) ICON="$ROOT/desktop/target/branding/KitsuneLink.icns" ;;
esac
mvn --batch-mode --no-transfer-progress -f desktop/pom.xml clean package -DskipTests
INPUT="$ROOT/desktop/target/app-input"
mkdir -p "$INPUT"
cp "$ROOT/desktop/target/kitsunelink-desktop-$VERSION.jar" "$INPUT/"
rm -rf "$ROOT/desktop/target/dist"
mkdir -p "$ROOT/desktop/target/dist"
EXTRA=()
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) EXTRA+=(--win-console) ;; esac
jpackage "${EXTRA[@]}" \
  --type app-image \
  --name KitsuneLink \
  --app-version "$VERSION" \
  --vendor KitsuneLink \
  --description "Secure local-network file transfer and folder synchronization" \
  --icon "$ICON" \
  --input "$INPUT" \
  --module-path "$INPUT/lib" \
  --add-modules javafx.controls,javafx.media,java.net.http,jdk.httpserver,java.prefs,java.desktop,java.logging,jdk.unsupported,jdk.management,jdk.crypto.ec,webrtc.java \
  --jlink-options "--strip-debug --no-man-pages --no-header-files" \
  --java-options "-Xms32m" \
  --java-options "-Xmx384m" \
  --java-options "-XX:ActiveProcessorCount=2" \
  --main-jar "kitsunelink-desktop-$VERSION.jar" \
  --main-class lt.fx.LanTransferApp \
  --dest "$ROOT/desktop/target/dist"
echo "Created native app-image under desktop/target/dist for $(uname -s)."

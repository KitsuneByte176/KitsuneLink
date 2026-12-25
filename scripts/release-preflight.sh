#!/usr/bin/env bash
# Fast, non-destructive release checks. Run from any working directory.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

command -v java >/dev/null 2>&1 || { echo "ERROR: Java runtime not found" >&2; exit 1; }
command -v javac >/dev/null 2>&1 || { echo "ERROR: Java compiler not found" >&2; exit 1; }
command -v jar >/dev/null 2>&1 || { echo "ERROR: jar tool not found" >&2; exit 1; }

ENGINE_VERSION="$(sed -n 's/.*VERSION = "\([^"]*\)".*/\1/p' engine/src/lt/Engine.java | head -1)"
DESKTOP_VERSION="$(sed -n 's:.*<version>\([^<]*\)</version>.*:\1:p' desktop/pom.xml | head -1)"
if [[ -z "$ENGINE_VERSION" || "$ENGINE_VERSION" != "$DESKTOP_VERSION" ]]; then
  echo "ERROR: engine/desktop version mismatch (engine=${ENGINE_VERSION:-missing}, desktop=${DESKTOP_VERSION:-missing})" >&2
  exit 1
fi

for required in README.md run.sh run.bat engine/build.sh engine/build.bat engine/test/run-regressions.sh .github/workflows/build.yml; do
  [[ -s "$required" ]] || { echo "ERROR: required project file missing/empty: $required" >&2; exit 1; }
done

bash -n engine/build.sh engine/test/run-regressions.sh scripts/release-preflight.sh run.sh
if ! grep -q 'windows-latest' .github/workflows/build.yml || ! grep -q 'ubuntu-latest' .github/workflows/build.yml || ! grep -q 'macos-latest' .github/workflows/build.yml; then
  echo "ERROR: CI matrix does not cover Linux, Windows, and macOS" >&2
  exit 1
fi

echo "Release preflight: PASS"
echo "Version: $ENGINE_VERSION"
echo "Java: $(java -version 2>&1 | head -1)"
echo "Platform CI definitions: Linux, Windows, macOS"
echo "Note: this local preflight does not claim remote CI or native platform execution."

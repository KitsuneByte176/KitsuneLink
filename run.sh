#!/usr/bin/env bash
# Starts KitsuneLink (JavaFX desktop + Java engine).
set -e
cd "$(dirname "$0")"
if [ ! -f engine/lantransfer-engine.jar ]; then ./engine/build.sh; fi
if ! command -v mvn >/dev/null 2>&1; then
  echo "Apache Maven 3.9+ is required to build/run the JavaFX desktop. Install Maven and try again." >&2
  exit 1
fi
cd desktop
exec mvn -q compile javafx:run

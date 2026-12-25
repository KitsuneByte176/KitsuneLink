#!/usr/bin/env bash
# Builds lantransfer-engine.jar (needs a JDK, version 17 or newer)
set -e
cd "$(dirname "$0")"
rm -rf build
mkdir -p build/classes
javac --release 17 -d build/classes $(find src -name '*.java')
printf 'Main-Class: lt.Main\n' > build/manifest.txt
jar cfm lantransfer-engine.jar build/manifest.txt -C build/classes .
echo "Built lantransfer-engine.jar"

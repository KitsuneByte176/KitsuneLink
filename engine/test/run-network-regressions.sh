#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/kitsunelink-network.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
javac --release 17 -d "$OUT" $(find "$ROOT/engine/src" -name '*.java')
javac --release 17 -cp "$OUT" -d "$OUT" "$ROOT/engine/test/ServerTcpIntegrationRegression.java"
java -cp "$OUT" lt.net.ServerTcpIntegrationRegression

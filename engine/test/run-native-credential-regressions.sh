#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/kitsunelink-native-credential.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/bin"
cat > "$OUT/bin/secret-tool" <<'HELPER'
#!/bin/sh
set -eu
# Deliberately fill stderr before consuming stdin. The Java caller must not deadlock.
dd if=/dev/zero bs=1024 count=128 2>/dev/null >&2
if [ "${KITSUNELINK_FAKE_MODE:-}" = "unavailable" ]; then exit 1; fi
case "${1:-}" in
  store)
    cat > "$KITSUNELINK_FAKE_SECRET"
    ;;
  lookup)
    if [ -f "$KITSUNELINK_FAKE_SECRET" ]; then cat "$KITSUNELINK_FAKE_SECRET"; else exit 1; fi
    ;;
  *) exit 2 ;;
esac
HELPER
chmod +x "$OUT/bin/secret-tool"
javac --release 17 -d "$OUT/classes" $(find "$ROOT/engine/src" -name '*.java')
javac --release 17 -cp "$OUT/classes" -d "$OUT/classes" "$ROOT/engine/test/NativeCredentialStoreRegression.java" "$ROOT/engine/test/NativeCredentialFallbackRegression.java"
PATH="$OUT/bin:$PATH" KITSUNELINK_FAKE_SECRET="$OUT/secret.bin" java -cp "$OUT/classes" lt.NativeCredentialStoreRegression
PATH="$OUT/bin:$PATH" KITSUNELINK_FAKE_SECRET="$OUT/unused.bin" KITSUNELINK_FAKE_MODE=unavailable java -cp "$OUT/classes" lt.NativeCredentialFallbackRegression

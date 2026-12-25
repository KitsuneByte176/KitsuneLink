#!/usr/bin/env python3
"""Write deterministic per-file SHA-256 checksums and platform metadata for an app-image."""
from __future__ import annotations
import hashlib
import json
import platform
import re
import sys
from pathlib import Path

root = Path(__file__).resolve().parents[1]
if len(sys.argv) != 2:
    raise SystemExit("usage: python scripts/write-release-manifest.py APP_IMAGE_DIRECTORY")
image = Path(sys.argv[1]).resolve()
if not image.is_dir():
    raise SystemExit(f"app-image directory not found: {image}")
engine = (root / "engine/src/lt/Engine.java").read_text(encoding="utf-8")
pom = (root / "desktop/pom.xml").read_text(encoding="utf-8")
match = re.search(r'VERSION\s*=\s*"([^"]+)"', engine)
pom_match = re.search(r"<artifactId>kitsunelink-desktop</artifactId>\s*<version>([^<]+)</version>", pom)
if not match or not pom_match or match.group(1) != pom_match.group(1):
    raise SystemExit("engine and desktop versions are missing or inconsistent")
version = match.group(1)
files = sorted(p for p in image.rglob("*") if p.is_file() and p.name not in {"SHA256SUMS.txt", "release-manifest.json"})
if not files:
    raise SystemExit("app-image contains no files")
lines = []
for path in files:
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    lines.append(f"{digest}  {path.relative_to(image).as_posix()}")
(image / "SHA256SUMS.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
manifest = {
    "product": "KitsuneLink",
    "version": version,
    "package": "app-image",
    "platform": platform.system(),
    "architecture": platform.machine(),
    "fileCount": len(files),
    "checksums": "SHA256SUMS.txt",
    "upgradePolicy": "Existing user data is retained in the legacy .lantransfer profile unless an explicit home override is configured.",
}
(image / "release-manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
print(f"Release manifest created: KitsuneLink {version}, {manifest['platform']}/{manifest['architecture']}, {len(files)} files")

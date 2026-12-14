#!/bin/bash
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="$DIR/PortalStereo"
swiftc -O \
  -framework AppKit \
  -framework CoreAudio \
  -framework AudioToolbox \
  "$DIR/PortalStereo.swift" \
  -o "$OUT"
ls -lh "$OUT"

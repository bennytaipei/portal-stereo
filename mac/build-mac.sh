#!/bin/bash
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="$DIR/PortalStereo"
rm -f "$OUT"
swiftc -O \
  -framework AppKit \
  -framework CoreAudio \
  -framework AudioToolbox \
  "$DIR/PortalStereo.swift" \
  -o "$OUT"
codesign --force --sign - --identifier com.portal.stereo "$OUT"
ls -lh "$OUT"

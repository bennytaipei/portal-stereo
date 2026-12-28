#!/bin/bash
set -euo pipefail
BASE="http://127.0.0.1:49822"
DIR="$(cd "$(dirname "$0")" && pwd)"

cmd="${1:-status}"
case "$cmd" in
  status)
    curl -s "$BASE/status" | python3 -m json.tool
    ;;
  use)
    curl -s "$BASE/select-output" | python3 -m json.tool
    ;;
  restore)
    curl -s "$BASE/restore-output" | python3 -m json.tool
    ;;
  swap)
    curl -s "$BASE/swap" | python3 -m json.tool
    ;;
  chime)
    curl -s "$BASE/test-chime" | python3 -m json.tool
    ;;
  volume)
    lvl="${2:?Usage: $0 volume <0-18>}"
    curl -s "$BASE/volume?level=$lvl" | python3 -m json.tool
    ;;
  latency)
    ms="${2:?Usage: $0 latency <60-300>}"
    curl -s "$BASE/latency?ms=$ms" | python3 -m json.tool
    ;;
  mono)
    val="${2:-1}"
    curl -s "$BASE/mode?mono=$val" | python3 -m json.tool
    ;;
  dsp)
    val="${2:-1}"
    curl -s "$BASE/dsp?on=$val" | python3 -m json.tool
    ;;
  mic)
    val="${2:-1}"
    curl -s "$BASE/mic?on=$val" | python3 -m json.tool
    ;;
  use-mic)
    curl -s "$BASE/select-input" | python3 -m json.tool
    ;;
  mic-record)
    sec="${2:-5}"
    out="${3:-/tmp/portal-mic-test.wav}"
    curl -s "$BASE/mic-record?sec=$sec&out=$out" | python3 -m json.tool
    ;;
  restart)
    LABEL="${PORTAL_STEREO_LABEL:-$(launchctl list | awk '/portal-stereo|portal\.stereo/ {print $3; exit}')}"
    LABEL="${LABEL:-com.portal.stereo}"
    launchctl kickstart -k "gui/$(id -u)/$LABEL"
    sleep 1.5
    curl -s "$BASE/status" | python3 -m json.tool
    ;;
  deploy)
    "$DIR/android/build-apk.sh"
    APK="$DIR/android/build/portal-stereo.apk"
    for s in $(adb devices | awk 'NR>1 && $2=="device" {print $1}'); do
      echo "Installing open-box Portal Stereo APK on $s..."
      adb -s "$s" install -r "$APK"
      adb -s "$s" shell pm grant app.portal.stereo android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
      adb -s "$s" shell am start-foreground-service -n app.portal.stereo/.StereoService
      adb -s "$s" shell dumpsys deviceidle whitelist +app.portal.stereo >/dev/null 2>&1 || true
    done
    ;;
  *)
    echo "Usage: $0 {status|use|restore|swap|chime|volume <0-18>|latency <ms>|mono <0|1>|restart|deploy}"
    exit 1
    ;;
esac

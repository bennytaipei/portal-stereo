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
    MAC_IP="$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || true)"
    for s in $(adb devices | awk 'NR>1 && $2=="device" {print $1}'); do
      echo "Installing on $s${MAC_IP:+ (server=$MAC_IP)}..."
      adb -s "$s" install -r "$APK"
      if [ -n "$MAC_IP" ]; then
        adb -s "$s" shell am start-foreground-service -n app.portal.stereo/.StereoService --es device_id "$s" --es server_ip "$MAC_IP"
      else
        adb -s "$s" shell am start-foreground-service -n app.portal.stereo/.StereoService --es device_id "$s"
      fi
      adb -s "$s" shell dumpsys deviceidle whitelist +app.portal.stereo >/dev/null 2>&1 || true
    done
    ;;
  *)
    echo "Usage: $0 {status|use|restore|swap|chime|volume <0-18>|latency <ms>|mono <0|1>|restart|deploy}"
    exit 1
    ;;
esac

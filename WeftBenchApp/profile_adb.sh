#!/usr/bin/env bash
# Automated adb A/B profiling sweep for WeftBenchApp.
#
# Usage:
#   ./profile_adb.sh [--install] [--hz 500] [--floats 4096] [--duration 10] [--gc-noise true|false]
set -euo pipefail

PKG="dev.weft.bench"
ACT="$PKG/.MainActivity"
HZ=500
FLOATS=4096
DURATION=10
GC_NOISE=false
INSTALL=0
READERS=2

while [[ $# -gt 0 ]]; do
  case "$1" in
    --install) INSTALL=1; shift ;;
    --hz) HZ="$2"; shift 2 ;;
    --floats) FLOATS="$2"; shift 2 ;;
    --duration) DURATION="$2"; shift 2 ;;
    --gc-noise) GC_NOISE="$2"; shift 2 ;;
    --readers) READERS="$2"; shift 2 ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

if [[ "$INSTALL" -eq 1 ]]; then
  ./gradlew :app:installRelease
fi

adb wait-for-device

MODES=(baseline baseline_tree weft_words weft_layer weft_buf weft_fanout)
echo "=== WeftBench Sweep: hz=$HZ floats=$FLOATS duration=${DURATION}s gc_noise=$GC_NOISE readers=$READERS ==="
echo ""

for mode in "${MODES[@]}"; do
  adb shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true

  adb shell am start -W -S -n "$ACT" \
    --es mode "$mode" \
    --ei hz "$HZ" \
    --ei payload_floats "$FLOATS" \
    --ei readers "$READERS" \
    --ez gc_noise "$GC_NOISE" \
    --ei duration_sec "$DURATION" >/dev/null

  HUD=""
  for _ in $(seq 1 $((DURATION + 15))); do
    sleep 1
    adb shell uiautomator dump /sdcard/weft_hud.xml >/dev/null 2>&1 || true
    HUD=$(adb shell cat /sdcard/weft_hud.xml 2>/dev/null | grep -o 'mode=[^"]*' | head -n 1 || true)
    if echo "$HUD" | grep -q "done=true"; then
      break
    fi
  done

  GFX=$(adb shell dumpsys gfxinfo "$PKG" | grep -E "Total frames rendered:|Janky frames:|50th percentile:|90th percentile:|95th percentile:|99th percentile:" | tr '\n' ' ' || true)

  echo "--- MODE: $mode ---"
  echo "hud: ${HUD:-unavailable}"
  echo "gfx: ${GFX:-unavailable}"
  echo ""
done

adb shell am force-stop "$PKG"

#!/usr/bin/env bash
# Automated adb A/B profiling sweep for WeftBenchApp.
#
# Usage:
#   ./profile_adb.sh [--install] [--hz 240] [--floats 256] [--duration 12] [--gc-noise true|false]
set -euo pipefail

PKG="dev.weft.bench"
ACT="$PKG/.MainActivity"
HZ=240
FLOATS=256
DURATION=12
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

MODES=(baseline weft_words weft_buf weft_fanout)
echo "=== WeftBench Sweep: hz=$HZ floats=$FLOATS duration=${DURATION}s gc_noise=$GC_NOISE readers=$READERS ==="
echo ""

for mode in "${MODES[@]}"; do
  adb logcat -c
  adb shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true

  adb shell am start -W -S -n "$ACT" \
    --es mode "$mode" \
    --ei hz "$HZ" \
    --ei payload_floats "$FLOATS" \
    --ei readers "$READERS" \
    --ez gc_noise "$GC_NOISE" \
    --ei duration_sec "$DURATION" >/dev/null

  sleep "$((DURATION + 2))"

  GFX=$(adb shell dumpsys gfxinfo "$PKG" | grep -E "Total frames rendered:|Janky frames:|50th percentile:|90th percentile:|95th percentile:|99th percentile:" || true)
  RES=$(adb logcat -d -s WeftBench:I | grep "RESULT " | tail -n 1 | sed 's/.*RESULT //' || true)

  echo "--- MODE: $mode ---"
  if [[ -n "$RES" ]]; then
    echo "app: $RES"
  else
    echo "app: (no RESULT line captured)"
  fi
  echo "$GFX" | sed 's/^/gfx: /'
  echo ""
done

adb shell am force-stop "$PKG"

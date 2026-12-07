#!/usr/bin/env bash
# Automated adb A/B profiling sweep for WeftBenchApp (Experiment 2).
#
# Usage:
#   ./profile_adb.sh [--install] [--runs 5] [--hz 500] [--floats 4096] \
#                    [--duration 8] [--readers 2] [--gc-noise true|false] \
#                    [--stress] [--soak] [--out-dir ./artifacts]
set -euo pipefail

PKG="dev.weft.bench"
ACT="$PKG/.MainActivity"
HZ=500
FLOATS=4096
DURATION=8
GC_NOISE=true
INSTALL=0
READERS=2
RUNS=5
OUT_DIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --install) INSTALL=1; shift ;;
    --hz) HZ="$2"; shift 2 ;;
    --floats) FLOATS="$2"; shift 2 ;;
    --duration) DURATION="$2"; shift 2 ;;
    --gc-noise) GC_NOISE="$2"; shift 2 ;;
    --readers) READERS="$2"; shift 2 ;;
    --runs) RUNS="$2"; shift 2 ;;
    --stress) HZ=1000; FLOATS=16384; READERS=4; GC_NOISE=true; shift ;;
    --soak) DURATION=600; RUNS=1; shift ;;
    --out-dir) OUT_DIR="$2"; shift 2 ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

if [[ "$INSTALL" -eq 1 ]]; then
  ./gradlew :app:installRelease
fi

adb wait-for-device

if [[ -n "$OUT_DIR" ]]; then
  mkdir -p "$OUT_DIR"
fi

echo "=== Panel Refresh Rate (dumpsys display) ==="
DISPLAY_MODES=$(adb shell dumpsys display | grep -iE "activeMode|refresh|fps" | head -n 10 || true)
echo "$DISPLAY_MODES"
if [[ -n "$OUT_DIR" ]]; then
  printf "%s\n" "$DISPLAY_MODES" > "$OUT_DIR/dumpsys_display.txt"
fi
echo ""

MODES=(baseline_tree weft_layer weft_fanout)
echo "=== WeftBench Sweep: runs=$RUNS hz=$HZ floats=$FLOATS duration=${DURATION}s gc_noise=$GC_NOISE readers=$READERS ==="
echo ""

for mode in "${MODES[@]}"; do
  for run_idx in $(seq 1 "$RUNS"); do
    adb logcat -c >/dev/null 2>&1 || true
    adb shell rm -f "/sdcard/Android/data/$PKG/files/last_result.json" >/dev/null 2>&1 || true
    adb shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true

    adb shell am start -W -S -n "$ACT" \
      --es mode "$mode" \
      --ei hz "$HZ" \
      --ei payload_floats "$FLOATS" \
      --ei readers "$READERS" \
      --ez gc_noise "$GC_NOISE" \
      --ei duration_sec "$DURATION" >/dev/null

    HUD=""
    for _ in $(seq 1 $((DURATION + 20))); do
      sleep 1
      adb shell uiautomator dump /sdcard/weft_hud.xml >/dev/null 2>&1 || true
      HUD=$(adb shell cat /sdcard/weft_hud.xml 2>/dev/null | grep -o 'mode=[^"]*' | head -n 1 || true)
      if echo "$HUD" | grep -q "done=true"; then
        break
      fi
    done

    RAW_GFX=$(adb shell dumpsys gfxinfo "$PKG" || true)
    GFX=$(printf "%s\n" "$RAW_GFX" | grep -E "Total frames rendered:|Janky frames:|50th percentile:|90th percentile:|95th percentile:|99th percentile:" | tr '\n' ' ' || true)
    RESULT_LINE=""
    for _ in $(seq 1 15); do
      FILE_JSON=$(adb shell cat "/sdcard/Android/data/$PKG/files/last_result.json" 2>/dev/null || true)
      if [[ -n "$FILE_JSON" && "$FILE_JSON" == \{*\} ]]; then
        RESULT_LINE="RESULT $FILE_JSON"
        break
      fi
      RESULT_LINE=$(adb logcat -d -s WeftBench:I | grep "RESULT " | tail -n 1 || true)
      if [[ -n "$RESULT_LINE" ]]; then
        break
      fi
      sleep 0.2
    done

    echo "--- MODE: $mode (run $run_idx/$RUNS) ---"
    echo "hud:    ${HUD:-unavailable}"
    echo "gfx:    ${GFX:-unavailable}"
    echo "result: ${RESULT_LINE:-unavailable}"
    echo ""

    if [[ -n "$OUT_DIR" ]]; then
      printf "%s\n" "$RAW_GFX" > "$OUT_DIR/${mode}_run${run_idx}_gfxinfo.txt"
      printf "%s\n" "$RESULT_LINE" > "$OUT_DIR/${mode}_run${run_idx}_result.txt"
    fi
  done
done

adb shell am force-stop "$PKG"

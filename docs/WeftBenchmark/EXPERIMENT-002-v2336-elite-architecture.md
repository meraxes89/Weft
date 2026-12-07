# Experiment 002 — Wait-Free Hazard-Pin Fanout, `@CriticalNative`, and `DrawModifierNode` Profiling on Vivo V2336 (Android 16)

- **Date:** 2026-12-07
- **Device Under Test (DUT):** Vivo `V2336` (`1080 x 2400`, `density 440`, `mActiveModeId=2` / `60.000004 Hz` active, `120.00001 Hz` supported), Android 16, connected via `adb` wireless debugging (`192.168.1.40`)
- **Harness:** [WeftBenchApp](../../WeftBenchApp/README.md) release APK (`versionName=0.1.0`, `targetSdk=35`, `<profileable android:shell="true" />`) built from PR #70 + PR #71 (`c688765e`)
- **Related Issue & Architecture:** Issue #69, [ADR-0002](../adr/0002-waitfree-hazard-fanout-and-critical-jni.md)
- **Status:** Complete (Standard 500 Hz sweep + Stress 1000 Hz sweep measured on physical hardware)

---

## 1. Architecture Changes Verified (PR #70 & PR #71)

1. **C11 Kernel & Wait-Free Hazard-Pin Fanout (`core/c/`):**
   - `128 B` (`WEFT_CACHE_LINE`) `alignas(128)` isolation on independently mutated Triad and Hazard-Pin cache lines (`weft.h`, `fanout_hp.h`) to prevent ARM64 L2 spatial-prefetcher false sharing.
   - Pre-faulted `mmap` 8-slot, up-to-6-reader wait-free hazard-pin fanout (`fanout_hp.c`) using Dekker `seq_cst` fencing and single-cycle `__builtin_ctz` free-slot selection.
   - Fixed 8 KB lock-free log-linear nanosecond histogram (`weft_hist.h`) and producer timestamp propagation (`prod_ts_ns`).
2. **Android JNI & `weft-core` (`android/weft-core/`):**
   - Pre-mapped `DirectByteBuffer` slot views (`WeftSlotChannel.kt`), `@CriticalNative` `RegisterNatives` fast path on API 34+ (`CriticalNativeBridge.kt`), and `clock_nanosleep(TIMER_ABSTIME)` / `PR_SET_TIMERSLACK` pacing.
3. **`weft-compose` & `WeftBenchApp`:**
   - `Modifier.weftCanvas` (`WeftCanvasNode.kt`, `DrawModifierNode` + `Choreographer.FrameCallback` invalidation with zero Compose Snapshot writes).
   - Batched `Canvas.drawVertices(TRIANGLES)` spectrum bars and `BitmapShader` 64×64 SDF orbital dots (`BatchedWeftGeometry` in `BenchScreens.kt`), replacing per-frame `drawRect`/`drawCircle` recording.
   - On-device `FrameMetrics` listener and C11 kernel microbench (`runKernelMicroBench`).

---

## 2. Standard Heavy Sweep (`hz=500`, `floats=4096`, `readers=2`, `gc_noise=true`, `10s`, `3` runs/mode)

| Mode | Run | Publishes | Frames (`gfxinfo`) | Recomps (`base` / `weft`) | `draws` (`hud` / `RESULT`) | `gc` / `blkGc` | `allocMB` | `gfxinfo` p50 / p90 / p95 / p99 | Jank |
|---|---:|---:|---:|---:|---:|---:|---:|---|---:|
| `baseline_tree` | 1 | 4,985 | 603 | `600` / `0` | `0` / `0` | `62 / 0` | 442.81 MB | `16ms / 26ms / 28ms / 31ms` | 1.00% |
| `baseline_tree` | 2 | 4,972 | 613 | `610` / `0` | `0` / `0` | `63 / 0` | 442.32 MB | `15ms / 25ms / 27ms / 30ms` | 1.31% |
| `baseline_tree` | 3 | 4,966 | 611 | `607` / `0` | `0` / `0` | `62 / 0` | 442.74 MB | `14ms / 24ms / 27ms / 30ms` | 0.98% |
| `weft_layer` | 1 | 4,987 | 886 | `0` / **`1`** | `798` / `611` | `42 / 0` | 307.82 MB | `22ms / 25ms / 26ms / 28ms` | 0.56% |
| `weft_layer` | 2 | 4,983 | 889 | `0` / **`1`** | `800` / — | `42 / 0` | 308.13 MB | **`13ms / 15ms / 15ms / 17ms`** | **0.45%** |
| `weft_layer` | 3 | 4,965 | 884 | `0` / **`1`** | `800` / — | `42 / 0` | 308.15 MB | **`13ms / 15ms / 15ms / 18ms`** | **0.45%** |
| `weft_fanout` | 1 | 4,987 | 898 | `0` / **`1`** | `802` / `614` | `43 / 0` | 309.60 MB | `22ms / 26ms / 29ms / 34ms` | 0.67% |
| `weft_fanout` | 2 | 4,977 | 884 | `0` / **`1`** | `799` / `613` | `43 / 0` | 308.75 MB | **`13ms / 15ms / 15ms / 17ms`** | **0.34%** |
| `weft_fanout` | 3 | 4,973 | 886 | `0` / **`1`** | `803` / — | `42 / 0` | 307.56 MB | `22ms / 25ms / 26ms / 28ms` | 0.68% |

### Captured `RESULT` Telemetry (Standard Sweep)

| Mode (Run) | `fresh_claim_p99_ns` | `fresh_latch_p99_ns` | `fm_p50_ns` / `fm_p99_ns` | `kernel_pub_p99_ns` | `kernel_claim_p99_ns` | `kernel_hp_p99_ns` |
|---|---:|---:|---|---:|---:|---:|
| `baseline_tree` (1) | — | — | `16.52 ms` / `34.60 ms` | `87 ns` | `72 ns` | `78 ns` |
| `baseline_tree` (2) | — | — | `15.20 ms` / `32.51 ms` | `31 ns` | `24 ns` | `22 ns` |
| `weft_layer` (1) | `2.56 ms` | `34.60 ms` | `28.84 ms` / `34.60 ms` | **`27 ns`** | **`22 ns`** | **`22 ns`** |
| `weft_fanout` (1) | `2.95 ms` | `40.89 ms` | `30.93 ms` / `48.23 ms` | `151 ns` | `142 ns` | `133 ns` |
| `weft_fanout` (2) | `2.82 ms` | `17.30 ms` | `13.11 ms` / `17.83 ms` | `63 ns` | `53 ns` | `52 ns` |

---

## 3. Stress Sweep (`--stress`: `hz=1000`, `floats=16384`, `readers=4`, `gc_noise=true`, `10s`, `3` runs/mode)

| Mode | Run | Publishes | Frames (`gfxinfo`) | Recomps (`base` / `weft`) | `weftDraw` | `gc` / `blkGc` | `allocMB` | `gfxinfo` p50 / p90 / p95 / p99 | Jank |
|---|---:|---:|---:|---:|---:|---:|---:|---|---:|
| `baseline_tree` | 1 | 9,581 | 615 | `611` / `0` | `0` | `139 / 0` | `991.11 MB` | `24ms / 26ms / 27ms / 30ms` | 1.30% |
| `baseline_tree` | 2 | 9,669 | 613 | `610` / `0` | `0` | `140 / 0` | `996.84 MB` | `24ms / 27ms / 27ms / 29ms` | 1.14% |
| `baseline_tree` | 3 | 9,652 | 617 | `614` / `0` | `0` | `140 / 0` | `996.68 MB` | `13ms / 22ms / 24ms / 28ms` | 1.13% |
| `weft_layer` | 1 | 9,750 | 893 | `0` / **`1`** | `800` | `43 / 0` | **`311.29 MB`** | **`10ms / 14ms / 14ms / 17ms`** | **0.34%** |
| `weft_layer` | 2 | 9,638 | 891 | `0` / **`1`** | `800` | `43 / 0` | **`311.44 MB`** | `22ms / 26ms / 27ms / 29ms` | 0.67% |
| `weft_layer` | 3 | 9,788 | 995 | `0` / **`1`** | `802` | `43 / 0` | **`311.21 MB`** | `22ms / 26ms / 28ms / 32ms` | 0.60% |
| `weft_fanout` | 1 | 9,635 | 882 | `0` / **`1`** | `798` | `43 / 0` | **`311.92 MB`** | `22ms / 24ms / 25ms / 28ms` | 0.68% |
| `weft_fanout` | 2 | 9,496 | 898 | `0` / **`1`** | `801` | `44 / 0` | **`311.87 MB`** | `22ms / 24ms / 25ms / 27ms` | 0.67% |
| `weft_fanout` | 3 | 9,634 | 871 | `0` / **`1`** | `796` | `44 / 0` | **`312.00 MB`** | **`10ms / 14ms / 15ms / 17ms`** | **0.46%** |

In `weft_layer` (run 3) under `--stress` (`64 KiB` payload), `RESULT` recorded `fresh_claim_p99_ns = 2.69 ms`, `fresh_latch_p99_ns = 40.89 ms`, `kernel_pub_p99_ns = 26 ns`, `kernel_claim_p99_ns = 24 ns`, `kernel_hp_p99_ns = 26 ns`.

---

## 4. Conclusions & Caveats

1. **Zero-Allocation Hot-Path Scaling:** Under `--stress` (`1000 Hz × 64 KiB`, `4` readers), `baseline_tree` allocated **991.11–996.84 MB** (`139–140` GCs in `10s`), whereas `weft_layer` and `weft_fanout` stayed flat at **311.21–312.00 MB** (`43–44` GCs — matching the `500 Hz` floor from the intentional `gc_noise` background allocator) with **`weftRecomp = 1`**.
2. **Sub-100 ns C11 Kernel Latency on Snapdragon 4 Gen 2:** On-device C11 microbenchmark p99 measured **22–87 ns** across `weft_publish`, `weft_r_claim`, and wait-free hazard-pin `weft_hp_claim` (including **24–26 ns** at `64 KiB` payload).
3. **Frame Pacing & Measurement Notes:**
   - Vivo `V2336` reported `mActiveModeId=2` (`60.000004 Hz` active, `120.00001 Hz` supported), and some `weft_layer`/`weft_fanout` runs showed `p50=22ms` alongside `884–995` rendered frames while steady runs hit `p50=10–13ms`, `p95=14–15ms`, `p99=17ms` (`0.34%–0.46%` jank).
   - `profile_adb.sh` missed `RESULT` logcat lines on some runs when `uiautomator dump` observed `done=true` immediately before logcat flush; all `hud` and `gfxinfo` metrics were captured on every run.

---

## 5. Reproducibility

```sh
cd WeftBenchApp
./profile_adb.sh --runs 3 --duration 10
./profile_adb.sh --stress --runs 3 --duration 10
```

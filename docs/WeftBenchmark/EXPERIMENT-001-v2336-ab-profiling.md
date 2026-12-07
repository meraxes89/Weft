# Experiment 001 — Real-Device A/B Profiling on Vivo V2336 (Android 16)

- **Date:** 2026-12-07
- **Device Under Test (DUT):** Vivo `V2336` (`V2327C1`), Android 16, connected via `adb` wireless debugging (`192.168.1.40`)
- **Harness:** [WeftBenchApp](../../WeftBenchApp/README.md) release APK (`<profileable android:shell="true" />`), consuming `android/` (`weft-core`, `weft-compose`) via Gradle composite build
- **Status:** Complete (all 3 phases measured on physical hardware)

---

## 1. Hypothesis & Experimental Design

### Objective
Measure whether the C11-backed Weft Triad Protocol (`Weft`, `weftDrawWords`, `weftDraw`, `weftGraphicsLayer`) and Fan-out Ring (`WeftFanoutBroadcaster`, `WeftFanoutReader`) outperform standard Jetpack Compose (`MutableStateFlow<FloatArray>` + `collectAsState()`) under identical producer workloads on a physical Android device.

### Independent Variables
- **Mode (`mode`):**
  - `baseline`: `MutableStateFlow<FloatArray>` collected in `BaselinePane` (`Canvas` lambda only).
  - `baseline_tree`: `MutableStateFlow<FloatArray>` driving 64 spectrum `Box`es + 32 moving particle `Box`es + `Text` peak in composition (recomposition + layout + draw).
  - `weft_words`: `Steward` → native C11 `Weft` (`TriadNative`) + `Modifier.weftDrawWords` (`IntArray` draw-phase read).
  - `weft_layer`: `Steward` → native C11 `Weft` + `Modifier.weftDrawWords` + 64/32 `Modifier.graphicsLayer` `RenderNode` updates (0 recompositions, 0 layout passes).
  - `weft_buf`: `Steward` → native C11 `Weft` + `Modifier.weftDraw` (`DirectByteBuffer` draw-phase read).
  - `weft_fanout`: `WeftFanoutBroadcaster` + `WeftFanoutReader` (`slotCount=8`) with `readers=2` (UI reader + 1 concurrent background reader).
- **Publish rate (`hz`):** `240` Hz (light/medium) and `500` Hz (heavy).
- **Payload size (`payload_floats`):** `256` floats (`1 KB`) and `4096` floats (`16 KB`).
- **Background GC noise (`gc_noise`):** `false` (isolated) and `true` (`128 KB` allocation every `4 ms` on a background thread).

### Dependent Variables
- **Frames & Latency:** `adb shell dumpsys gfxinfo dev.weft.bench` (`Total frames rendered`, `Janky frames %`, `50th`/`90th`/`95th`/`99th` percentile frame times).
- **Recomposition & Draw Counts:** `SideEffect` recomposition counters (`baseRecomp`, `weftRecomp`) and `DrawScope` counters (`baseDraw`, `weftDraw`).
- **Heap Churn & GC:** `Debug.getRuntimeStat("art.gc.gc-count")`, `art.gc.blocking-gc-count`, and `art.gc.bytes-allocated`.

---

## 2. Phase 1 — Initial Baseline Discovery (Light Load)

**Parameters:** `hz=240`, `payload_floats=256` (`1 KB`), `readers=2`, `gc_noise=false`, `duration=8s` (`weft_fanout` first captured at `10s`).

| Mode | Total Frames | Draws | Recomps | `gc` / `blkGc` | `bytes_allocated` | `gfxinfo` p50 / p95 / p99 | Jank |
|---|---:|---:|---:|---:|---:|---|---:|
| `baseline` | 495 | *(not captured)* | *(not captured)* | *(not captured)* | *(not captured)* | `12ms / 15ms / 20ms` | 0.81% |
| `weft_words` (`native_backed=true`) | 821 | 494 | 1 | `0 / 0` | `2,213,568 B` (`2.21 MB`) | `23ms / 27ms / 30ms` | 0.73% |
| `weft_buf` (`native_backed=true`) | 818 | 493 | 1 | `0 / 0` | `2,180,800 B` (`2.18 MB`) | `23ms / 29ms / 31ms` | 0.73% |
| `weft_fanout` (10s sweep) | 748 (826 in 8s) | 612 | 1 | **`200 / 0`** | **`1,439,467,312 B` (`1.44 GB`)** | `25–27ms / 31–38ms / 40–44ms` | 0.85–0.94% |

### Observations & Root-Cause Diagnosis
1. **Regressions Found in `weft_fanout` (`1.44 GB` allocated, `200` GCs):**
   - `FanoutVhBridge.java` used `MethodHandle.invokeWithArguments(...)` for minSdk 24 compatibility, boxing every `int`/`long` and allocating `Object[]` on every word read/write in `Fanout.kt`.
   - `WeftFanoutBroadcaster.begin()` also allocated `duplicate()` + `slice()` `ByteBuffer` wrappers on every frame.
2. **Producer Wrapper Allocation in `Weft.wBegin()` (`~2.2 MB`):**
   - `Weft.wBegin()` called `TriadNative.weftWriterBuffer()` (`NewDirectByteBuffer` in C) on every `publish()`.
3. **Measurement Gap:**
   - `adb logcat -d -s WeftBench:I` dropped `RESULT` lines for `baseline` and `weft_fanout` (in the 8s run) on `V2336`.

### Interventions Applied
- **PR #66 (`perf/zero-alloc-fanout-and-wbegin`):**
  - Cached a single reusable `nativeWriteBuf` `DirectByteBuffer` in `Weft` (`Weft.kt`) and passed it to `TriadNative.weftPublish(nativeHandle, nativeWriteBuf, ...)`.
  - Added `fanoutBeginSlot` to `weft_jni.c` + `TriadNative.kt` and wired `WeftFanoutBroadcaster` / `WeftFanoutReader` to `TriadNative.fanoutCreateForeign` / `fanoutReaderCreateForeign` over `ring`, caching `slotSlices`, `nativeFillBuf`, and `nativeViewBuf`.
- **PR #67 (`feat/heavy-load-bench`):**
  - Added `baseline_tree` and `weft_layer` modes, scaled `drawBenchmarkScene` up to 512 bars + 256 orbital particles, and moved `gc`, `blkGc`, `allocMB`, and `done` directly into the HUD polled via `uiautomator dump`.

---

## 3. Phase 2 — Post-Fix Verification (`hz=240`, `floats=256`, `gc_noise=false`, `8s`)

| Mode | Total Frames | Draws (8s) | Recomps | `gc` / `blkGc` | `bytes_allocated` | `gfxinfo` p50 / p95 / p99 | Jank |
|---|---:|---:|---:|---:|---:|---|---:|
| `baseline` | 484 | — | — | — | — | `14ms / 18ms / 20ms` | 0.62% |
| `weft_words` (`native_backed=true`) | **1,033** | **954** | **1** | **0 / 0** | **2.89 MB** | **`9ms / 13ms / 14ms`** | **0.19%** |
| `weft_buf` (`native_backed=true`) | 3,686 *(25s poll)* | — | — | — | — | `13ms / 14ms / 17ms` | 0.11% |
| `weft_fanout` (`native_backed=true`) | **1,058** | **953** | **1** | **0 / 0** | **2.82 MB** | **`13ms / 13ms / 14ms`** | **0.19%** |

**Delta on `weft_fanout`:** Allocations dropped **510×** (`1,439.47 MB` → `2.82 MB`), `gc_count` dropped from `200` → `0`, `p99` dropped from `40–44ms` → `14ms`, and jank dropped from `0.85–0.94%` → `0.19%`.

---

## 4. Phase 3 — Heavy-Load Stress Sweep (`hz=500`, `floats=4096`, `gc_noise=true`, `8s`)

**Parameters:** `hz=500`, `payload_floats=4096` (`16 KB` per publish = `~8 MB/s`), `readers=2`, `gc_noise=true` (`128 KB` / `4 ms`), `duration=8s`. Captured deterministically via `profile_adb.sh` (`uiautomator dump` polling until `done=true`).

| Mode | Total Frames | Draws / Recomps | `gc` / `blkGc` | `allocMB` | `gfxinfo` p50 / p90 / p95 / p99 | Jank |
|---|---:|---|---:|---:|---|---:|
| `baseline` (`StateFlow` Canvas) | 479 | `478` / `1` | `44 / 0` | `329.33 MB` | `13ms / 17ms / 18ms / 28ms` | 1.04% |
| `baseline_tree` (64+32 Composables) | 495 | `—` / `490` | `47 / 0` | `353.94 MB` | `14ms / 23ms / 26ms / 31ms` | 1.41% |
| `weft_words` (`weftDrawWords`) | 681 | `589` / `1` | `33 / 0` | `246.30 MB` | `25ms / 30ms / 32ms / 38ms` | 1.03% |
| `weft_layer` (`graphicsLayer` + `weftDrawWords`) | **671** | `589` / **`1`** | `34 / 0` | `252.96 MB` | **`13ms / 16ms / 18ms / 20ms`** | **0.60%** |
| `weft_buf` (`weftDraw` ByteBuffer) | 685 | `595` / `1` | **`32 / 0`** | `245.43 MB` | `26ms / 34ms / 36ms / 44ms` | 1.02% |
| `weft_fanout` (C11/NEON Ring, 2 readers) | **685** | `588` / `1` | `33 / 0` | **`243.63 MB`** | `25ms / 30ms / 32ms / 38ms` | 0.88% |

---

## 5. Conclusions & Caveats

1. **Compose Tree vs `RenderNode` Layer (`weft_layer` vs `baseline_tree`):**
   - `weft_layer` eliminated **489** full recomposition/layout passes (`1` vs `490`), delivered **+35.5% more frames** (`671` vs `495`), cut `p99` frame time by **35%** (`20ms` vs `31ms`), cut jank by **2.3×** (`0.60%` vs `1.41%`), and reduced heap allocations by **100.98 MB** (`252.96 MB` vs `353.94 MB`, `34` GCs vs `47`).
2. **Heap & GC Pressure (`500 Hz × 16 KB`):**
   - Across all Weft modes (`243.63–252.96 MB`), total allocations stayed **~83–110 MB lower** than `baseline` (`329.33 MB`) and `baseline_tree` (`353.94 MB`), saving `11–15` GC cycles in 8 seconds. (The `~243 MB` floor in all modes reflects the intentional `gc_noise=true` background allocator.)
3. **Canvas Draw-Pipelining Caveat (`weft_words` / `weft_buf` / `weft_fanout`):**
   - Driving `withFrameNanos` at 120 Hz while recording 768 `Canvas` primitives (`512` `drawRect` + `256` `drawCircle`) exceeded the 8.33 ms RenderThread budget per frame, queueing ~1 frame in RenderThread (`p50=25–26ms` in `gfxinfo` despite rendering `681–685` frames vs `baseline`'s `479`). When driving `Modifier.graphicsLayer` (`weft_layer`) instead of re-recording 768 `Canvas` primitives, `p50` returned to `13ms` and `p99` to `20ms`.

---

## 6. Reproducibility

```sh
cd WeftBenchApp
./gradlew :app:installRelease
./profile_adb.sh --hz 500 --floats 4096 --duration 8 --gc-noise true
```

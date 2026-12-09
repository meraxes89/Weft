# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed
- **Sample-app boot-gate drive (`sample-app`, `MainActivity.kt`, `LmkReattachTest.kt`):** `WeftSampleScreen` now advances `WeftBootGate.markFirstFrameDrawn()` after its first frame and only then constructs the `Steward` ViewModel (which resolves its native handle once at construction), and `LmkReattachTest` advances the gate in `@Before` for both the stage and fresh verify processes. Restores the C11-native backend in the sample/emulator tests under the 0.5.0 `deferBootInit=true` default, which previously left the deferred `TriadNative` load with no driver and pinned the JVM fallback.

## [0.6.0] - 2026-12-09

### Added
- **Warm Sheet Slot & Collector Gate (`weft-compose`, `WeftWarmSheetSlot.kt`):** Added `WeftWarmSheetSlot`, `WeftWarmSheetState`, and `LocalWeftCollectorActive` so heavy expanded sheets remain unmounted during `Frame0`, mount once post-boot (`WeftBootStage.Warmed`), and park collectors + skip placement/draw when collapsed (`0` cold compositions and `0` FBO allocs on expand/collapse). Backed by `WeftWarmSheetStateTest`.
- **Single-Node Card Draw Primitive (`weft-compose`, `WeftDirectCardNode.kt`):** Added `Modifier.weftDirectCard` (`DrawModifierNode`) and `WeftTextPrewarmCache` to draw rounded card surfaces, scrims, and pre-measured `TextLayoutResult`s in 1 node without UI-thread text shaping during flings.
- **Wake Lease Diagnostics (`weft-compose`, `WeftWakeAuthority.kt`):** Added `WeftWakeAuthority.activeLeaseSnapshot()` to pinpoint paused-idle frame leaks (`"[]"` when parked). Backed by `WeftWakeAuthoritySnapshotTest`.
- **Runtime Kill Switches (`weft-core`, `WeftConfig.kt`):** Added `enableWarmSheetSlot`, `enableDirectCardNode`, and `enableLeaseTripwire`.

## [0.5.0] - 2026-12-09

### Added
- **Cold-Start `WeftBootGate` & Runtime `WeftConfig` (`weft-core`, `WeftBootGate.kt`, `WeftConfig.kt`, `ADR-0005`):** Added `WeftBootStage` (`Frame0 -> PostFrame1 -> Warmed`) and `WeftConfig` runtime kill switches (`deferBootInit`, `enableSheetMorphProxy`, `multiRatePlaybackPlanes`, `enableScrollPipeline`), deferred `TriadNative` `System.loadLibrary("weft_core")` past Frame 1, gated `WeftShaderWarmupEffect` on `WeftBootStage.Warmed`, and added `weft-compose/src/androidMain/baseline-prof.txt`. Backed by `WeftBootGateTest`.
- **5-State `WeftSheetMorphHost` & `WeftMorphAnchors` (`weft-compose`, `WeftSheetMorph.kt`):** Added `WeftMorphState` (`Collapsed -> Expanding -> ExpandedShell -> Hydrated -> Collapsing`), `FloatArray(16)` `WeftMorphAnchors`, and `WeftSheetMorphHost` keeping heavy expanded subtrees unmounted during morphs and hydrating deferred content 1 frame after settle. Backed by `WeftMorphAnchorsTest`.
- **Multi-Rate `WeftRenderPlaneHost` (`weft-compose`, `WeftRenderPlaneHost.kt`):** Added 3-plane coordinator splitting `0.25x` (`32 px`-quantized) `24-30 Hz` `AmbientPlane`, `1.0x` `0 Hz` cached `StaticChromePlane`, and `1.0x` `120 Hz` direct-canvas `MotionPlane`. Backed by `WeftRenderPlaneHostTest`.
- **Zero-Recomposition Scroll Pipeline (`weft-compose`, `WeftScrollPipeline.kt`):** Added `WeftScrollVelocityBus`, `Modifier.weftTrackScroll`, `Modifier.weftScrollShed`, and `WeftLazyPrefetchHost` lookahead helpers. Backed by `WeftScrollVelocityBusTest`.

## [0.4.0] - 2026-12-08

### Added
- **Draw-Phase-Only `WeftPhaseScope` & `WeftSnapshotGuard` (`weft-compose`, `WeftPhaseScope.kt`, `ADR-0004`):** Added `WeftAnimatedPhaseSource`, `rememberWeftPhaseSource`, `Modifier.weftPhaseCanvas`, `Modifier.weftPhaseLayer`, and `WeftSnapshotGuard` (`Snapshot.current.readObserver` tripwire) so 120 Hz animations never trigger Compose recomposition. Backed by `WeftSnapshotGuardTest`.
- **Zero-Collector `WeftSheetMorph` (`weft-compose`, `WeftSheetMorph.kt`):** Added `WeftSheetPhase`, `WeftSheetMorphController`, and `WeftSheetMorphOverlay` (`Modifier.weftLayer` + 1-frame `GraphicsLayer` snapshot proxy). Backed by `WeftSheetMorphTest`.
- **Sibling-Isolated `0.25x` `WeftBackdrop` (`weft-compose`, `WeftBackdrop.kt`):** Added `WeftBackdropConfig` (`32 px`-quantized `0.25x` scaling), `WeftBackdropGate` (fling velocity hysteresis `> 1200 px/s` freeze / `< 400 px/s` resume), and `WeftGlassSiblingContainer`. Backed by `WeftBackdropGateTest`.
- **Fling-Aware `WeftTexturePool` (`weft-compose`, `WeftTexturePool.kt`):** Added `WeftTexturePool` (`24 MB` LRU, `<= 360 px` clamping, fling gate) and KMP `decodeHardwareBitmap` (`ImageDecoder.ALLOCATOR_HARDWARE` on Android API 28+, Skia scale on Skiko). Backed by `WeftTexturePoolTest`.

### Changed
- **Deprecated `rememberWeftAnimatedPhase` (`DeprecationLevel.ERROR`):** Migrated callers to draw/layer-phase `rememberWeftPhaseSource` + `Modifier.weftPhaseCanvas` / `Modifier.weftPhaseLayer`.

## [0.3.2] - 2026-12-08

### Added
- **Global KMP Idle-Park Authority (`weft-compose`, `WeftWakeAuthority.kt`):** Added `WeftWakeAuthority`, `WeftWakeLease`, `rememberWeftWakeLease`, and zero-recomposition `rememberWeftAnimatedPhase` backed by `WeftFrameScheduler` (`Choreographer` on Android, `SkikoFrameScheduler` on iOS/Desktop/WASM) so paused/idle animations drop to 0 VSYNC callbacks. Backed by `WeftWakeAuthorityTest`.
- **Idempotent Shader Pre-Warm (`weft-compose`, `WeftShaderWarmup.kt`):** Added `WeftShaderWarmup` and `WeftShaderWarmupEffect` to pre-compile AGSL/SkSL specs post-first-frame before user scroll.
- **Process-Wide KMP Telemetry (`weft-core`, `WeftTelemetry.kt`):** Added `WeftTelemetry` / `WeftTelemetrySnapshot` with cross-platform `WeftAtomicLong` / `WeftAtomicInt` counters (`activeWakeLeases`, `totalFramesDrawn`, `idleParkedWindows`, `backdropReRecords`, `backdropSkippedByGate`, `shaderWarmupsCompleted`), wired into `WeftWakeAuthority`, `WeftFrameHub`, and `WeftClaimGate`.

### Changed
- **Faster Release Pipeline (`.github/workflows/release.yml`):** Added NDK/CMake/`~/.konan` caching (`actions/cache@v4`), removed redundant `needs: [android]` serialization on `publish-release`, enabled `--parallel --build-cache`, and scoped release AAR builds to `:weft-core` and `:weft-compose`.

## [0.3.1] - 2026-12-08

### Fixed
- **First-word sweep bounds, lifted-word clip orientation & soft wipe feathering (`weft-compose`, `WeftTextSweepNodes.kt`):** Extracted `WeftSweepDrawKernel` shared by `WeftTextSweepNode` and `WeftTextSweepStandaloneNode`; fixed Step A per-line swept bounds to expand `[spanLeft[i], frontier]` (LTR) / `[frontier, spanRight[i]]` (RTL) so word `0` on every visual line stays painted in `sungColor`; fixed the inverted `unsungColor` / `sungColor` `clipRect`s in Step D for both LTR and RTL lifted words; added `WeftTextSweepStyle.featherWidthPx` (default `14f`) with a pre-allocated 5-step soft wipe across the moving frontier (`0 B/frame`), backed by `WeftTextSweepNodeTest`.
- **R8 `@CriticalNative` JNI keep rule (`weft-core`, `consumer-rules.pro`):** Added `-keep class dev.weft.CriticalNativeBridge { *; }` so downstream R8 builds never strip uncalled `@CriticalNative` methods registered atomically by `JNI_OnLoad` `RegisterNatives`.

## [0.3.0] - 2026-12-08

### Added
- **5-Target KMP `commonMain` Migration & Atomic Maven Publishing (`0.3.0`, Issue #76 Workstream 5, `ADR-0003`):** Migrated `weft-core` and `weft-compose` to Kotlin Multiplatform (`androidTarget`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `wasmJs`) with JetBrains Compose Multiplatform `1.7.3`, zero-alloc `expect class WeftFloatView` / `WeftIntView` / `WeftByteView` (`actual typealias = java.nio.*Buffer` on Android/JVM), `WeftSlotChannel` cross-platform backends (C11 NDK on `androidMain`, pure-JVM `DirectByteBuffer` ring on `jvmMain`, pre-allocated `ByteArray` ring on `nonJvmMain`), `commonMain` `Modifier.weftLayer` / `WeftFrameHub` / `Modifier.weftShader*` / `WeftBitmapTexture` / `Modifier.weftTextSweep` (`ClipOp.Difference`) / `Modifier.weftCanvasScope` / `Modifier.weftPlayheadCanvas` / `rememberWeftSlotChannel` / `rememberWeftPlayheadChannel`, `skikoMain` (`withFrameNanos` + Skia `RuntimeEffect` / `Image`), `weft-bom` multi-target constraints, `scripts/verify_maven_metadata.py` `.module` verifier, and atomic `macos-14` 5-target GitHub Packages release in `release.yml`.
- **Thresholded `activeLineIndex` bridge + `Modifier.weftTextSweep` (Issue #76 Workstream 3):** `WeftTimestampIndex` (O(1) hinted fast path, O(log N) binary-search seeks, FIRST/LAST tie-break, interlude end-mask), unboxed `WeftIndexExtractor` fun interface, `WeftIndexObserver`/`rememberWeftDiscreteInt`/`WeftDiscreteIntEffect` emitting strictly on discrete index transitions (0 recompositions on 50 ms ticks), `WeftSweepSegments` flat primitive contracts, `WeftCompiledTextSweep` layout-time per-visual-line sub-span compiler (line-end X via `getLineLeft/Right`, BiDi run direction, combining-mark box fallback, wrapped-word duration subdivision — 0 TextLayoutResult queries during draw), `WeftSweepMath` LTR/RTL frontier + emphasis envelope, `WeftGlowPalette` 32-entry constant-sigma quantized-alpha `Shadow` LUT, and `WeftTextSweepNode`/`WeftTextSweepStandaloneNode` 3-pass `clipOutRect` draw engine with per-line temporal culling and bounded (<= 250 ms) dead-reckoning. `WeftFrameHub`'s `WeftHubSubscriber`/`attach`/`detach` became public so hub-backed sweep rows and index observers multiplex onto the single claim pass.
- **`dev.weft.playhead` media playhead channel (`weft-core`, Issue #76 Workstream 4):** `WeftPlayheadLayout` 32-byte little-endian binary slot contract (`positionMs`/`durationMs`/`speed`/`flags[PLAYING|DISCONTINUITY|BUFFERING]`/`seekEpoch`/`reserved`), `WeftPlayheadChannel` — a zero-allocation lock-free producer over the 8-slot hazard-pin fanout implementing `AutoCloseable` + `WeftWakeable` (Dekker-safe AutoPark wake on `publish`/`publishSeek`, monotonic `seekEpoch` bump on seeks), `WeftPlayheadConfig` presets (`Direct`/`Sweep`/`Steady`), and `WeftPlayheadExtrapolator` — a velocity-feedforward phase-locked loop (`p_k = x_{k-1} + dt*v`, residual bleed over `catchUpMs`) delivering 0.0 ms steady-state lag at 0.5x–2x speeds with `C.TIME_UNSET` duration safety, clock-skew clamping, seek/snap-threshold immediate backward snapping, monotonic jitter protection, and automatic stall quiescence (`stepIntermediateFrame()` returns `false` past `maxExtrapolationMs` or while paused). `Layout`/`Config`/`Extrapolator` are pure Kotlin (KMP-ready).
- **`BaseWeftDrawNode` + `Modifier.weftCanvasScope` / `Modifier.weftPlayheadCanvas` (`weft-compose`, Workstream 4):** the shared slot-claiming / `Choreographer.FrameCallback` / `FreshnessRing` / `releaseSlot` / reader-swap / `WeftIdlePolicy` / `WeftClaimSource` lifecycle extracted into one abstract base node (three-branch VSYNC rule: 120 Hz intermediate invalidation while playing, 0 draws when paused, AutoPark Choreographer parking with ≤ 1 VSYNC producer wake); `WeftCanvasNode` refactored onto it with unchanged external API; `WeftCanvasScopeNode` (static DrawScope drawer, `drawContentAfter` support) and `WeftPlayheadCanvasNode` (extrapolator-fed, `weftPlayheadCanvasExact` sub-millisecond overload, Composable `weftPlayheadCanvas(channel, ...)` overload defaulting to `WeftIdlePolicy.AutoPark(12, channel)`). Unboxed SAM drawers: `WeftCanvasScopeDrawer` compiles to `(DrawScope, FloatBuffer, IntBuffer, long) -> void` and `WeftPlayheadDrawer` to `(DrawScope, long, long, boolean) -> void` — zero `Long`/`Boolean` autoboxing at 120 Hz.
- **`WeftSlotSource.byteView(slot)` (`weft-compose`):** byte view on the internal slot-source abstraction (implemented by `WeftSlotReaderSource`, `WeftHeddleSlotSource`, and the test fake) so Workstreams 3–4 read `WeftPlayheadLayout`'s 32-byte struct straight from any slot source.
- **Workstream 4 test suite:** `WeftPlayheadExtrapolatorTest` (7 falsifiable PLL cases), `WeftCanvasScopeNodeTest` (static slot gating + slot release on detach, 120 Hz playhead redraw vs 0 draws when paused, AutoPark park + immediate scrub wake), and `WeftPlayheadChannelTest` (native host-JVM layout packing / `publishSeek` epoch roundtrip); existing `WeftCanvasNodeTest` assertions verified green after the `BaseWeftDrawNode` refactor.
- **Choreographer-driven `GraphicsLayer` / `RenderNode` pipeline (`Modifier.weftLayer`, Issue #76 Workstream 1):** `WeftLayerScope` zero-boxing receiver (unboxed `frameTimeNanos`/`prodTimestampNs`/`ageNanos`/`ageSeconds`/`widthPx`/`heightPx`/`density`, pre-mapped `floats`/`ints` direct-buffer indexed views, direct `GraphicsLayer` setters), `WeftLayerNode` on the Compose 1.7+ explicit `requireGraphicsContext().createGraphicsLayer()` + `placeWithLayer(0, 0, layer)` architecture (never the lambda overload) with `shouldAutoInvalidate = false`, `WeftFrameHub` + `rememberWeftFrameHub` multiplexing 1 `WeftSlotReader` + 1 `Choreographer.FrameCallback` to unlimited siblings via an intrusive list, `WeftIdlePolicy.Continuous`/`AutoPark` idle power management, and the quantized `WeftBlurCache` — 0 recompositions, 0 re-measures, 0 re-layouts, 0 B/frame hot-path allocation.
- **`WeftWakeable` producer wake hook (`weft-core`):** `WeftAtomicWakeChannel` over a single 4-byte `AtomicInteger` with a pre-allocated `Runnable` posted to the UI looper, closing the AutoPark lost-wakeup race with a Dekker re-check; wake fast path is one relaxed atomic load.
- **`WeftLayerNodeTest` / `WeftFrameHubTest`:** plain-JUnit falsifiable checks per spec §10.1 (invalidate-on-new-slot-only, slot release on detach/reader-swap/disable, channel-closed teardown, single-claim fan-out to 15 siblings, exclusive-consumer guard, AutoPark park + producer wake, blur-cache threshold/bucket identity).
- **`WeftSlotReader.byteView(slot)` (`weft-core`, StreamifyWeft Workstream 2, Refs #76):** pre-mapped per-reader native-order direct `ByteBuffer` views (duplicated once at reader construction, 0 B/frame) with independent cursor state per reader, plus the documented little-endian ARM64 `ARGB_8888` (`0xAABBGGRR`, byte order `[R, G, B, A]`) raw-data texture packing contract.
- **Ping-pong `WeftBitmapTexture` (`weft-compose`, `dev.weft.compose.texture`):** dual pre-allocated `Bitmap` + `BitmapShader` pair (`front = front xor 1`) eliminating UI↔RenderThread pixel races and stale `SkShader*` caching; `DATA_RAW` mode (LINEAR_SRGB + `setInputBuffer`, bypassing sRGB gamma & alpha premultiplication) vs `COLOR_SRGB`; zero-allocation `uploadIfNew(reader)` / epoch-deduplicated `uploadSlot(epoch, buf)` and clean `close()` slot release.
- **`Modifier.weftShaderEffect` / `Modifier.weftShaderDraw` + `WeftUniformScope` (`weft-compose`, `dev.weft.compose.shader`):** dual-mode AGSL integration — Direct Draw Mode (`DrawModifierNode` + pre-allocated `Paint` + in-place `RuntimeShader` mutation + `invalidateDraw()`, strictly 0 B/frame at 120 Hz) and RenderEffect Mode (`LayoutModifierNode` + explicit `GraphicsLayer` via `requireGraphicsContext().createGraphicsLayer()` + `placeable.placeWithLayer(0, 0, layer)` + cursor-indexed `UniformDirtyTracker` with flat `FloatArray`/`IntArray`/`LongArray` epsilon checks) so steady-state frames emit 0 `createRuntimeShaderEffect` calls and 0 `invalidateLayer()` calls. API isolation: zero `RuntimeShader`/`RenderEffect` references in public signatures, dispatched behind internal `WeftShaderBackend` (`@RequiresApi(33)` `Agsl33Backend`, `@RequiresApi(31)` `Blur31Backend` with a self-contained 0.5 px quantized blur cache, `NoOpCompatBackend`).
- **`WeftClaimGate` / `WeftClaimSource` / `WeftClaimEpoch` (`weft-compose`, `dev.weft.compose.pacer`):** zero-allocation backdrop FBO capture pacer with claim-epoch gating, minimum wall-time interval (0.5 ms jitter slack), claim cadence divisor, and adaptive GPU frame-budget backoff (3 hot frames step 60 Hz → 30 Hz; 30 cool frames recover).
- **Robolectric 4.14.1 test dependency (`weft-compose`)** and the Workstream 2 spec test suite: `WeftSlotReaderByteViewTest` (`weft-core`), `WeftBitmapTextureTest`, `WeftShaderApiIsolationTest` (`@Config(sdk = [26, 30, 31, 32, 33, 35])`), `UniformDirtyTrackerTest`, and `WeftClaimGateTest`.
- **Wait-free Hazard-Pin Fanout (`core/c/fanout_hp.{h,c}`):** 8 pre-faulted `mmap` slots for up to 6 zero-copy readers with `alignas(128)` per-reader hazard pins, Dekker `seq_cst` fencing, and `__builtin_ctz` (`RBIT/CLZ`) slot selection (`ADR-0002`).
- **Fixed 8 KB C11 Histogram & Monotonic Timer (`core/c/weft_hist.h`):** Zero-alloc log-linear histogram with ARM64 `cntvct_el0` reading and `p50`/`p99`/`p99.9` extraction.
- **Pre-mapped Slot Channels & `@CriticalNative` Bridge (`WeftSlotChannel.kt`, `CriticalNativeBridge.kt`, `weft_jni.c`):** Zero-copy `DirectByteBuffer` views cached at init, API 34+ `@CriticalNative` transitions (with API 24–33 fallback), `-moutline-atomics` on `arm64-v8a`, native `clock_nanosleep` pacing, and optional JVMTI `libweft_alloc_audit.so`.
- **Zero-Snapshot `WeftCanvasNode` (`weft-compose`):** `Modifier.weftCanvas` driven by `Choreographer.FrameCallback` + `DrawModifierNode.invalidateDraw()`, paired with batched `drawVertices` + `drawAtlas` rendering, `FrameMetrics` freshness tracking, ADPF hint sessions, and multi-run/stress/soak support in `WeftBenchApp` + `profile_adb.sh`.

### Changed
- **Deprecated `Modifier.weftGraphicsLayer` (`WARNING`, removal in `2.0.0`):** the static `Modifier.graphicsLayer` wrapper froze at frame 0; its backing driver is now a Choreographer-driven `DrawModifierNode` shim that re-runs the block on Triad sequence changes, and new code is directed to `Modifier.weftLayer` via `ReplaceWith`.

### Fixed

## [0.2.1] - 2026-12-07

### Added
- Wired `Steward` and `Weft` to `TriadNative` when `libweft_core.so` is loaded (using off-heap C11 triple buffers and pre-allocated `DirectByteBuffer`), including native `rSeq()`, `rMagic()`, `rPayloadLen()`, `rCanary()`, `reclaim()`, `epochVal()`, `isRevoked()`, and `debugState()`.
- Added `weftDrawWords` zero-allocation Compose draw modifier and upgraded `sample-app` `MainActivity` with multi-mode Compose visuals (`Orbit`/`Pulse`/`Wave`), live native backend/telemetry HUD, and `SampleAppEndToEndTest` Compose UI instrumented test.
- Added `.github/workflows/emulator.yml` for API 35 `connectedDebugAndroidTest` runs (PRs touching `core/c/**` or `android/**`, `workflow_dispatch`, and nightly).
- Added GitHub Packages Maven publishing (`dev.weft:weft-core`, `dev.weft:weft-compose`, `dev.weft:weft-bom`) to `release.yml`.

### Fixed
- Eliminated per-frame `DirectByteBuffer` wrapper allocation in `Weft.rLiveBuf(0)` when backed by `TriadNative`.
- Fixed `weft_jni.c` double-free when `weftRelease()` is called on a `steward`-owned handle before `stewardDestroy()`.

## [0.2.0] - 2026-12-07

### Added
- Added `TriadNativeJniTest` (`android/weft-core/src/test/kotlin/dev/weft/TriadNativeJniTest.kt`) and host-JVM `libweft_core.so` compilation in `_ci-android.yml` to verify C11 ↔ JNI end-to-end.
- Added `.github/workflows/release.yml` for tagged `v*` releases (C11 kernel tarball, release AARs, `sample-app` APK, and `SHA256SUMS.txt`).
- Added C11 `weft_bench` (`make bench`) for `weft_publish()`/`weft_r_claim()` p50/p99/p99.9 latency and throughput.
- Added `SampleFrameAllocTest` in `android/sample-app/` verifying zero-allocation hot-loop frames and `< 1 ms` p99 frame step latency.

### Changed
- Pruned unused Kotlin/Compose sprawl from `android/weft-core/` and `android/weft-compose/` (`BlendQ12`, `Governor`, `Recycler`, `RenderQos`, `Verified`, `GovernedFanoutConsumer`, `WeftGovernedDraw`).
- Reset repository scope to the C11 Triad Protocol kernel (`core/c/`) and Android NDK/Compose bindings (`android/`).
- Replaced 14 legacy CI workflows with a single `.github/workflows/ci.yml` running `gcc`/`clang` C11 tests, ASan/UBSan, TSan, and Android Gradle/NDK builds.
- Established `docs/` structure (`systems/`, `adr/`, `rfc/`, `playbooks/`) with `scripts/verify_docs.py` integrity checks.

### Removed
- Removed unrelated language ports, web/marketing site, tensor/cluster/compiler prototypes, synthetic benchmark suites, and legacy directive/report archives.

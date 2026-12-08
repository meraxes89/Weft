# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- **Choreographer-driven `GraphicsLayer` / `RenderNode` pipeline (`Modifier.weftLayer`, Issue #76 Workstream 1):** `WeftLayerScope` zero-boxing receiver (unboxed `frameTimeNanos`/`prodTimestampNs`/`ageNanos`/`ageSeconds`/`widthPx`/`heightPx`/`density`, pre-mapped `floats`/`ints` direct-buffer indexed views, direct `GraphicsLayer` setters), `WeftLayerNode` on the Compose 1.7+ explicit `requireGraphicsContext().createGraphicsLayer()` + `placeWithLayer(0, 0, layer)` architecture (never the lambda overload) with `shouldAutoInvalidate = false`, `WeftFrameHub` + `rememberWeftFrameHub` multiplexing 1 `WeftSlotReader` + 1 `Choreographer.FrameCallback` to unlimited siblings via an intrusive list, `WeftIdlePolicy.Continuous`/`AutoPark` idle power management, and the quantized `WeftBlurCache` — 0 recompositions, 0 re-measures, 0 re-layouts, 0 B/frame hot-path allocation.
- **`WeftWakeable` producer wake hook (`weft-core`):** `WeftAtomicWakeChannel` over a single 4-byte `AtomicInteger` with a pre-allocated `Runnable` posted to the UI looper, closing the AutoPark lost-wakeup race with a Dekker re-check; wake fast path is one relaxed atomic load.
- **`WeftLayerNodeTest` / `WeftFrameHubTest`:** plain-JUnit falsifiable checks per spec §10.1 (invalidate-on-new-slot-only, slot release on detach/reader-swap/disable, channel-closed teardown, single-claim fan-out to 15 siblings, exclusive-consumer guard, AutoPark park + producer wake, blur-cache threshold/bucket identity).

### Changed
- **Deprecated `Modifier.weftGraphicsLayer` (`WARNING`, removal in `2.0.0`):** the static `Modifier.graphicsLayer` wrapper froze at frame 0; its backing driver is now a Choreographer-driven `DrawModifierNode` shim that re-runs the block on Triad sequence changes, and new code is directed to `Modifier.weftLayer` via `ReplaceWith`.

### Fixed
- **Fixed 8 KB C11 Histogram & Monotonic Timer (`core/c/weft_hist.h`):** Zero-alloc log-linear histogram with ARM64 `cntvct_el0` reading and `p50`/`p99`/`p99.9` extraction.
- **Pre-mapped Slot Channels & `@CriticalNative` Bridge (`WeftSlotChannel.kt`, `CriticalNativeBridge.kt`, `weft_jni.c`):** Zero-copy `DirectByteBuffer` views cached at init, API 34+ `@CriticalNative` transitions (with API 24–33 fallback), `-moutline-atomics` on `arm64-v8a`, native `clock_nanosleep` pacing, and optional JVMTI `libweft_alloc_audit.so`.
- **Zero-Snapshot `WeftCanvasNode` (`weft-compose`):** `Modifier.weftCanvas` driven by `Choreographer.FrameCallback` + `DrawModifierNode.invalidateDraw()`, paired with batched `drawVertices` + `drawAtlas` rendering, `FrameMetrics` freshness tracking, ADPF hint sessions, and multi-run/stress/soak support in `WeftBenchApp` + `profile_adb.sh`.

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

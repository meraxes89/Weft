# ADR-0005: Multi-Rate Render Planes, 5-State Sheet Morph, Scroll Pipeline, and Boot Gate

- **Status:** Accepted
- **Date:** 2026-12-09
- **Subsystem:** [S04-compose-heddle](../systems/S04-compose-heddle.md)

## Context
Vivo `V2336` (`120 Hz`, Adreno 613) benchmarks of `Weft 0.4.0` eliminated idle redraws (`0 fps`) and playback recomposition storms (`44.41% -> 0.40%` jank), but exposed four non-leaf pipeline boundaries:
1. Eager native load, shader warmup, and backdrop init before `reportFullyDrawn()` inflated cold start (`624 ms`).
2. Mounting `NowPlayingScreenContent` on Frame 0 of sheet expand caused `9.87%` jank (`86` slow draw).
3. Full-resolution `1080x2400` ambient/blur passes pushed active playback into 3-vsync triple-buffer backpressure (`24 ms` p50).
4. Nested `LazyColumn` + `LazyRow` flings triggered `77` slow UI frames and `32` slow bitmap uploads (`13.25%` jank).

## Decision
1. **Runtime Kill Switches (`WeftConfig`):** Expose `deferBootInit`, `enableSheetMorphProxy`, `multiRatePlaybackPlanes`, and `enableScrollPipeline` (all `true` by default) so all four boundaries ship in one release while remaining individually bisectable at runtime.
2. **Cold-Start `WeftBootGate` + `baseline-prof.txt`:** Defer `TriadNative` `System.loadLibrary("weft_core")` to `PostFrame1` and `WeftShaderWarmupEffect` to `Warmed`, shipping ART baseline profile rules for Weft hot paths.
3. **5-State `WeftSheetMorphHost` & `WeftMorphAnchors`:** Decouple gesture physics (`WeftSlotChannel`) from composition (`Collapsed -> Expanding -> ExpandedShell -> Hydrated -> Collapsing`), animating a 4-primitive hardware proxy with `FloatArray(16)` bounds during morphs.
4. **Multi-Rate `WeftRenderPlaneHost`:** Separate `0.25x` quantized `24-30 Hz` `AmbientPlane`, `0 Hz` cached `StaticChromePlane`, and `120 Hz` direct-canvas `MotionPlane`.
5. **Draw-Phase Scroll Pipeline (`WeftScrollVelocityBus`, `Modifier.weftTrackScroll`, `Modifier.weftScrollShed`, `WeftLazyPrefetchHost`):** Keep scroll velocity and fast-fling LOD shedding out of Compose composition snapshots.

## Consequences
- All new primitives live in `commonMain` across Android, JVM, iOS, and WasmJS.
- Apps can adopt all four boundaries in a single integration PR without sacrificing bisection safety.

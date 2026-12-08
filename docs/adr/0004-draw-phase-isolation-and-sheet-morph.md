# ADR-0004: Draw-Phase-Only 120 Hz Phase Isolation, `WeftSheetMorph`, `0.25x` `WeftBackdrop`, and `WeftTexturePool`

- **Status:** Accepted
- **Date:** 2026-12-08
- **Extends:** [ADR-0003](0003-kmp-commonmain-abi.md)

## Context
Benchmarks of `Weft 0.3.2` on the Vivo V2336 (`120 Hz`, Adreno 613) showed `0 fps` settled idle and eliminated the `4,950 ms` shader compile outlier, but exposed three structural regressions when Compose code held onto 120 Hz `State<Float>` reads, offscreen `StateFlow` collectors, full-resolution (`1080x2400`) backdrop blurs coupled to a 120 Hz playhead sibling, and RenderThread `glTexSubImage2D` album-art uploads.

## Decision
1. **Draw-Phase-Only 120 Hz API (`WeftPhaseScope` + `WeftSnapshotGuard`):** Ban `State<Float>` / `FloatState` from 120 Hz Weft primitives (`rememberWeftAnimatedPhase` deprecated at `DeprecationLevel.ERROR`). All 120 Hz phase sampling runs inside `@WeftRenderPhaseDsl` (`Modifier.weftPhaseCanvas`, `Modifier.weftPhaseLayer`) with `WeftSnapshotGuard.assertNotInComposition()` rejecting any read when `Snapshot.current.readObserver != null`.
2. **Zero-Collector `WeftSheetMorph` Proxy:** Keep heavy expanded sheet trees unmounted while `WeftSheetPhase.Collapsed`; morph a single `GraphicsLayer` snapshot proxy via `WeftSlotChannel` during `WeftSheetPhase.Morphing` (capturing the expanded snapshot *before* unmounting on collapse).
3. **Sibling-Isolated `0.25x` `WeftBackdrop`:** Enforce a Layer 0 (`0.25x` `32 px`-quantized FBO gated by `WeftBackdropGate`) / Layer 1 (`120 Hz` interactive foreground) sibling split in `WeftGlassSiblingContainer`.
4. **Fling-Aware `WeftTexturePool`:** Clamp decoded cover art to `<= 360 px` (`24 MB` LRU), decode via `ImageDecoder.ALLOCATOR_HARDWARE` on Android API 28+, and defer GPU texture binding while fling velocity exceeds `2500 px/s`.

## Consequences
- Zero Compose recompositions/sec for 120 Hz phase animations and playhead sweeps; `1 Hz` text timestamps stay isolated via `WeftDiscreteIntEffect`.
- Zero `NowPlaying` `StateFlow` collectors while collapsed, restoring cold-start latency.
- Zero `glTexSubImage2D` stalls during Home flings.

# S04 — Compose Heddle

## Purpose
Jetpack Compose draw-phase integration (`android/weft-compose/src/main/kotlin/dev/weft/compose/`) that claims the latest frame during `DrawScope` without triggering Compose recomposition, plus the Choreographer-driven `GraphicsLayer` / `RenderNode` pipeline (`Modifier.weftLayer`, `WeftFrameHub`) and `android/sample-app/` as the standalone showcase.

## Sources
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftHeddle.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftModifiers.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftCanvasNode.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftLayerScope.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftLayerModifier.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftFrameHub.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftHubLayerNode.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftBlurCache.kt`
- `android/weft-core/src/main/kotlin/dev/weft/WeftWakeable.kt`
- `android/sample-app/src/main/kotlin/dev/weft/sample/MainActivity.kt`
- `android/sample-app/src/test/kotlin/dev/weft/sample/SampleFrameAllocTest.kt`
- `android/sample-app/src/androidTest/kotlin/dev/weft/sample/SampleAppEndToEndTest.kt`
- `android/sample-app/src/androidTest/kotlin/dev/weft/sample/LmkReattachTest.kt`
- `android/weft-compose/src/test/kotlin/dev/weft/compose/WeftLayerNodeTest.kt`
- `android/weft-compose/src/test/kotlin/dev/weft/compose/WeftFrameHubTest.kt`

## Boundary Rules
- `claim()` runs inside the draw phase / `Choreographer.FrameCallback` only (`weftDraw`, `weftDrawWords`, `weftCanvas`, `weftLayer`, `weftFrameHub`), never during composition or layout.
- `WeftCanvasNode` uses `DrawModifierNode` + `invalidateDraw()` (only when `claimNext()` returns a new slot `>= 0`) with zero Compose Snapshot state reads or writes, consuming pre-mapped `FloatBuffer` views from `WeftSlotReader` and recording `FreshnessRing` timestamps.
- No per-frame object allocations inside draw modifiers, `WeftLayerNode.doFrame()`, `WeftFrameHub.doFrame()`, `WeftLayerScope` property setters, or `WeftBlurCache.getOrNull()` (identity-guarded steady state).

## `Modifier.weftLayer` — Choreographer-driven explicit `GraphicsLayer` pipeline

### Why explicit `GraphicsLayer`, never the `placeWithLayer { ... }` lambda
The lambda overload attaches the owned layer to the child `NodeCoordinator` and re-runs its block only during `updateLayerParameters()` (placement / snapshot-read invalidation). Public `LayoutModifierNode.invalidateLayer()` walks **up** the coordinator chain and **never re-executes** `wrapped.updateLayerParameters()`, so a lambda-based layer driven by `invalidateLayer()` stays **frozen at frame 0**. `WeftLayerNode` therefore:

1. Creates an explicit layer via `requireGraphicsContext().createGraphicsLayer()` in `onAttach()`.
2. Places the child with `placeable.placeWithLayer(0, 0, layer = ownedLayer)` in `measure()`'s placement block (runs once; no Snapshot reads).
3. In `doFrame()`, mutates the `GraphicsLayer` properties directly (straight into Android `RenderNode` staging properties) and calls `invalidateLayer()` solely to schedule the HWUI RenderThread property sync.
4. `shouldAutoInvalidate = false` — `Element.update()` never re-triggers measure/layout.

Result: 0 recompositions, 0 measures, 0 placement passes, 0 SnapshotState reads per frame.

### `WeftLayerScope` (zero-boxing receiver)
`block: WeftLayerScope.() -> Unit` is a `Function1` over a single node-owned reusable receiver — no `FunctionN` primitive boxing (a `Function4<..., Long>` would allocate a 24-byte `java.lang.Long` per VSYNC). The receiver exposes unboxed `frameTimeNanos`, `prodTimestampNs`, `ageNanos`, `ageSeconds`, `widthPx`, `heightPx`, `density`; pre-mapped `floats` / `ints` direct-buffer views with absolute indexed access (`floatAt(i)` / `intAt(i)`, never `position`/`limit` mutation so shared readers never interfere); and direct `GraphicsLayer` setters. `Shape -> Outline` conversion is cached by shape identity + size, `transformOrigin` is packed to `pivotOffset` only on change, and the `renderEffect` setter is reference-identity-guarded to skip redundant RenderNode JNI calls.

### `WeftFrameHub` — 1 hazard pin, 1 Choreographer, N siblings
The C11 8-slot hazard-pin fanout supports at most 6 readers; 15 lyric rows with individual readers would overflow the pin limit and spin 15 Choreographer callbacks. `rememberWeftFrameHub(reader)` owns **one** `WeftSlotReader` + **one** `Choreographer.FrameCallback`, fanning a single ~30 ns `claimNext()` out to unlimited attached `WeftHubLayerNode`s via an intrusive doubly-linked list (0 iterator allocations, 0 mount allocations), with guaranteed same-slot frame coherence across siblings. Newly attached siblings are seeded with the hub's current slot at attach time (no LazyColumn frame-0 flash).

### Idle power (`enabled` gate, `WeftIdlePolicy`)
- `enabled: Boolean` — explicit gate for gesture-bounded UIs: `false` unregisters the Choreographer callback and releases the hazard pin while the RenderNode retains its last written visual state (0 idle VSYNCs).
- `WeftIdlePolicy.Continuous` — keep polling every VSYNC while attached (continuous 60/120 Hz streams).
- `WeftIdlePolicy.AutoPark(idleFrames, wakeChannel)` — after `idleFrames` idle VSYNCs: unregister the callback, release the pin, set the 4-byte `AtomicInteger` wake state to PARKED, and perform one final Dekker `claimNext()` re-check (closes the lost-wakeup race). The producer's `WeftAtomicWakeChannel.wakeIfParked()` (fast path: one relaxed atomic load) re-posts a pre-allocated `Runnable` to the UI looper, resuming frame delivery within <= 1 VSYNC so LTPO 120 Hz panels step down while idle.

### Slot safety invariants
Every claimed slot is released on `onDetach()`, `enabled: true -> false`, reader swap, and AutoPark park. `releaseSlot()` is never called on a `SLOT_CLOSED` result; `SLOT_CLOSED` stops VSYNC polling cleanly while the RenderNode preserves its last state. The `acquireExclusiveConsumer()` guard makes accidental raw-reader sharing between two standalone `weftLayer`s fail fast with a message directing callers to `rememberWeftFrameHub`.

### `WeftBlurCache`
One screen-scoped quantized `RenderEffect` pool shared across a `LazyColumn`: radius below `minVisibleRadiusPx` returns `null` (no GPU blur pass); at `stepPx = 0.5f`, a 0–24 px range is 49 buckets, each a cached `BlurEffect` instance returned by identity so `WeftLayerScope.renderEffect =` setters skip redundant RenderNode JNI calls. Steady-state and warmed transitions allocate 0 B. Safe no-op (`null`) below API 31.

## `Modifier.weftGraphicsLayer` deprecation
`weftGraphicsLayer` (the static `Modifier.graphicsLayer` wrapper) is **deprecated at `WARNING`** with `ReplaceWith("weftLayer(heddle) { ... }")` and removal scheduled for `2.0.0`: its `GraphicsLayerScope.(Weft)` block froze at frame 0 because nothing re-executed it on channel updates. Its backing driver is now a Choreographer-driven shim (`WeftGraphicsLayerNode`, a `DrawModifierNode` that claims on VSYNC and calls `invalidateDraw()` when the Triad sequence advances), so existing callers see live updates; the block runs against a no-op `GraphicsLayerScope` adapter, so migrating to `Modifier.weftLayer` is required for actual layer-property animation.

## Testing
`WeftLayerNodeTest` / `WeftFrameHubTest` (plain JUnit, deterministic `FakeWeftSlotSource` + `FakeWeftFrameScheduler`) cover the falsifiable checks from the `Modifier.weftLayer` spec §10.1: invalidate-on-new-slot-only, slot release on detach / reader swap / disable, zero Choreographer work while idle, single-claim fan-out to 15 siblings, the exclusive-consumer guard, AutoPark park + producer wake, channel-closed teardown, and `WeftBlurCache` threshold null + bucket identity.

# S04 — Compose Heddle

## Purpose
Jetpack Compose draw-phase integration (`android/weft-compose/src/main/kotlin/dev/weft/compose/`) that claims the latest frame during `DrawScope` without triggering Compose recomposition, plus the Choreographer-driven `GraphicsLayer` / `RenderNode` pipeline (`Modifier.weftLayer`, `WeftFrameHub`) and `android/sample-app/` as the standalone showcase.

## Sources
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftHeddle.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftModifiers.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftCanvasNode.kt` (refactored onto `BaseWeftDrawNode` in Workstream 4)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/BaseWeftDrawNode.kt` (shared Choreographer / hazard-pin / `WeftIdlePolicy` / AutoPark lifecycle, Workstream 4)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftCanvasScopeModifier.kt` (`Modifier.weftCanvasScope` + unboxed `WeftCanvasScopeDrawer` SAM)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftPlayheadCanvasModifier.kt` (`Modifier.weftPlayheadCanvas` / `weftPlayheadCanvasExact` + unboxed `WeftPlayheadDrawer` / `WeftPlayheadExactDrawer` SAMs)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftLayerScope.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftLayerModifier.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftFrameHub.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftHubLayerNode.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftBlurCache.kt`
- `android/weft-core/src/main/kotlin/dev/weft/WeftWakeable.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/shader/WeftUniformScope.kt` (public AGSL uniform receivers — zero API 31/33 framework types)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/shader/WeftShaderBackend.kt` (`Agsl33Backend` / `Blur31Backend` / `NoOpCompatBackend` SDK dispatch)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/shader/WeftUniformScopeImpl.kt` (cursor-indexed `UniformDirtyTracker`)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/shader/WeftShaderNodes.kt` (`WeftShaderEffectNode`, `WeftShaderDrawNode`)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/shader/WeftShaderModifiers.kt` (`Modifier.weftShaderEffect`, `Modifier.weftShaderDraw`)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/texture/WeftBitmapTexture.kt` (ping-pong zero-copy GPU texture bridge)
- `android/weft-compose/src/main/kotlin/dev/weft/compose/pacer/WeftClaimGate.kt` (`WeftClaimSource` / `WeftClaimEpoch` / `WeftClaimGate`)
- `android/sample-app/src/main/kotlin/dev/weft/sample/MainActivity.kt`
- `android/sample-app/src/test/kotlin/dev/weft/sample/SampleFrameAllocTest.kt`
- `android/sample-app/src/androidTest/kotlin/dev/weft/sample/SampleAppEndToEndTest.kt`
- `android/sample-app/src/androidTest/kotlin/dev/weft/sample/LmkReattachTest.kt`
- `android/weft-compose/src/test/kotlin/dev/weft/compose/WeftLayerNodeTest.kt`
- `android/weft-compose/src/test/kotlin/dev/weft/compose/WeftFrameHubTest.kt`
- `android/weft-compose/src/test/kotlin/dev/weft/compose/WeftCanvasScopeNodeTest.kt` (Workstream 4: static slot gating, 120 Hz playhead redraw vs paused quiescence, AutoPark park/wake)

## Boundary Rules
- `claim()` runs inside the draw phase / `Choreographer.FrameCallback` only (`weftDraw`, `weftDrawWords`, `weftCanvas`, `weftCanvasScope`, `weftPlayheadCanvas`, `weftLayer`, `weftFrameHub`), never during composition or layout.
- `WeftCanvasNode` uses `DrawModifierNode` + `invalidateDraw()` (only when `claimNext()` returns a new slot `>= 0`) with zero Compose Snapshot state reads or writes, consuming pre-mapped `FloatBuffer` views from `WeftSlotReader` and recording `FreshnessRing` timestamps. Since Workstream 4 the shared slot-claiming, Choreographer, `FreshnessRing`, `releaseSlot`, reader-swap, `WeftIdlePolicy`, and `WeftClaimSource` lifecycle lives in **`BaseWeftDrawNode`** — `WeftCanvasNode`, `WeftCanvasScopeNode`, and `WeftPlayheadCanvasNode` are thin draw specializations (one place for slot-safety, zero divergence).
- `BaseWeftDrawNode` obeys the strict three-branch VSYNC rule when `claimNext()` returns `-1`: (1) `onIntermediateFrame() == true` (playhead extrapolating while playing) → `invalidateDraw()` + re-post; (2) truly idle under `WeftIdlePolicy.Continuous` → NO draw, re-post (~30 ns `claimNext` poll); (3) idle under `WeftIdlePolicy.AutoPark(idleFrames, wakeChannel)` → after `idleFrames` consecutive idle VSYNCs, release the hazard slot, arm the pre-allocated wake `Runnable`, and STOP posting (`0` VSYNC wakeups/sec while paused; `WeftPlayheadChannel.publish()`/`publishSeek()` re-post it within ≤ 1 VSYNC via the Dekker-safe arm-then-re-check closure). `SLOT_CLOSED` stops polling cleanly without touching the freed arena.
- Unboxed SAM drawer discipline (Workstream 4, AOSP Catch #2): `WeftCanvasScopeDrawer` compiles to `(DrawScope, FloatBuffer, IntBuffer, long) -> void` and `WeftPlayheadDrawer` to `(DrawScope, long, long, boolean) -> void` — ZERO `Long`/`Boolean` autoboxing at 120 Hz. Call-site allocation guidance: pre-allocate `Path()`/`Paint()`/`Stroke()` via `remember { ... }` and call `path.rewind()` inside the drawer (never `Path()` in a draw).
- No per-frame object allocations inside draw modifiers, `WeftLayerNode.doFrame()`, `WeftFrameHub.doFrame()`, `WeftLayerScope` property setters, `WeftBlurCache.getOrNull()` (identity-guarded steady state), `WeftShaderDrawNode`, `WeftShaderEffectNode` (steady state), `WeftBitmapTexture`, `WeftClaimGate`, or `BaseWeftDrawNode.doFrame()`.
- Slot safety: every `claimNext()` is paired with `releaseSlot()` on detach, reader swap, or `enabled = false`; slot views are never retained across `releaseSlot`.
- KMP-readiness: `Modifier.weftCanvasScope` / `Modifier.weftPlayheadCanvas` public signatures carry zero `android.*` framework types (Compose `DrawScope`/`Modifier` + `WeftSlotReader`/`WeftPlayheadChannel` only).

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

## AGSL Shader Dual-Mode (`Modifier.weftShaderEffect` / `Modifier.weftShaderDraw`)
- **AOSP `RenderEffect.createRuntimeShaderEffect` snapshots uniforms immutably** (Workstream 2, spec §1 Catch #1): `WeftShaderEffectNode` is a `LayoutModifierNode` owning an explicit `GraphicsLayer` (`requireGraphicsContext().createGraphicsLayer()` + `placeable.placeWithLayer(0, 0, layer)`) and only rebuilds the wrapper when the `UniformDirtyTracker` reports a delta beyond epsilon (or a bound texture `frameStamp` advanced) — steady-state frames emit 0 `createRuntimeShaderEffect` calls and 0 `invalidateLayer()` calls. `WeftShaderDrawNode` is a `DrawModifierNode` holding one pre-allocated `Paint` and mutates its `RuntimeShader` in place (`invalidateDraw()` only on a newly claimed slot) — strictly 0 B/frame at 120 Hz.
- **Cursor-indexed `UniformDirtyTracker`** (`WeftUniformScopeImpl`): flat `FloatArray`/`IntArray`/`LongArray` caches compared by O(1) setter cursor with an epsilon threshold — no `HashMap<String, Float>`, no `vararg FloatArray` boxing, no Snapshot state reads/writes in `doFrame()`.
- **API isolation (zero ART `VerifyError` on API 26-32):** `WeftUniformScope`, `WeftShaderEffectNode`, and `WeftShaderDrawNode` never mention `android.graphics.RuntimeShader` / `RenderEffect` in any field or signature. Dispatch happens in `WeftShaderBackendFactory` behind the internal `WeftShaderBackend` interface (`@RequiresApi(33)` `Agsl33Backend`, `@RequiresApi(31)` `Blur31Backend` with its self-contained 0.5 px quantized blur cache, `NoOpCompatBackend` for API 26-30).
- **Ping-pong `WeftBitmapTexture`:** two pre-allocated `Bitmap` + `BitmapShader` pairs with `front = front xor 1` flipping eliminate UI-thread/RenderThread pixel races and stale `SkShader*` caching (identity `setLocalMatrix` refresh); `DATA_RAW` mode allocates LINEAR_SRGB bitmaps for `setInputBuffer` bindings that bypass sRGB gamma and premultiplication. `uploadIfNew(reader)` / epoch-deduplicated `uploadSlot(epoch, buf)` are 0 B/frame; `close()` releases the claimed slot.
- **`WeftClaimGate` (backdrop FBO pacer):** gates `GraphicsLayer.record { ... }` against upstream claim epochs, a minimum wall-time interval, a claim cadence divisor, and adaptive frame-budget backoff (3 hot frames step the divisor 2 → 4; 30 cool frames recover) — 0 B on the pacing path.

## Testing & Verification
- `WeftLayerNodeTest` / `WeftFrameHubTest` (plain JUnit, deterministic `FakeWeftSlotSource` + `FakeWeftFrameScheduler`) cover the falsifiable checks from the `Modifier.weftLayer` spec §10.1: invalidate-on-new-slot-only, slot release on detach / reader swap / disable, zero Choreographer work while idle, single-claim fan-out to 15 siblings, the exclusive-consumer guard, AutoPark park + producer wake, channel-closed teardown, and `WeftBlurCache` threshold null + bucket identity.
- `ComposeHeddleTest`, `WeftCanvasNodeTest` (node lifecycle), `WeftBitmapTextureTest` (Robolectric API 33/35: no-copy skip, ping-pong flip + slot release, epoch deduplication), `WeftShaderApiIsolationTest` (Robolectric `@Config(sdk = [26, 30, 31, 32, 33, 35])`: backend resolution with zero `VerifyError`), `UniformDirtyTrackerTest` (steady-state zero `RenderEffect` rebuilds), and `WeftClaimGateTest` (cadence + adaptive backoff) under `android/weft-compose/src/test/`.

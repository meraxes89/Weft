# S04 — Compose Heddle

## Purpose
Jetpack Compose draw-phase integration (`android/weft-compose/src/main/kotlin/dev/weft/compose/`) that claims the latest frame during `DrawScope` without triggering Compose recomposition, plus `android/sample-app/` as the standalone showcase.

## Sources
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftHeddle.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftModifiers.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftCanvasNode.kt`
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

## Boundary Rules
- `claim()` runs inside the draw phase / `Choreographer.FrameCallback` only (`weftDraw`, `weftDrawWords`, `weftCanvas`), never during composition or layout.
- `WeftCanvasNode` uses `DrawModifierNode` + `invalidateDraw()` (only when `claimNext()` returns a new slot `>= 0`) with zero Compose Snapshot state reads or writes, consuming pre-mapped `FloatBuffer` views from `WeftSlotReader` and recording `FreshnessRing` timestamps.
- No per-frame object allocations inside draw modifiers.

### AGSL Shader Dual-Mode (`Modifier.weftShaderEffect` / `Modifier.weftShaderDraw`)
- **AOSP `RenderEffect.createRuntimeShaderEffect` snapshots uniforms immutably** (Workstream 2, spec §1 Catch #1): `WeftShaderEffectNode` is a `LayoutModifierNode` owning an explicit `GraphicsLayer` (`requireGraphicsContext().createGraphicsLayer()` + `placeable.placeWithLayer(0, 0, layer)`) and only rebuilds the wrapper when the `UniformDirtyTracker` reports a delta beyond epsilon (or a bound texture `frameStamp` advanced) — steady-state frames emit 0 `createRuntimeShaderEffect` calls and 0 `invalidateLayer()` calls. `WeftShaderDrawNode` is a `DrawModifierNode` holding one pre-allocated `Paint` and mutates its `RuntimeShader` in place (`invalidateDraw()` only on a newly claimed slot) — strictly 0 B/frame at 120 Hz.
- **Cursor-indexed `UniformDirtyTracker`** (`WeftUniformScopeImpl`): flat `FloatArray`/`IntArray`/`LongArray` caches compared by O(1) setter cursor with an epsilon threshold — no `HashMap<String, Float>`, no `vararg FloatArray` boxing, no Snapshot state reads/writes in `doFrame()`.
- **API isolation (zero ART `VerifyError` on API 26-32):** `WeftUniformScope`, `WeftShaderEffectNode`, and `WeftShaderDrawNode` never mention `android.graphics.RuntimeShader` / `RenderEffect` in any field or signature. Dispatch happens in `WeftShaderBackendFactory` behind the internal `WeftShaderBackend` interface (`@RequiresApi(33)` `Agsl33Backend`, `@RequiresApi(31)` `Blur31Backend` with its self-contained 0.5 px quantized blur cache, `NoOpCompatBackend` for API 26-30).
- **Ping-pong `WeftBitmapTexture`:** two pre-allocated `Bitmap` + `BitmapShader` pairs with `front = front xor 1` flipping eliminate UI-thread/RenderThread pixel races and stale `SkShader*` caching (identity `setLocalMatrix` refresh); `DATA_RAW` mode allocates LINEAR_SRGB bitmaps for `setInputBuffer` bindings that bypass sRGB gamma and premultiplication. `uploadIfNew(reader)` / epoch-deduplicated `uploadSlot(epoch, buf)` are 0 B/frame; `close()` releases the claimed slot.
- **`WeftClaimGate` (backdrop FBO pacer):** gates `GraphicsLayer.record { ... }` against upstream claim epochs, a minimum wall-time interval, a claim cadence divisor, and adaptive frame-budget backoff (3 hot frames step the divisor 2 → 4; 30 cool frames recover) — 0 B on the pacing path.
- **Slot safety:** every `claimNext()` is paired with `releaseSlot()` on detach, reader swap, or `enabled = false`; slot views are never retained across `releaseSlot`.

## Verification
`ComposeHeddleTest`, `WeftCanvasNodeTest` (node lifecycle), `WeftBitmapTextureTest` (Robolectric API 33/35: no-copy skip, ping-pong flip + slot release, epoch deduplication), `WeftShaderApiIsolationTest` (Robolectric `@Config(sdk = [26, 30, 31, 32, 33, 35])`: backend resolution with zero `VerifyError`), `UniformDirtyTrackerTest` (steady-state zero `RenderEffect` rebuilds), and `WeftClaimGateTest` (cadence + adaptive backoff) under `android/weft-compose/src/test/`.

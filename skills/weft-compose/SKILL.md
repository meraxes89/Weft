---
name: weft-compose
description: >-
  Wire WeftSlotChannel, Modifier.weftLayer, rememberWeftFrameHub, WeftBlurCache,
  WeftIdlePolicy.AutoPark + WeftAtomicWakeChannel, and Modifier.weftCanvasScope
  with 0 B/frame allocations across Android and KMP Compose. Use when replacing
  animateFloatAsState, Modifier.graphicsLayer, Modifier.blur, Canvas loops, or
  deprecated Modifier.weftGraphicsLayer.
---

# Weft Compose: Channels, Layers, Hubs & 2D DrawScope

Load `weft` for Gradle setup and global invariants. Why Weft never uses `placeWithLayer { ... }` or `Modifier.graphicsLayer`: Compose's `LayoutModifierNode.invalidateLayer()` walks up the coordinator chain and never re-executes `updateLayerParameters()`, freezing animations at frame 0. `WeftLayerNode` owns an explicit `GraphicsLayer` and mutates `RenderNode` staging properties directly inside `doFrame()`.

## 1. Wire `WeftSlotChannel` (Single Producer -> Lock-Free Ring)

1. Hold one `WeftSlotChannel(slotBytes, maxReaders = 1..6)` in a controller/service (close on teardown), or scope it to UI with `rememberWeftSlotChannel(slotBytes, maxReaders)`.
2. For intermittent Kotlin producers using `AutoPark`, allocate one `WeftAtomicWakeChannel()` alongside the channel.
3. Publish frames with **0 B allocated**:
```kotlin
val slot = channel.acquireWriteSlot()
val floats = channel.floatView(slot)
floats.put(0, offsetX)
floats.put(1, scale)
channel.publishAndNext(prodTsNs = weftNanoTime(), payloadBytes = 16)
wakeChannel.wakeIfParked() // 1 relaxed atomic load fast path; <= 1 VSYNC resume if parked
```
4. Never retain `floats`/`ints`/`byteView` across `releaseSlot()` or `publishAndNext()`. Never call `.position()`/`.limit()`/`.slice()`.

## 2. Single-Node Transforms & LTPO Idle Gating (`Modifier.weftLayer`)

1. Remember and dispose one reader:
```kotlin
val reader = remember(channel) { channel.createReader() }
DisposableEffect(reader) { onDispose { (reader as? AutoCloseable)?.close() } }
```
2. Attach `Modifier.weftLayer` with `enabled` (gesture-bounded) or `AutoPark` (intermittent producer):
```kotlin
Box(
    modifier = Modifier.weftLayer(
        reader = reader,
        enabled = isDragging || isSettling, // 0 idle VSYNCs when false; RenderNode keeps last pose
        idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = wakeChannel),
    ) {
        translationX = floatAt(0)
        scaleX = floatAt(1)
        scaleY = floatAt(1)
        alpha = floatAt(2)
    }
)
```
3. Available unboxed `WeftLayerScope` members: `floatAt(i)`, `intAt(i)`, `frameTimeNanos`, `prodTimestampNs`, `ageNanos`, `ageSeconds`, `widthPx`, `heightPx`, `density`, and direct setters (`translationX/Y`, `scaleX/Y`, `alpha`, `rotationX/Y/Z`, `cameraDistance`, `transformOrigin`, `shadowElevation`, `ambientShadowColor`, `spotShadowColor`, `clip`, `shape`, `renderEffect`, `compositingStrategy`).

## 3. Fan Out to `LazyColumn` or N Siblings (`WeftFrameHub` + `WeftBlurCache`)

Never create one reader per list item or share one raw `WeftSlotReader` across two nodes (`acquireExclusiveConsumer()` fails fast). Always multiplex through **1** hub (intrusive doubly-linked list, immediate slot seeding on recycle = zero frame-0 flash):

```kotlin
val hub = rememberWeftFrameHub(
    reader = reader,
    idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = wakeChannel),
)
val blurCache = remember { WeftBlurCache(maxRadiusPx = 24f, stepPx = 0.5f, minVisibleRadiusPx = 0.5f) }

LazyColumn {
    itemsIndexed(items, key = { _, item -> item.id }) { index, _ ->
        Row(
            modifier = Modifier.weftLayer(hub) {
                val dist = kotlin.math.abs(index - floatAt(0))
                alpha = (1f - dist * 0.18f).coerceIn(0.28f, 1f)
                renderEffect = blurCache.getOrNull((dist * 2.2f).coerceAtMost(12f))
            }
        ) { /* row */ }
    }
}
```
- Call `blurCache.prewarm()` during screen init if you want 0 B even on the first transition blur frame.
- `WeftBlurCache.getOrNull()` returns `null` below `minVisibleRadiusPx` and below Android API 31, and returns identity-stable `BlurEffect` instances so `renderEffect =` skips redundant `RenderNode` JNI calls.

## 4. Custom Vector `DrawScope` at 120 Hz (`Modifier.weftCanvasScope`)

Use `Modifier.weftCanvasScope` (KMP) instead of `Modifier.weftCanvas` (Android-only):
```kotlin
val path = remember { Path() }
val stroke = remember { Stroke(width = with(density) { 2.dp.toPx() }) }

Spacer(
    modifier = Modifier.weftCanvasScope(
        reader = reader,
        idlePolicy = WeftIdlePolicy.Continuous, // or AutoPark(12, wakeChannel)
        drawContentAfter = false,
    ) { floats, ints, frameTimeNanos -> // unboxed WeftCanvasScopeDrawer SAM
        path.rewind()
        // Populate path from floats.get(i) / ints.get(i) and call drawPath(path, ...)
    }
)
```
- Always use `WeftIdlePolicy.Continuous` if an external native/C11 producer writes without a Kotlin `WeftWakeable`.

# Architecture Specification: `Modifier.weftLayer` (Choreographer-Driven `GraphicsLayer` / `RenderNode` Driver)

| Field | Value |
| :--- | :--- |
| **Status** | Proposed Architecture & Implementation Spec |
| **Target Modules** | `dev.weft:weft-compose`, `dev.weft:weft-core` (minor wake/guard hook) |
| **First Production Consumer** | Streamify (`MiniPlayerSwipe`, `LiquidGlassTabBar`, `AppleMusicLyricsLines`, 4 Main Players) |
| **Hardware Baseline** | Vivo V2336 (Snapdragon 4 Gen 2, Adreno 613, Android 16 / API 36, 120 Hz) |
| **Minimum Compose UI Target** | `androidx.compose.ui` $\ge 1.7.0$ (Explicit `GraphicsLayer` & `requireGraphicsContext()`) |
| **Primary Invariants** | $0$ recompositions, $0$ re-measures, $0$ re-layouts, $0\text{ B/frame}$ hot-path allocation, $0$ idle GPU/VSYNC waste |

---

## 1. Executive Verdict & Three Critical Architectural Catches

Before writing code, a first-principles audit of Compose UI internals (`NodeCoordinator.kt`), Kotlin JVM/ART bytecode, and Weft's 8-slot hazard-pin channel reveals **three hidden landmines** in a naive implementation of the brief. Every design decision in this specification resolves these directly:

1. **Catch #1 — The `placeWithLayer { ... }` + `invalidateLayer()` Silent No-Op Bug:**
   In Compose UI (`androidx.compose.ui.node.NodeCoordinator`), `placeable.placeWithLayer(0, 0) { ... }` (the lambda overload) attaches the `OwnedLayer` to the **child (`wrapped`)** `NodeCoordinator`, and executes the lambda inside `updateLayerParameters()` during placement/snapshot-read invalidation. Calling public `LayoutModifierNode.invalidateLayer()` invokes `requireCoordinator(Nodes.Layout).invalidateLayer()`, which walks **up** (`wrappedBy`) to invalidate display lists and **never re-executes `wrapped.updateLayerParameters()`**. Without a `SnapshotState` read (banned) or `invalidatePlacement()` (re-runs placement pass), a lambda-based `placeWithLayer` stays **frozen at frame 0**.
   - **Solution:** Use Compose 1.7+'s explicit **`GraphicsLayer`** via `requireGraphicsContext().createGraphicsLayer()` and `placeable.placeWithLayer(0, 0, layer = ownedLayer)`. Inside `doFrame()`, mutate `ownedLayer` properties directly (writing straight to Android's `RenderNode` staging properties) and call `invalidateLayer()` solely to schedule the HWUI RenderThread property sync. Result: **$0$ recompositions, $0$ measures, $0$ placement passes, $0$ `SnapshotState` reads.**

2. **Catch #2 — Kotlin `Function4<..., Long>` Autoboxing Violates $0\text{ B/frame}$:**
   A public API taking `block: GraphicsLayerScope.(FloatBuffer, IntBuffer, Long) -> Unit` compiles on JVM/ART to `Function4<GraphicsLayerScope, FloatBuffer, IntBuffer, Long, Unit>`. Because `FunctionN.invoke` erases all arguments to `Object`, passing `frameTimeNanos: Long` boxes a **24-byte `java.lang.Long` on every VSYNC** (nanosecond timestamps always exceed the JVM `LongCache` range $[-128, 127]$).
   - **Solution:** Pass a **single node-owned, mutable, reusable `WeftLayerScope`** (`block: WeftLayerScope.() -> Unit`, `Function1<WeftLayerScope, Unit>`). All timestamps (`frameTimeNanos`, `prodTimestampNs`, `ageNanos`) and dimensions (`widthPx`, `heightPx`, `density`) are exposed as unboxed primitive properties on `WeftLayerScope`. Result: **$0\text{ B/frame}$ allocated.**

3. **Catch #3 — Hazard-Pin Exhaustion & Multi-Sibling Tearing (`MiniPlayerSwipe` & `AppleMusicLyricsLines`):**
   Weft's C11 8-slot hazard-pin fanout supports at most $N_{\text{readers}} \le N_{\text{slots}} - 2 = 6$ independent `WeftSlotReader` pins. Sharing one raw `WeftSlotReader` across 3 `MiniPlayerSwipe` siblings causes premature `releaseSlot()` unpinning (torn reads), while allocating 15 separate readers for 15 visible `LazyColumn` lyric lines overflows the 6-reader hardware limit and spins 15 redundant `Choreographer` callbacks on the same UI thread.
   - **Solution:** Introduce **`WeftFrameHub`** — a UI-thread frame-coalesced multiplexer backed by **1 `WeftSlotReader`** and **1 `Choreographer.FrameCallback`**, fanning out a single ~30 ns `claimNext()` to an unlimited number of attached `WeftLayerNode`s via a zero-allocation intrusive linked list with guaranteed same-slot frame coherence.

---

## 2. Compose `Modifier.Node` & `GraphicsLayer` Architecture

### 2.1 Topology Comparison

| Driver Mechanism | Recomposition | `measure()` | `place()` Pass | `SnapshotState` | Re-runs Layer Properties? | UI Thread Cost / Node | Verdict |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| `Modifier.graphicsLayer { ... }` + `MutableState` | $0$ | $0$ | $0$ | Yes (observer lock) | Yes | ~35–60 $\mu\text{s}$ | **Reject** (Snapshot contention + GC pressure) |
| `placeWithLayer(0, 0) { ... }` + `invalidateLayer()` | $0$ | $0$ | $0$ | No | **NO (Broken)** | N/A | **Reject** (Silent freeze bug in `NodeCoordinator`) |
| `placeWithLayer(0, 0) { ... }` + `invalidatePlacement()` | $0$ | $0$ | **Every frame** | No | Yes | ~8–15 $\mu\text{s}$ | **Fallback only** (Unnecessary placement overhead) |
| **`requireGraphicsContext().createGraphicsLayer()` + `placeWithLayer(0, 0, layer)` + direct mutation + `invalidateLayer()`** | **$0$** | **$0$** | **$0$** | **No** | **Yes (Direct `RenderNode`)** | **~1–3 $\mu\text{s}$** | **Commit (Primary Architecture)** |

### 2.2 Frame Execution Pipeline (120 Hz / $8.33\text{ ms}$ Budget)

```text
Producer Thread (Audio / Gesture / Spring Solver)
  └─ C11 weft_fanout_publish_and_next() [~22–87 ns, STLR + Dekker fence]
        │
        ▼ (Lock-free 8-slot hazard-pin arena, pre-mapped DirectByteBuffers)
UI Thread — VSYNC (Choreographer.doFrame(frameTimeNanos))
  ├─ 1. slot = reader.claimNext(activeSlot)           [@CriticalNative, ~25–35 ns]
  ├─ 2. if (slot < 0) -> IDLE (0 work, return)        [0% GPU/RenderNode work]
  ├─ 3. Optional FreshnessRing.record(frameTime, prodTs, claimNs)
  ├─ 4. Update reusable WeftLayerScope fields         [0 B heap alloc, unboxed primitives]
  ├─ 5. Invoke block(scope) -> mutates GraphicsLayer  [Writes directly to RenderNode staging props]
  └─ 6. invalidateLayer()                             [Wakes HWUI RenderThread sync ONLY]
        │
        ▼
RenderThread (HWUI -> Skia -> Adreno 613)
  └─ Syncs staged RenderNode matrix/alpha/RenderEffect [Does NOT re-record child display list]
```

### 2.3 Exact `shouldAutoInvalidate` & Coordinator Invariants
* `WeftLayerNode.shouldAutoInvalidate` **MUST** be `false`.
* `measure(measurable, constraints)` runs **once** on mount (and only again if parent constraints or child intrinsic dimensions genuinely change). It places the child using `placeable.placeWithLayer(0, 0, layer = layer)`.
* Because `GraphicsLayerOwnerLayer` derives hit-testing transformation matrices directly from the explicit `GraphicsLayer`'s `translationX/Y`, `scaleX/Y`, `rotationZ`, and `pivotOffset`, Compose `pointerInput` hit-testing automatically stays aligned with animated child composables (`MiniPlayerSwipe` rows, `LiquidGlassTabBar` hit targets) without re-running layout.
* When `measure()` observes a size change (`newWidth != lastWidth || newHeight != lastHeight`), `WeftLayerNode` updates `scope.widthPx / heightPx` and—if `activeSlot >= 0`—re-applies `block` once so `TransformOrigin`, `Shape` outlines, and viewport-relative offsets immediately match the new bounds (e.g., on split-screen resize or rotation).

---

## 3. Choreographer, Idle Power (LTPO/120 Hz), and Slot Lifecycle

### 3.1 Resolving the Idle-Spinning Trade-Off (`enabled` & `WeftIdlePolicy`)

**Question:** Is `claimNext()` (~30 ns) fast enough to keep `Choreographer` spinning while `isAttached == true`, or should we gate/park it?

**Architectural Answer:** **CPU cost is irrelevant; VSYNC wakeup & LTPO refresh-rate pinning are the real costs.**
Keeping `Choreographer.postFrameCallback(this)` active while idle forces Android's `DisplayEventReceiver` to request 120 Hz VSYNC interrupts from `SurfaceFlinger` indefinitely:
* Prevents the Snapdragon 4 Gen 2 CPU cluster from entering deep C-states (120 main-thread wakeups/sec).
* On 120 Hz adaptive/LTPO panels (including OriginOS dynamic refresh rate scaling), continuous `Choreographer` callbacks **pin the display at 120 Hz** instead of stepping down to 60 Hz / 10 Hz / 1 Hz when the user is simply reading lyrics or viewing a stationary MiniPlayer—wasting 40–120 mW continuously.

Therefore, `Modifier.weftLayer` provides **two complementary, zero-allocation mechanisms**:

| Mechanism | Target Use Case | Idle VSYNCs / sec | Wake Latency | Hazard Pin While Idle |
| :--- | :--- | :---: | :---: | :--- |
| **`enabled: Boolean`** (explicit gate) | Gesture-bounded UIs (`MiniPlayerSwipe` drag/settle, `LiquidGlassTabBar` spring) | **$0$** | **$0$ frames** (synchronous claim on `false -> true`) | **Released** (`RenderNode` retains final visual state) |
| **`WeftIdlePolicy.Continuous`** | Continuous 60/120 Hz streams (`ProgressRail`, `WavySeekBar`, WeftBenchApp) | $120$ | $0$ frames | Held |
| **`WeftIdlePolicy.AutoPark(idleFrames = 12)`** | Bursty/event-driven UIs (`AppleMusicLyricsLines` 400 ms focus transitions) | **$0$ after 100 ms idle** | **$\le 1$ VSYNC** via lock-free producer wake hook | **Released on park** (`RenderNode` retains resting state) |

#### Zero-Alloc Producer Wake Protocol (for `AutoPark`)
Add a single 4-byte `AtomicInteger` (`wakeState`: `0 = ARMED`, `1 = PARKED`) and a lightweight `setUiWakeCallback(Runnable?)` on `WeftSlotChannel` (or JVM wrapper `WeftWakeHandle`):
1. When `WeftFrameHub` / `WeftLayerNode` observes `idleFrames` consecutive `claimNext() == -1`, it:
   - Unregisters `Choreographer` callback.
   - Releases `activeSlot` (the `RenderNode` keeps the last written properties with zero visual flash!).
   - Sets `wakeState = PARKED`, then performs **one final Dekker check** (`claimNext(-1)`) to close the lost-wakeup race window.
2. On the producer side, after C11 `publish()`, Kotlin checks `if (wakeState.get() == PARKED && wakeState.compareAndSet(PARKED, ARMED)) uiHandler.postAtFrontOfQueue(resumeRunnable)`.
   - Fast path while animating (`wakeState == ARMED`): **1 relaxed atomic load (~2 ns), $0\text{ B}$ allocated, zero JNI overhead.**
   - Wake path from idle: posts a single pre-allocated `Runnable` to the UI looper that synchronously claims the new slot, applies it, and re-arms `Choreographer`.

### 3.2 Complete State & Slot Lifecycle Table

| Lifecycle Event | `Choreographer` Action | `WeftSlotReader` Action | `GraphicsLayer` Action |
| :--- | :--- | :--- | :--- |
| **`onAttach()`** (`enabled = true`) | Register callback | Immediate `claimNext(-1)` to prevent frame-0 flash | `createGraphicsLayer()`; apply immediately if `slot >= 0` |
| **`onAttach()`** (`enabled = false`) | Do **not** register | Optional one-shot `claimNext(-1)` + immediate `releaseSlot()` to seed resting state | `createGraphicsLayer()`; seed resting state |
| **`doFrame(frameTimeNanos)`** (`slot >= 0`) | Re-register callback | `activeSlot = slot` (old slot auto-released by `claimNext`) | Mutate `ownedLayer` properties; call `invalidateLayer()` |
| **`doFrame(frameTimeNanos)`** (`slot == -1`) | Re-register (or park if `AutoPark` threshold hit) | No-op (or `releaseSlot` on park) | **No-op** (do NOT call `invalidateLayer()`) |
| **`doFrame(frameTimeNanos)`** (`slot == SLOT_CLOSED`) | **Remove callback** | Reset `activeSlot = -1` (never touch freed arena) | Preserve last `RenderNode` state |
| **`update()` — `reader` swapped** | Keep/update registration | `oldReader.releaseSlot(activeSlot)`; `activeSlot = -1`; immediate `newReader.claimNext(-1)` | Re-apply if new reader has data |
| **`update()` — `enabled` `true -> false`** | **Remove callback** | If `activeSlot >= 0`, `releaseSlot(activeSlot); activeSlot = -1` | **Preserve** last `RenderNode` state (no visual snap) |
| **`update()` — `enabled` `false -> true`** | Register callback | Immediate `claimNext(-1)` | Apply immediately if `slot >= 0`; `invalidateLayer()` |
| **`update()` — `block` changed** | Unchanged | Keep `activeSlot` | If `activeSlot >= 0`, re-invoke `block` once & `invalidateLayer()` |
| **`onDetach()`** | **Remove callback** | If `activeSlot >= 0`, `releaseSlot(activeSlot); activeSlot = -1` | `releaseGraphicsLayer(ownedLayer); ownedLayer = null` |

---

## 4. Zero-Allocation Hot Path & `WeftBlurCache` Design

### 4.1 Hard Zero-Allocation Rules Inside `doFrame()` & `WeftLayerScope`
1. **No `FunctionN` primitive boxing:** `block: WeftLayerScope.() -> Unit` takes a single reference receiver (`this`).
2. **No buffer wrapper creation:** `reader.floatView(slot)` and `reader.intView(slot)` return pre-mapped native-order views created once at channel allocation. Callers use absolute indexed reads (`floats.get(idx)` / `scope.floatAt(idx)`) so buffer `position`/`limit` are never mutated and shared readers in a `WeftFrameHub` never interfere with each other.
3. **No `Shape.createOutline()` per frame:** `WeftLayerScope` caches `lastShape`, `lastOutlineWidth`, and `lastOutlineHeight`. `shape.createOutline(...)` runs **only** when `shape !== lastShape || width != lastOutlineWidth || height != lastOutlineHeight`.
4. **No `TransformOrigin` / `Offset` churn:** `TransformOrigin` and `Offset` are Kotlin `@JvmInline value class` wrappers around packed `Long`s (unboxed in local expressions). Avoid storing them in nullable fields (`Offset?` boxes!). Store packed primitives (`pivotX: Float`, `pivotY: Float`) or use `TransformOrigin.Center` sentinel checks.
5. **No `SnapshotState` reads or writes** anywhere inside `doFrame()` or `applyLayer()`.

### 4.2 `WeftBlurCache` — Zero-Alloc Dynamic `RenderEffect` Pool (for `AppleMusicLyricsLines`)

Calling `BlurEffect(r, r, TileMode.Decal)` on every frame of a 400 ms lyric transition allocates both a Compose `BlurEffect` wrapper and a native `android.graphics.RenderEffect` / `SkImageFilter`, while thrashing Adreno 613 shader/filter state on sub-pixel sigma deltas.

**Quantized LUT Architecture:**
* Human perception cannot distinguish Gaussian blur sigma deltas $< 0.5\text{ px}$ during a 400 ms animation.
* For a lyric blur range $[0, 24\text{ px}]$ at `stepPx = 0.5f`, only **49 buckets** exist (`bucket 0 = null`, `buckets 1..48 = 0.5 px .. 24.0 px`).
* One screen-scoped `WeftBlurCache` is shared across **all** visible `LazyColumn` lyric rows.
* `WeftLayerScope` tracks `lastRenderEffect: RenderEffect?` by reference identity (`!==`) and skips `layer.renderEffect = next` whenever the quantized bucket did not change.

```kotlin
package dev.weft.compose

import android.os.Build
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import kotlin.math.roundToInt

/**
 * Fixed-bucket quantized [RenderEffect] cache for zero-allocation dynamic blur transitions.
 *
 * Designed to be shared across an entire screen or LazyColumn (e.g., AppleMusicLyricsLines).
 * - Radius below [minVisibleRadiusPx] returns `null`, bypassing the GPU blur pass completely.
 * - Steady-state frames: 0 B allocated, 0 RenderNode JNI calls (guarded by reference identity).
 * - Transition frames after initial bucket warmup: 0 B allocated across all sibling items.
 * - Safe no-op (`null`) on Android API < 31 where hardware RenderEffect is unavailable.
 */
@Stable
public class WeftBlurCache(
    public val maxRadiusPx: Float = 24f,
    public val stepPx: Float = 0.5f,
    public val minVisibleRadiusPx: Float = 0.5f,
    public val edgeTreatment: TileMode = TileMode.Decal,
) {
    init {
        require(maxRadiusPx > 0f) { "maxRadiusPx must be > 0" }
        require(stepPx > 0f) { "stepPx must be > 0" }
    }

    private val invStep: Float = 1f / stepPx
    private val bucketCount: Int = (maxRadiusPx * invStep).roundToInt().coerceAtLeast(1)
    private val cache: Array<RenderEffect?> = arrayOfNulls(bucketCount + 1)

    /**
     * Returns a cached [RenderEffect] for [radiusPx], or `null` if unblurred or API < 31.
     * Must be called on the UI thread (same thread as [WeftLayerNode.doFrame]).
     */
    public fun getOrNull(radiusPx: Float): RenderEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (radiusPx < minVisibleRadiusPx) return null

        val idx = (radiusPx * invStep).roundToInt().coerceIn(1, bucketCount)
        var effect = cache[idx]
        if (effect == null) {
            val quantized = idx * stepPx
            effect = BlurEffect(
                radiusX = quantized,
                radiusY = quantized,
                edgeTreatment = edgeTreatment,
            )
            cache[idx] = effect
        }
        return effect
    }

    /** Optional pre-warm during screen idle/init to guarantee 0 B even on the very first transition. */
    public fun prewarm() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        for (i in 1..bucketCount) {
            if (cache[i] == null) {
                val r = i * stepPx
                cache[i] = BlurEffect(r, r, edgeTreatment)
            }
        }
    }

    public fun clear() {
        cache.fill(null)
    }
}
```

---

## 5. Public API Surface & Legacy `weftGraphicsLayer` Plan

### 5.1 Unified Public API (`dev.weft.compose`)

```kotlin
// 1. Primary single-reader Modifier (LiquidGlassTabBar, ProgressRail, WavySeekBar)
public fun Modifier.weftLayer(
    reader: WeftSlotReader,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    block: WeftLayerScope.() -> Unit,
): Modifier

// 2. Multi-node fanout Modifier backed by 1 WeftSlotReader + 1 Choreographer (MiniPlayerSwipe, AppleMusicLyricsLines)
@Composable
public fun rememberWeftFrameHub(
    reader: WeftSlotReader,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
): WeftFrameHub

public fun Modifier.weftLayer(
    hub: WeftFrameHub,
    enabled: Boolean = true,
    block: WeftLayerScope.() -> Unit,
): Modifier

// 3. Single-reader WeftHeddle convenience overload (replaces broken static weftGraphicsLayer)
public fun Modifier.weftLayer(
    heddle: WeftHeddle,
    enabled: Boolean = true,
    freshnessRing: FreshnessRing? = null,
    block: WeftLayerScope.() -> Unit,
): Modifier

// 4. Idle behavior policy
public sealed interface WeftIdlePolicy {
    public data object Continuous : WeftIdlePolicy
    public data class AutoPark(
        public val idleFrames: Int = 12,
        public val wakeChannel: WeftWakeable? = null,
    ) : WeftIdlePolicy
}
```

### 5.2 `WeftLayerScope` Contract (Zero-Boxed Receiver)

```kotlin
public interface WeftLayerScope {
    // --- Slot Data Views (pre-mapped DirectByteBuffers; use indexed .get(i) only) ---
    public val floats: FloatBuffer
    public val ints: IntBuffer
    public val slotIndex: Int

    // Convenience indexed accessors (zero position mutation, zero alloc)
    public fun floatAt(index: Int): Float = floats.get(index)
    public fun intAt(index: Int): Int = ints.get(index)

    // --- Unboxed Timing & Extrapolation Primitives ---
    public val frameTimeNanos: Long
    public val prodTimestampNs: Long
    /** Clamped non-negative age in nanoseconds: max(0L, frameTimeNanos - prodTimestampNs). */
    public val ageNanos: Long
    /** Convenience age in seconds for dead-reckoning / velocity extrapolation. */
    public val ageSeconds: Float

    // --- Unboxed Layout Geometry ---
    public val widthPx: Float
    public val heightPx: Float
    public val density: Float

    // --- Direct RenderNode / GraphicsLayer Property Setters ---
    public var translationX: Float
    public var translationY: Float
    public var scaleX: Float
    public var scaleY: Float
    public var alpha: Float
    public var rotationX: Float
    public var rotationY: Float
    public var rotationZ: Float
    public var cameraDistance: Float
    public var transformOrigin: TransformOrigin
    public var shadowElevation: Float
    public var ambientShadowColor: Color
    public var spotShadowColor: Color
    public var clip: Boolean
    public var shape: Shape
    public var renderEffect: RenderEffect?
    public var compositingStrategy: CompositingStrategy
}
```

### 5.3 Decision on Existing `Modifier.weftGraphicsLayer(heddle: WeftHeddle, ...)`
* **Action:** **Deprecate (`DeprecationLevel.WARNING`) and upgrade underneath**, scheduled for removal in `2.0.0`.
* **Rationale:**
  1. The existing signature `block: GraphicsLayerScope.(Weft) -> Unit` cannot safely participate in the zero-snapshot explicit `GraphicsLayer` pipeline without either allocating a `GraphicsLayerScope` adapter or reverting to Compose's snapshot-bound `Modifier.graphicsLayer`.
  2. Upgrading `weftGraphicsLayer` internally to use an internal `WeftSlotSource` adapter over `WeftHeddle` + `Choreographer` fixes its current freeze bug for existing callers while nudging all new code toward `Modifier.weftLayer(reader)` / `Modifier.weftLayer(hub)` via `@Deprecated(..., replaceWith = ReplaceWith("weftLayer(heddle) { ... }"))`.
  3. Keeping a thin internal `WeftSlotSource` interface implemented by both `WeftSlotReader` and `WeftHeddle` ensures **one single `WeftLayerNode` engine** with zero duplicated Choreographer code.

---

## 6. Reference Implementation (`android/weft-compose/`)

### 6.1 Internal `WeftSlotSource` & `WeftLayerScopeImpl`

```kotlin
package dev.weft.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.setOutline
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.weft.WeftSlotReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

internal const val SLOT_NONE: Int = -1
internal const val SLOT_CLOSED: Int = -2

/**
 * Unified zero-alloc slot abstraction allowing [WeftLayerNode] and [WeftFrameHub]
 * to drive both [WeftSlotReader] and unit-test fakes without JNI overhead.
 */
internal interface WeftSlotSource {
    fun claimNext(prevSlot: Int): Int
    fun releaseSlot(slot: Int)
    fun slotProdTimestampNs(slot: Int): Long
    fun floatView(slot: Int): FloatBuffer
    fun intView(slot: Int): IntBuffer

    /** Debug-only single-consumer exclusivity guard (no-op in release or hub). */
    fun acquireExclusiveConsumer(): Boolean = true
    fun releaseExclusiveConsumer() {}
}

internal class WeftSlotReaderSource(
    val reader: WeftSlotReader,
) : WeftSlotSource {
    override fun claimNext(prevSlot: Int): Int = reader.claimNext(prevSlot)
    override fun releaseSlot(slot: Int) = reader.releaseSlot(slot)
    override fun slotProdTimestampNs(slot: Int): Long = reader.slotProdTimestampNs(slot)
    override fun floatView(slot: Int): FloatBuffer = reader.floatView(slot)
    override fun intView(slot: Int): IntBuffer = reader.intView(slot)
}

/**
 * Node-owned, mutable, zero-allocation [WeftLayerScope] that forwards property mutations
 * directly into an explicit [GraphicsLayer] (`RenderNode`), skipping redundant JNI calls
 * and caching `Shape -> Outline` conversions across frames.
 */
internal class WeftLayerScopeImpl : WeftLayerScope {
    private var layer: GraphicsLayer? = null
    private var densityObj: Density = Density(1f)
    private var layoutDirection: LayoutDirection = LayoutDirection.Ltr

    override var floats: FloatBuffer = EMPTY_FLOAT_BUF
        private set
    override var ints: IntBuffer = EMPTY_INT_BUF
        private set
    override var slotIndex: Int = SLOT_NONE
        private set

    override var frameTimeNanos: Long = 0L
        private set
    override var prodTimestampNs: Long = 0L
        private set
    override var ageNanos: Long = 0L
        private set
    override var ageSeconds: Float = 0f
        private set

    override var widthPx: Float = 0f
        private set
    override var heightPx: Float = 0f
        private set
    override val density: Float
        get() = densityObj.density

    // Cached state to avoid redundant Outline allocations & RenderEffect JNI transitions
    private var currentShape: Shape = RectangleShape
    private var lastOutlineShape: Shape? = null
    private var lastOutlineW: Float = -1f
    private var lastOutlineH: Float = -1f
    private var lastOutlineDir: LayoutDirection? = null
    private var currentOrigin: TransformOrigin = TransformOrigin.Center
    private var lastRenderEffect: RenderEffect? = null

    fun bindLayer(graphicsLayer: GraphicsLayer?) {
        layer = graphicsLayer
        lastOutlineShape = null
        lastRenderEffect = null
    }

    fun updateLayoutGeometry(width: Int, height: Int, density: Density, dir: LayoutDirection) {
        val w = width.toFloat()
        val h = height.toFloat()
        val sizeChanged = (w != widthPx || h != heightPx || dir != layoutDirection)
        widthPx = w
        heightPx = h
        densityObj = density
        layoutDirection = dir
        if (sizeChanged && layer != null) {
            syncTransformOrigin()
            syncShapeOutlineIfNeeded()
        }
    }

    fun prepareFrame(
        slot: Int,
        floatBuf: FloatBuffer,
        intBuf: IntBuffer,
        frameNanos: Long,
        prodTsNs: Long,
    ) {
        slotIndex = slot
        floats = floatBuf
        ints = intBuf
        frameTimeNanos = frameNanos
        prodTimestampNs = prodTsNs
        val delta = if (prodTsNs > 0L && frameNanos > prodTsNs) frameNanos - prodTsNs else 0L
        ageNanos = delta
        ageSeconds = delta * 1e-9f
    }

    override var translationX: Float
        get() = layer?.translationX ?: 0f
        set(value) { layer?.translationX = value }

    override var translationY: Float
        get() = layer?.translationY ?: 0f
        set(value) { layer?.translationY = value }

    override var scaleX: Float
        get() = layer?.scaleX ?: 1f
        set(value) { layer?.scaleX = value }

    override var scaleY: Float
        get() = layer?.scaleY ?: 1f
        set(value) { layer?.scaleY = value }

    override var alpha: Float
        get() = layer?.alpha ?: 1f
        set(value) { layer?.alpha = value }

    override var rotationX: Float
        get() = layer?.rotationX ?: 0f
        set(value) { layer?.rotationX = value }

    override var rotationY: Float
        get() = layer?.rotationY ?: 0f
        set(value) { layer?.rotationY = value }

    override var rotationZ: Float
        get() = layer?.rotationZ ?: 0f
        set(value) { layer?.rotationZ = value }

    override var cameraDistance: Float
        get() = layer?.cameraDistance ?: 8f
        set(value) { layer?.cameraDistance = value }

    override var transformOrigin: TransformOrigin
        get() = currentOrigin
        set(value) {
            if (value != currentOrigin) {
                currentOrigin = value
                syncTransformOrigin()
            }
        }

    override var shadowElevation: Float
        get() = layer?.shadowElevation ?: 0f
        set(value) { layer?.shadowElevation = value }

    override var ambientShadowColor: Color
        get() = layer?.ambientShadowColor ?: Color.Black
        set(value) { layer?.ambientShadowColor = value }

    override var spotShadowColor: Color
        get() = layer?.spotShadowColor ?: Color.Black
        set(value) { layer?.spotShadowColor = value }

    override var clip: Boolean
        get() = layer?.clip ?: false
        set(value) { layer?.clip = value }

    override var shape: Shape
        get() = currentShape
        set(value) {
            if (value !== currentShape) {
                currentShape = value
                syncShapeOutlineIfNeeded()
            }
        }

    override var renderEffect: RenderEffect?
        get() = lastRenderEffect
        set(value) {
            // Pointer-identity guard avoids redundant RenderNode.setRenderEffect JNI calls
            if (value !== lastRenderEffect) {
                lastRenderEffect = value
                layer?.renderEffect = value
            }
        }

    override var compositingStrategy: CompositingStrategy
        get() = layer?.compositingStrategy ?: CompositingStrategy.Auto
        set(value) { layer?.compositingStrategy = value }

    private fun syncTransformOrigin() {
        val target = layer ?: return
        if (currentOrigin == TransformOrigin.Center) {
            target.pivotOffset = Offset.Unspecified
        } else {
            target.pivotOffset = Offset(
                x = currentOrigin.pivotFractionX * widthPx,
                y = currentOrigin.pivotFractionY * heightPx,
            )
        }
    }

    private fun syncShapeOutlineIfNeeded() {
        val target = layer ?: return
        if (widthPx <= 0f || heightPx <= 0f) return
        if (currentShape === lastOutlineShape &&
            widthPx == lastOutlineW &&
            heightPx == lastOutlineH &&
            layoutDirection == lastOutlineDir
        ) {
            return
        }
        lastOutlineShape = currentShape
        lastOutlineW = widthPx
        lastOutlineH = heightPx
        lastOutlineDir = layoutDirection

        if (currentShape === RectangleShape) {
            target.setRectOutline()
        } else {
            val outline: Outline = currentShape.createOutline(
                size = Size(widthPx, heightPx),
                layoutDirection = layoutDirection,
                density = densityObj,
            )
            target.setOutline(outline)
        }
    }

    private companion object {
        val EMPTY_BYTE_BUF: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        val EMPTY_FLOAT_BUF: FloatBuffer = EMPTY_BYTE_BUF.asFloatBuffer()
        val EMPTY_INT_BUF: IntBuffer = EMPTY_BYTE_BUF.asIntBuffer()
    }
}
```

### 6.2 `WeftLayerNode` & `WeftLayerElement` (Standalone Mode)

```kotlin
package dev.weft.compose

import android.view.Choreographer
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateLayer
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.node.requireLayoutDirection
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader

/**
 * Abstraction for unit-testing Choreographer registration without Robolectric.
 */
internal interface WeftFrameScheduler {
    fun postFrameCallback(callback: Choreographer.FrameCallback)
    fun removeFrameCallback(callback: Choreographer.FrameCallback)

    companion object {
        val AndroidChoreographer: WeftFrameScheduler = object : WeftFrameScheduler {
            override fun postFrameCallback(callback: Choreographer.FrameCallback) {
                Choreographer.getInstance().postFrameCallback(callback)
            }
            override fun removeFrameCallback(callback: Choreographer.FrameCallback) {
                Choreographer.getInstance().removeFrameCallback(callback)
            }
        }
    }
}

public fun Modifier.weftLayer(
    reader: WeftSlotReader,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    block: WeftLayerScope.() -> Unit,
): Modifier = this then WeftLayerElement(
    sourceKey = reader,
    sourceFactory = { WeftSlotReaderSource(reader) },
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    block = block,
)

private data class WeftLayerElement(
    private val sourceKey: Any,
    private val sourceFactory: () -> WeftSlotSource,
    private val enabled: Boolean,
    private val idlePolicy: WeftIdlePolicy,
    private val freshnessRing: FreshnessRing?,
    private val block: WeftLayerScope.() -> Unit,
) : ModifierNodeElement<WeftLayerNode>() {

    override fun create(): WeftLayerNode = WeftLayerNode(
        source = sourceFactory(),
        sourceKey = sourceKey,
        enabled = enabled,
        idlePolicy = idlePolicy,
        freshnessRing = freshnessRing,
        block = block,
    )

    override fun update(node: WeftLayerNode) {
        node.updateConfig(
            newSourceKey = sourceKey,
            newSourceFactory = sourceFactory,
            newEnabled = enabled,
            newIdlePolicy = idlePolicy,
            newFreshnessRing = freshnessRing,
            newBlock = block,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftLayer"
        properties["enabled"] = enabled
        properties["idlePolicy"] = idlePolicy
    }
}

internal class WeftLayerNode(
    private var source: WeftSlotSource,
    private var sourceKey: Any,
    private var enabled: Boolean,
    private var idlePolicy: WeftIdlePolicy,
    private var freshnessRing: FreshnessRing?,
    private var block: WeftLayerScope.() -> Unit,
    private val scheduler: WeftFrameScheduler = WeftFrameScheduler.AndroidChoreographer,
) : Modifier.Node(), LayoutModifierNode, Choreographer.FrameCallback {

    // CRITICAL: Prevent Compose from auto-invalidating measure/layout on Element.update().
    override val shouldAutoInvalidate: Boolean = false

    private val scope = WeftLayerScopeImpl()
    private var ownedLayer: GraphicsLayer? = null

    internal var activeSlot: Int = SLOT_NONE
        private set
    private var activeFrameNanos: Long = 0L
    private var activeProdTsNs: Long = 0L
    private var callbackScheduled: Boolean = false
    private var consecutiveIdleFrames: Int = 0

    // Pre-allocated zero-alloc wake runnable for AutoPark mode
    private val wakeRunnable = Runnable {
        if (isAttached && enabled && !callbackScheduled) {
            consecutiveIdleFrames = 0
            tryImmediateClaimAndApply(System.nanoTime())
            scheduleFrame()
        }
    }

    override fun onAttach() {
        check(source.acquireExclusiveConsumer()) {
            "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
        }
        ownedLayer = requireGraphicsContext().createGraphicsLayer().also {
            scope.bindLayer(it)
        }
        consecutiveIdleFrames = 0
        if (enabled) {
            // Synchronous initial claim prevents 1-frame flash on LazyColumn item mount
            tryImmediateClaimAndApply(System.nanoTime())
            scheduleFrame()
        }
    }

    override fun onDetach() {
        unscheduleFrame()
        unregisterWakeHook()
        releaseActiveSlot()
        source.releaseExclusiveConsumer()
        ownedLayer?.let {
            scope.bindLayer(null)
            requireGraphicsContext().releaseGraphicsLayer(it)
        }
        ownedLayer = null
    }

    fun updateConfig(
        newSourceKey: Any,
        newSourceFactory: () -> WeftSlotSource,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        newBlock: WeftLayerScope.() -> Unit,
    ) {
        val sourceChanged = newSourceKey !== sourceKey
        val enabledChanged = newEnabled != enabled
        val blockChanged = newBlock !== block

        freshnessRing = newFreshnessRing
        idlePolicy = newIdlePolicy
        block = newBlock

        if (sourceChanged) {
            unscheduleFrame()
            unregisterWakeHook()
            releaseActiveSlot()
            source.releaseExclusiveConsumer()

            sourceKey = newSourceKey
            source = newSourceFactory()
            if (isAttached) {
                check(source.acquireExclusiveConsumer()) {
                    "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
                }
            }
        }

        enabled = newEnabled

        if (!isAttached) return

        if (!enabled) {
            unscheduleFrame()
            unregisterWakeHook()
            // Release hazard pin while RenderNode retains last applied visual transform!
            releaseActiveSlot()
            return
        }

        if (sourceChanged || enabledChanged) {
            consecutiveIdleFrames = 0
            tryImmediateClaimAndApply(System.nanoTime())
            scheduleFrame()
        } else if (blockChanged && activeSlot >= 0) {
            // Re-apply once if captured layout constants in caller lambda changed while idle
            applyActiveSlot()
            invalidateLayer()
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        scope.updateLayoutGeometry(
            width = placeable.width,
            height = placeable.height,
            density = requireDensity(),
            dir = requireLayoutDirection(),
        )
        // Re-apply if geometry changed while holding a valid slot
        if (activeSlot >= 0) {
            applyActiveSlot()
        }
        val layer = ownedLayer
        return layout(placeable.width, placeable.height) {
            if (layer != null) {
                // Explicit GraphicsLayer placement: 0 Snapshot reads, 0 placement re-runs on VSYNC
                placeable.placeWithLayer(0, 0, layer = layer)
            } else {
                placeable.place(0, 0)
            }
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackScheduled = false
        if (!isAttached || !enabled) return

        val claimStartNs = if (freshnessRing != null) System.nanoTime() else 0L
        val nextSlot = source.claimNext(activeSlot)

        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            return // Channel closed — stop VSYNC polling cleanly
        }

        if (nextSlot >= 0) {
            consecutiveIdleFrames = 0
            activeSlot = nextSlot
            activeFrameNanos = frameTimeNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            freshnessRing?.record(frameTimeNanos, prodTs, claimStartNs)

            applyActiveSlot()
            invalidateLayer() // Schedules RenderThread sync ONLY; 0 measure, 0 layout, 0 recomposition
            scheduleFrame()
            return
        }

        // nextSlot == SLOT_NONE (-1): No new publish on this VSYNC -> 0 GPU/RenderNode work
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark && policy.wakeChannel != null) {
            if (++consecutiveIdleFrames >= policy.idleFrames) {
                parkUntilProducerWakes(policy.wakeChannel)
                return
            }
        }
        scheduleFrame()
    }

    private fun tryImmediateClaimAndApply(nowNanos: Long) {
        val nextSlot = source.claimNext(activeSlot)
        if (nextSlot >= 0) {
            activeSlot = nextSlot
            activeFrameNanos = nowNanos
            activeProdTsNs = source.slotProdTimestampNs(nextSlot)
            applyActiveSlot()
            invalidateLayer()
        }
    }

    private fun applyActiveSlot() {
        val slot = activeSlot
        if (slot < 0 || ownedLayer == null) return
        scope.prepareFrame(
            slot = slot,
            floatBuf = source.floatView(slot),
            intBuf = source.intView(slot),
            frameNanos = activeFrameNanos,
            prodTsNs = activeProdTsNs,
        )
        scope.block()
    }

    private fun parkUntilProducerWakes(wakeChannel: WeftWakeable) {
        releaseActiveSlot()
        wakeChannel.armWakeCallback(wakeRunnable)
        // Dekker re-check closes the publish-vs-park race window
        val lateSlot = source.claimNext(SLOT_NONE)
        if (lateSlot >= 0) {
            wakeChannel.disarmWakeCallback(wakeRunnable)
            activeSlot = lateSlot
            activeFrameNanos = System.nanoTime()
            activeProdTsNs = source.slotProdTimestampNs(lateSlot)
            applyActiveSlot()
            invalidateLayer()
            scheduleFrame()
        }
    }

    private fun scheduleFrame() {
        if (!callbackScheduled && isAttached && enabled) {
            callbackScheduled = true
            scheduler.postFrameCallback(this)
        }
    }

    private fun unscheduleFrame() {
        if (callbackScheduled) {
            callbackScheduled = false
            scheduler.removeFrameCallback(this)
        }
    }

    private fun unregisterWakeHook() {
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark) {
            policy.wakeChannel?.disarmWakeCallback(wakeRunnable)
        }
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = SLOT_NONE
            source.releaseSlot(slot)
        }
    }
}
```

### 6.3 `WeftFrameHub` (Multi-Node UI Multiplexer — 1 Hazard Pin, $N$ Siblings)

```kotlin
package dev.weft.compose

import android.view.Choreographer
import androidx.compose.runtime.Stable
import dev.weft.FreshnessRing
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * UI-thread frame multiplexer that shares ONE [WeftSlotReader] hazard pin and ONE
 * [Choreographer.FrameCallback] across an arbitrary number of [WeftHubLayerNode]s.
 *
 * Uses an intrusive doubly-linked list over attached nodes -> 0 allocations on
 * LazyColumn item mount/recycle and 0 iterator allocations inside doFrame().
 */
@Stable
public class WeftFrameHub internal constructor(
    private val source: WeftSlotSource,
    private var enabled: Boolean = true,
    private var idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    private var freshnessRing: FreshnessRing? = null,
    private val scheduler: WeftFrameScheduler = WeftFrameScheduler.AndroidChoreographer,
) : Choreographer.FrameCallback {

    private var head: WeftHubSubscriber? = null
    private var subscriberCount: Int = 0
    internal var activeSlot: Int = SLOT_NONE
        private set
    private var activeFrameNanos: Long = 0L
    private var activeProdTsNs: Long = 0L
    private var callbackScheduled: Boolean = false
    private var consecutiveIdleFrames: Int = 0

    internal interface WeftHubSubscriber {
        var prevSub: WeftHubSubscriber?
        var nextSub: WeftHubSubscriber?
        val isSubscriberEnabled: Boolean
        fun onHubSlot(
            slot: Int,
            floats: FloatBuffer,
            ints: IntBuffer,
            frameTimeNanos: Long,
            prodTsNs: Long,
        )
    }

    public fun setEnabled(active: Boolean) {
        if (enabled == active) return
        enabled = active
        if (!active) {
            unscheduleFrame()
            releaseActiveSlot()
        } else if (subscriberCount > 0) {
            claimAndDispatchImmediate(System.nanoTime())
            scheduleFrame()
        }
    }

    internal fun attach(sub: WeftHubSubscriber) {
        // O(1) zero-alloc intrusive head insert
        sub.prevSub = null
        sub.nextSub = head
        head?.prevSub = sub
        head = sub
        subscriberCount++

        if (subscriberCount == 1) {
            check(source.acquireExclusiveConsumer()) {
                "Underlying WeftSlotReader already attached to another consumer."
            }
            if (enabled) {
                claimAndDispatchImmediate(System.nanoTime())
                scheduleFrame()
            }
        } else if (activeSlot >= 0 && sub.isSubscriberEnabled) {
            // Immediately seed newly mounted LazyColumn item with current slot (no frame-0 flash)
            sub.onHubSlot(
                slot = activeSlot,
                floats = source.floatView(activeSlot),
                ints = source.intView(activeSlot),
                frameTimeNanos = activeFrameNanos,
                prodTsNs = activeProdTsNs,
            )
        }
    }

    internal fun detach(sub: WeftHubSubscriber) {
        val prev = sub.prevSub
        val next = sub.nextSub
        if (prev != null) prev.nextSub = next else head = next
        if (next != null) next.prevSub = prev
        sub.prevSub = null
        sub.nextSub = null
        subscriberCount--

        if (subscriberCount == 0) {
            unscheduleFrame()
            releaseActiveSlot()
            source.releaseExclusiveConsumer()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackScheduled = false
        if (subscriberCount == 0 || !enabled) return

        val claimStartNs = if (freshnessRing != null) System.nanoTime() else 0L
        val nextSlot = source.claimNext(activeSlot)
        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            return
        }

        if (nextSlot >= 0) {
            consecutiveIdleFrames = 0
            activeSlot = nextSlot
            activeFrameNanos = frameTimeNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            freshnessRing?.record(frameTimeNanos, prodTs, claimStartNs)
            dispatchAll(nextSlot, frameTimeNanos, prodTs)
            scheduleFrame()
            return
        }

        // No new slot -> 0 GPU/RenderNode invalidations across all N children
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark && policy.wakeChannel != null) {
            if (++consecutiveIdleFrames >= policy.idleFrames) {
                releaseActiveSlot()
                policy.wakeChannel.armWakeCallback(wakeRunnable)
                return
            }
        }
        scheduleFrame()
    }

    private val wakeRunnable = Runnable {
        if (subscriberCount > 0 && enabled && !callbackScheduled) {
            consecutiveIdleFrames = 0
            claimAndDispatchImmediate(System.nanoTime())
            scheduleFrame()
        }
    }

    private fun claimAndDispatchImmediate(nowNanos: Long) {
        val nextSlot = source.claimNext(activeSlot)
        if (nextSlot >= 0) {
            activeSlot = nextSlot
            activeFrameNanos = nowNanos
            activeProdTsNs = source.slotProdTimestampNs(nextSlot)
            dispatchAll(nextSlot, activeFrameNanos, activeProdTsNs)
        }
    }

    private fun dispatchAll(slot: Int, frameNanos: Long, prodTsNs: Long) {
        val floats = source.floatView(slot)
        val ints = source.intView(slot)
        var cur = head
        while (cur != null) {
            val next = cur.nextSub // Cache next before callback
            if (cur.isSubscriberEnabled) {
                cur.onHubSlot(slot, floats, ints, frameNanos, prodTsNs)
            }
            cur = next
        }
    }

    private fun scheduleFrame() {
        if (!callbackScheduled && subscriberCount > 0 && enabled) {
            callbackScheduled = true
            scheduler.postFrameCallback(this)
        }
    }

    private fun unscheduleFrame() {
        if (callbackScheduled) {
            callbackScheduled = false
            scheduler.removeFrameCallback(this)
        }
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = SLOT_NONE
            source.releaseSlot(slot)
        }
    }
}
```

---

## 7. Streamify Production Integration Blueprints

### 7.1 `MiniPlayerSwipe.kt` (3 Sibling Rows, 1 Hub, $0$ Idle VSYNCs)
* **Channel Schema (32 B / 8 floats):**
  `[0] = offsetX`, `[1] = velocityX`, `[2] = viewportWidthPx`, `[3] = fadeThrowAlpha`, `[4] = prevAlpha`, `[5] = currAlpha`, `[6] = nextAlpha`.
* **Idle Discipline:** `hub.setEnabled(isDragging || isSettling)` — $0$ VSYNC wakeups while music plays untouched.
* **Call Site:**
  ```kotlin
  val swipeHub = rememberWeftFrameHub(swipeReader, enabled = isGestureActive)

  // Prev / Current / Next sibling rows read the EXACT same claimed slot in one VSYNC pass:
  MiniTrackRow(
      track = prevTrack,
      modifier = Modifier.weftLayer(swipeHub) {
          translationX = floatAt(0) - floatAt(2)
          alpha = floatAt(4)
      }
  )
  MiniTrackRow(
      track = currentTrack,
      modifier = Modifier.weftLayer(swipeHub) {
          translationX = floatAt(0)
          alpha = floatAt(5)
      }
  )
  MiniTrackRow(
      track = nextTrack,
      modifier = Modifier.weftLayer(swipeHub) {
          translationX = floatAt(0) + floatAt(2)
          alpha = floatAt(6)
      }
  )
  ```

### 7.2 `LiquidGlassTabBar.android.kt` (`sovereignBlobModifier`)
* **Channel Schema (32 B / 8 floats):**
  `[0] = blobX`, `[1] = scaleX`, `[2] = scaleY`, `[3] = alpha`.
* **Call Site:**
  ```kotlin
  Box(
      modifier = sovereignBlobBase
          .weftLayer(
              reader = blobReader,
              enabled = isBlobAnimating,
              idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 10, wakeChannel = blobChannel),
          ) {
              translationX = floatAt(0)
              scaleX = floatAt(1)
              scaleY = floatAt(2)
              transformOrigin = TransformOrigin.Center
              clip = true
              shape = blobPillShape // Cached by reference identity — 0 outline allocs/frame
          }
  )
  ```

### 7.3 `AppleMusicLyricsLines.kt` (`Modifier.appleMusicLyricFocus`)
* **Problem Eliminated:** Removes $2 \times 15 = 30$ concurrent `animate*AsState(tween(400))` Compose coroutines and per-frame `BlurEffect` allocations inside `LazyColumn`.
* **Channel Schema (4 KB = 1,024 floats $\rightarrow$ up to 512 lyric lines):**
  Line `idx` occupies `floats[idx * 2] = alpha` and `floats[idx * 2 + 1] = blurRadiusPx`. A single lightweight damped-exponential solver advances only active/visible line indices `[firstVisible..lastVisible]` in $< 5\ \mu\text{s}$ and publishes **1 slot** per VSYNC while any line is mid-transition, then stops publishing (triggering `AutoPark` after 12 idle frames).
* **Call Site:**
  ```kotlin
  val blurCache = remember { WeftBlurCache(maxRadiusPx = 20f, stepPx = 0.5f, edgeTreatment = TileMode.Decal) }
  val lyricsHub = rememberWeftFrameHub(
      reader = lyricsReader,
      idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = lyricsChannel),
  )

  // Inside LazyColumn itemsIndexed:
  LyricLineText(
      line = line,
      modifier = Modifier.weftLayer(lyricsHub) {
          val base = index * 2
          alpha = floatAt(base)
          renderEffect = blurCache.getOrNull(floatAt(base + 1)) // 0 B steady-state & warmed transition
      }
  )
  ```

### 7.4 4 Main Players (`ProgressRail`, `WavySeekBar`, Spotify, AppleMusic, SoundCloud)
* **Channel Schema (32 B / 8 floats):**
  `[0] = progressFraction` ($[0, 1]$), `[1] = progressRatePerSec` (for sub-frame dead-reckoning), `[2] = scrubScaleY`.
* **VSYNC-Exact Extrapolation:** Uses unboxed `ageSeconds` directly inside `WeftLayerScope`:
  ```kotlin
  Box(
      modifier = Modifier.weftLayer(playbackReader, enabled = isPlaying || isScrubbing) {
          val extrapolated = (floatAt(0) + floatAt(1) * ageSeconds).coerceIn(0f, 1f)
          scaleX = extrapolated
          scaleY = floatAt(2)
          transformOrigin = TransformOrigin(0f, 0.5f)
      }
  )
  ```

---

## 8. Complexity Budget ("What We Are NOT Building")

* **No Compose Multiplatform (`desktopMain` / Skiko) fork in this PR:** `Modifier.weftLayer` targets `androidMain` (`dev.weft:weft-compose`) where `Choreographer` and `RenderNode` live. Desktop/Skiko support should share `WeftLayerScope` later via a `withFrameNanos` / Skiko `DisplayLink` `WeftFrameScheduler` without complicating the Android hot path.
* **No custom `RenderNode` reflection hacks:** Public Compose 1.7+ `requireGraphicsContext().createGraphicsLayer()` wraps `android.graphics.RenderNode` natively across API 29–36 without hidden-API greylist risk.
* **No per-node `Choreographer` inside `LazyColumn`:** Enforced via `WeftFrameHub` and the `acquireExclusiveConsumer()` runtime guard.

---

## 9. Phased Rollout & Rollback Plan

1. **Phase 1 — `weft-compose` Core (`WeftLayerScope`, `WeftLayerNode`, `WeftFrameHub`, `WeftBlurCache`):**
   - Land in `android/weft-compose/src/main/kotlin/dev/weft/compose/`.
   - Deprecate `Modifier.weftGraphicsLayer` with `ReplaceWith` and upgrade its backing driver.
   - Add `WeftWakeable` (optional 4-byte `AtomicInteger` hook) in `weft-core`.
   - *Rollback:* Purely additive API; zero breaking changes to `WeftCanvasNode` or `WeftSlotChannel`.
2. **Phase 2 — `WeftBenchApp` A/B Harness (`weft_layer_v2` vs `baseline_tree`):**
   - Replace `WeftLayerPane`'s 96-`Box` `withFrameNanos` demo with `WeftFrameHub` + 96 `Modifier.weftLayer(hub)` children on Vivo V2336 to verify $0\text{ B/frame}$, $1$ recomposition, $1$ measure/layout, and sub-$8.33\text{ ms}$ p99 under `gc_noise=true`.
3. **Phase 3 — Streamify Adoption (Maven Artifact `dev.weft:weft-compose`):**
   - Roll out call sites sequentially behind per-surface feature flags: `ProgressRail` $\rightarrow$ `LiquidGlassTabBar` $\rightarrow$ `MiniPlayerSwipe` $\rightarrow$ `AppleMusicLyricsLines`.
   - *Rollback:* Each call site flips cleanly back to `Modifier.graphicsLayer` via flag.

---

## 10. Verification & Deliverables Matrix (per `AGENTS.md`)

### 10.1 Required Unit & Compose Tests (`weft-compose/src/test/`)
Mirror `WeftCanvasNodeTest.kt` in **`WeftLayerNodeTest.kt`** and **`WeftFrameHubTest.kt`** using a deterministic `FakeWeftSlotSource` and `FakeWeftFrameScheduler`:

| Test Case | Assertion / Falsifiable Check |
| :--- | :--- |
| `invalidateLayer_onlyFires_onNewSlot` | Publish slot `0` $\rightarrow$ `doFrame` calls `invalidateLayer()` once. Next 10 `doFrame`s return `-1` $\rightarrow$ `invalidateLayer()` count remains $1$. |
| `activeSlot_released_onDetach` | Claim slot `3` $\rightarrow$ detach node $\rightarrow$ `fakeSource.releasedSlots == [3]` and `activeSlot == -1` and `scheduler.hasPendingCallback == false`. |
| `activeSlot_released_onReaderSwap` | Claim slot `2` on `readerA` $\rightarrow$ `update()` with `readerB` $\rightarrow$ `readerA.releasedSlots == [2]`, `readerB` claimed immediately. |
| `enabledFalse_unregistersChoreographer_andReleasesPin` | Toggle `enabled = false` $\rightarrow$ `scheduler.hasPendingCallback == false`, `fakeSource.releasedSlots` contains last slot, `GraphicsLayer.translationX` retains last value. |
| `zeroRecomposition_zeroRemeasure_zeroRelayout` | Compose UI test (`createComposeRule()`): drive 60 consecutive slot publications $\rightarrow$ `recompositionCount == 1`, `measureCount == 1`, `layoutCount == 1`, while `GraphicsLayer` properties reflect slot 59. |
| `frameHub_singleClaim_fansOutToAllSiblings` | Attach 15 `WeftHubLayerNode`s to 1 `WeftFrameHub` $\rightarrow$ 1 `doFrame` calls `source.claimNext()` **exactly once** and updates all 15 layers with identical `slotIndex`. |
| `exclusiveConsumerGuard_throwsOnRawReaderSharing` | Attach 2 standalone `WeftLayerNode`s to the same `WeftSlotReader` $\rightarrow$ throws `IllegalStateException` directing caller to `WeftFrameHub`. |
| `blurCache_zeroAlloc_andThresholdNull` | `getOrNull(0.2f) == null`; `getOrNull(6.1f) === getOrNull(6.2f)` (same `RenderEffect` identity at `stepPx = 0.5f`). |
| `channelClosed_stopsChoreographer` | `claimNext()` returns `SLOT_CLOSED` $\rightarrow$ callback not re-posted; `releaseSlot` not called on closed handle. |

### 10.2 Documentation & Script Gate
* Update **`docs/systems/S04-compose-heddle.md`** in the same PR with:
  - Explicit `GraphicsLayer` vs. lambda `placeWithLayer` rationale.
  - `WeftLayerScope`, `WeftFrameHub`, `WeftBlurCache`, and `WeftIdlePolicy` architecture diagrams and contracts.
  - Deprecation notice for `Modifier.weftGraphicsLayer`.
* Run documentation integrity gate before merge:
  ```bash
  python3 scripts/verify_docs.py
  ```

### 10.3 On-Device Allocation & Performance Gate (Vivo V2336, 120 Hz)

| Metric | Measurement Tool | Pass Target |
| :--- | :--- | :--- |
| **Hot-path allocation (`doFrame` + `WeftLayerScope`)** | `gc_noise=false` `art.gc.bytes-allocated` + JVMTI `libweft_alloc_audit.so` under `gc_noise=true` | **$0\text{ B/frame}$**, $0$ objects on `main` (verified 0 `Long` boxing!) |
| **Recompositions / Measures / Layouts** | Instrumented Compose counter over 8 s @ 500 Hz ($960$ frames) | **$1$ total** ($0$ during hot loop) |
| **UI-thread `anim + draw + sync` (1–15 nodes)** | `adb shell dumpsys gfxinfo <pkg> framestats` | p50 $\le 1.5\text{ ms}$, p99 $\le 4.5\text{ ms}$ (well below $8.33\text{ ms}$) |
| **Idle VSYNC wakeups (`enabled=false` or `AutoPark`)** | `perfetto` / `Choreographer#doFrame` trace slice count over 5 s idle | **$0$ `WeftLayerNode` callbacks** |
| **Producer $\rightarrow$ Frame Latch freshness** | `FreshnessRing` + `FrameMetrics` join | p99 $\le 8.33\text{ ms}$ ($1$ VSYNC) |
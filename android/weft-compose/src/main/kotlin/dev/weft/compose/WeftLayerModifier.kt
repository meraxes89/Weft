package dev.weft.compose

import android.view.Choreographer
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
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
import dev.weft.WeftWakeable

/**
 * Idle behavior policy for Choreographer-driven Weft layer nodes.
 *
 * - [Continuous]: keep posting VSYNC callbacks while attached (continuous
 *   60/120 Hz streams like `ProgressRail`, `WavySeekBar`, WeftBenchApp).
 *   The hazard pin stays held.
 * - [AutoPark]: after [idleFrames] consecutive idle VSYNCs, unregister the
 *   Choreographer callback, release the hazard pin, and (optionally) arm the
 *   producer wake hook on [wakeChannel] so a parked LTPO 120 Hz panel steps
 *   down instead of being pinned while idle.
 */
@Stable
public sealed interface WeftIdlePolicy {
    /** Keep claiming on every VSYNC while attached; pin stays held. */
    public data object Continuous : WeftIdlePolicy

    /**
     * Park after [idleFrames] idle VSYNCs; wake within <= 1 VSYNC via
     * [wakeChannel] (a [dev.weft.WeftAtomicWakeChannel] wired to the producer).
     */
    public data class AutoPark(
        public val idleFrames: Int = 12,
        public val wakeChannel: WeftWakeable? = null,
    ) : WeftIdlePolicy
}

/**
 * Zero-boxing receiver for `Modifier.weftLayer` blocks.
 *
 * All timing and geometry fields are unboxed primitives; `floats` / `ints`
 * are pre-mapped direct-buffer views of the claimed slot (use absolute
 * indexed reads — [floatAt] / [intAt] — never `position`/`limit`, so shared
 * readers never interfere). Property setters write straight through to the
 * node-owned explicit [GraphicsLayer] (`RenderNode` staging properties).
 */
@Stable
public interface WeftLayerScope {
    // --- Slot Data Views (pre-mapped DirectByteBuffers; indexed .get(i) only) ---

    /** Direct-buffer float view of the claimed slot's payload. */
    public val floats: java.nio.FloatBuffer

    /** Direct-buffer int view of the claimed slot's payload. */
    public val ints: java.nio.IntBuffer

    /** Index of the claimed slot this frame. */
    public val slotIndex: Int

    /** Absolute indexed float read (0 position mutation, 0 alloc). */
    public fun floatAt(index: Int): Float = floats.get(index)

    /** Absolute indexed int read (0 position mutation, 0 alloc). */
    public fun intAt(index: Int): Int = ints.get(index)

    // --- Unboxed Timing & Extrapolation Primitives ---

    /** Choreographer frame timestamp for the current claim. */
    public val frameTimeNanos: Long

    /** Producer timestamp (ns) stamped into the claimed slot. */
    public val prodTimestampNs: Long

    /** Clamped non-negative age in nanoseconds: `max(0, frameTimeNanos - prodTimestampNs)`. */
    public val ageNanos: Long

    /** Convenience age in seconds for dead-reckoning / velocity extrapolation. */
    public val ageSeconds: Float

    // --- Unboxed Layout Geometry ---

    /** Measured content width in pixels. */
    public val widthPx: Float

    /** Measured content height in pixels. */
    public val heightPx: Float

    /** Screen density of the current composition. */
    public val density: Float

    // --- Direct RenderNode / GraphicsLayer Property Setters ---

    /** Layer translation on X. Writes RenderNode staging properties directly. */
    public var translationX: Float

    /** Layer translation on Y. */
    public var translationY: Float

    /** Layer horizontal scale. */
    public var scaleX: Float

    /** Layer vertical scale. */
    public var scaleY: Float

    /** Layer alpha. */
    public var alpha: Float

    /** Layer rotation around the X axis. */
    public var rotationX: Float

    /** Layer rotation around the Y axis. */
    public var rotationY: Float

    /** Layer rotation around the Z axis. */
    public var rotationZ: Float

    /** Camera distance used for perspective rotations. */
    public var cameraDistance: Float

    /** Pivot point as packed fractions; `TransformOrigin.Center` sentinel-friendly. */
    public var transformOrigin: TransformOrigin

    /** Shadow elevation in pixels. */
    public var shadowElevation: Float

    /** Ambient shadow color. */
    public var ambientShadowColor: androidx.compose.ui.graphics.Color

    /** Spot shadow color. */
    public var spotShadowColor: androidx.compose.ui.graphics.Color

    /** Whether the layer clips its shape outline. */
    public var clip: Boolean

    /** Clip outline shape; `Shape -> Outline` conversion cached by identity. */
    public var shape: androidx.compose.ui.graphics.Shape

    /** RenderEffect; setter guarded by reference identity to skip redundant JNI. */
    public var renderEffect: androidx.compose.ui.graphics.RenderEffect?

    /** Compositing strategy of the layer. */
    public var compositingStrategy: androidx.compose.ui.graphics.layer.CompositingStrategy
}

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

/**
 * Single-node Choreographer-driven `GraphicsLayer` / `RenderNode` driver.
 *
 * Implements the full lifecycle table from the `Modifier.weftLayer` spec:
 * claim -> apply -> `invalidateLayer()` on new slots only; detach / reader
 * swap / `enabled` gating / AutoPark release the hazard pin; `SLOT_CLOSED`
 * stops VSYNC polling without touching the freed arena.
 *
 * Split out from [WeftLayerNode] so the 9 falsifiable spec checks run as
 * plain JUnit tests without a Compose coordinator (same pattern as
 * `WeftCanvasNode`'s doFrame tests).
 */
internal class WeftLayerDriver(
    internal var source: WeftSlotSource,
    private val scheduler: WeftFrameScheduler,
    internal val scope: WeftLayerScopeImpl,
    private val invalidator: WeftLayerInvalidator,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    enabled: Boolean = true,
) : Choreographer.FrameCallback {

    /** Test/telemetry hook for "invalidateLayer() fired" counts. */
    internal var invalidateCount: Long = 0L
        private set

    private var enabled: Boolean = enabled
    private var idlePolicy: WeftIdlePolicy = idlePolicy
    private var freshnessRing: FreshnessRing? = null
    private var block: WeftLayerScope.() -> Unit = {}

    private var attached: Boolean = false
    internal var activeSlot: Int = SLOT_NONE
        private set
    private var activeFrameNanos: Long = 0L
    private var activeProdTsNs: Long = 0L
    private var callbackScheduled: Boolean = false
    private var consecutiveIdleFrames: Int = 0
    private var parked: Boolean = false
    private var channelClosed: Boolean = false

    // Pre-allocated zero-alloc wake runnable for AutoPark mode
    private val wakeRunnable = Runnable {
        if (attached && enabled && !callbackScheduled) {
            consecutiveIdleFrames = 0
            parked = false
            tryImmediateClaimAndApply(System.nanoTime())
            scheduleFrame()
        }
    }

    fun onAttach() {
        check(source.acquireExclusiveConsumer()) {
            "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
        }
        attached = true
        consecutiveIdleFrames = 0
        channelClosed = false
        if (enabled) {
            // Synchronous initial claim prevents 1-frame flash on LazyColumn item mount
            tryImmediateClaimAndApply(System.nanoTime())
            scheduleFrame()
        }
    }

    fun onDetach() {
        unscheduleFrame()
        unregisterWakeHook()
        releaseActiveSlot()
        source.releaseExclusiveConsumer()
        attached = false
    }

    /**
     * Spec lifecycle `update()` path: source swap, enabled gating, block swap.
     * Returns true when the driver re-applied and re-invalidated the layer.
     */
    fun updateConfig(
        newSource: WeftSlotSource?,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        newBlock: WeftLayerScope.() -> Unit,
    ) {
        val sourceChanged = newSource != null && newSource !== source
        val enabledChanged = newEnabled != enabled
        val blockChanged = newBlock !== block

        freshnessRing = newFreshnessRing
        idlePolicy = newIdlePolicy
        block = newBlock

        if (sourceChanged) {
            val oldSource = source
            unscheduleFrame()
            unregisterWakeHook()
            releaseActiveSlot()
            oldSource.releaseExclusiveConsumer()

            @Suppress("NAME_SHADOWING")
            val newSource = newSource!!
            if (attached) {
                check(newSource.acquireExclusiveConsumer()) {
                    "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
                }
            }
            source = newSource
        }

        enabled = newEnabled

        if (!attached) return

        if (!enabled) {
            unscheduleFrame()
            unregisterWakeHook()
            // Release hazard pin while RenderNode retains last applied visual transform!
            releaseActiveSlot()
            return
        }

        if (sourceChanged || enabledChanged) {
            consecutiveIdleFrames = 0
            parked = false
            channelClosed = false
            tryImmediateClaimAndApply(System.nanoTime())
            scheduleFrame()
        } else if (blockChanged && activeSlot >= 0) {
            // Re-apply once if captured layout constants in caller lambda changed while idle
            applyActiveSlot()
            invalidateLayerNow()
        }
    }

    /**
     * Spec lifecycle measure() path: layout geometry refresh. Returns true
     * when geometry changed and a held slot was re-applied.
     */
    fun onLayoutGeometry(width: Int, height: Int, density: androidx.compose.ui.unit.Density, dir: androidx.compose.ui.unit.LayoutDirection) {
        scope.updateLayoutGeometry(width, height, density, dir)
        if (activeSlot >= 0) {
            applyActiveSlot()
        }
    }

    fun bindLayer(layer: GraphicsLayer?) {
        scope.bindLayer(layer)
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackScheduled = false
        if (!attached || !enabled) return

        val claimStartNs = if (freshnessRing != null) System.nanoTime() else 0L
        val nextSlot = source.claimNext(activeSlot)

        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            return // Channel closed — stop VSYNC polling cleanly
        }

        if (nextSlot >= 0) {
            consecutiveIdleFrames = 0
            parked = false
            activeSlot = nextSlot
            activeFrameNanos = frameTimeNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            freshnessRing?.record(frameTimeNanos, prodTs, claimStartNs)

            applyActiveSlot()
            invalidateLayerNow() // RenderThread sync ONLY; 0 measure, 0 layout, 0 recomposition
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
        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            channelClosed = true
            return
        }
        if (nextSlot >= 0) {
            activeSlot = nextSlot
            activeFrameNanos = nowNanos
            activeProdTsNs = source.slotProdTimestampNs(nextSlot)
            applyActiveSlot()
            invalidateLayerNow()
        }
    }

    private fun applyActiveSlot() {
        val slot = activeSlot
        if (slot < 0) return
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
        parked = true
        // Dekker re-check closes the publish-vs-park race window
        val lateSlot = source.claimNext(SLOT_NONE)
        if (lateSlot >= 0) {
            wakeChannel.disarmWakeCallback(wakeRunnable)
            parked = false
            activeSlot = lateSlot
            activeFrameNanos = System.nanoTime()
            activeProdTsNs = source.slotProdTimestampNs(lateSlot)
            applyActiveSlot()
            invalidateLayerNow()
            scheduleFrame()
        }
    }

    internal fun isParked(): Boolean = parked

    private fun scheduleFrame() {
        if (!callbackScheduled && attached && enabled && !channelClosed) {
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
        parked = false
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = SLOT_NONE
            source.releaseSlot(slot)
        }
    }

    internal fun invalidateLayerNow() {
        invalidateCount++
        invalidator.invalidateLayer()
    }
}

/** Bridge so the driver can invalidate the Compose layer without a node reference. */
internal fun interface WeftLayerInvalidator {
    fun invalidateLayer()
}

/**
 * Primary single-reader Choreographer-driven `GraphicsLayer` modifier
 * (LiquidGlassTabBar, ProgressRail, WavySeekBar).
 *
 * Claims the latest slot on each VSYNC and applies [block] to the node-owned
 * explicit `GraphicsLayer` with **0 recompositions, 0 re-measures, 0
 * re-layouts, 0 B/frame** hot-path allocation, and 0 SnapshotState reads.
 *
 * @param reader slot reader to claim from. A raw reader may back at most one
 * standalone `weftLayer`; share [WeftFrameHub] for sibling consumers.
 * @param enabled explicit gate: `false` unregisters the Choreographer
 * callback and releases the hazard pin while the RenderNode keeps its last
 * written visual state (0 idle VSYNCs while off).
 * @param idlePolicy idle behavior; see [WeftIdlePolicy].
 * @param freshnessRing optional producer->latch freshness telemetry.
 * @param block property mutation block invoked with a reusable
 * [WeftLayerScope]; must not capture per-frame allocations.
 */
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

/** Single-reader [WeftHeddle] convenience overload (replaces the deprecated
 * static `weftGraphicsLayer` which froze at frame 0). */
public fun Modifier.weftLayer(
    heddle: WeftHeddle,
    enabled: Boolean = true,
    freshnessRing: FreshnessRing? = null,
    block: WeftLayerScope.() -> Unit,
): Modifier = this then WeftLayerElement(
    sourceKey = heddle,
    sourceFactory = { WeftHeddleSlotSource(heddle) },
    enabled = enabled,
    idlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing = freshnessRing,
    block = block,
)

/** Hub-backed multi-node fanout modifier: 1 reader + 1 Choreographer for N siblings. */
public fun Modifier.weftLayer(
    hub: WeftFrameHub,
    enabled: Boolean = true,
    block: WeftLayerScope.() -> Unit,
): Modifier = this then WeftHubLayerElement(
    hub = hub,
    enabled = enabled,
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

/**
 * LayoutModifierNode that owns an explicit [GraphicsLayer] and places the
 * child with `placeWithLayer(0, 0, layer)` — never the lambda overload,
 * which silently freezes when `invalidateLayer()` is called.
 */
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

    private val driver = WeftLayerDriver(
        source = source,
        scheduler = scheduler,
        scope = WeftLayerScopeImpl(),
        invalidator = WeftLayerInvalidator { invalidateLayer() },
        idlePolicy = idlePolicy,
        enabled = enabled,
    )

    private var ownedLayer: GraphicsLayer? = null

    internal var activeSlot: Int
        get() = driver.activeSlot
        private set(value) {}

    override fun onAttach() {
        driver.onAttach()
        ownedLayer = requireGraphicsContext().createGraphicsLayer().also {
            driver.bindLayer(it)
        }
    }

    override fun onDetach() {
        driver.onDetach()
        ownedLayer?.let {
            driver.bindLayer(null)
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
        val newSource = if (newSourceKey !== sourceKey) newSourceFactory() else null
        sourceKey = newSourceKey
        driver.updateConfig(
            newSource = newSource,
            newEnabled = newEnabled,
            newIdlePolicy = newIdlePolicy,
            newFreshnessRing = newFreshnessRing,
            newBlock = newBlock,
        )
        if (newSource != null) source = newSource
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        driver.onLayoutGeometry(
            width = placeable.width,
            height = placeable.height,
            density = requireDensity(),
            dir = requireLayoutDirection(),
        )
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
        driver.doFrame(frameTimeNanos)
    }
}

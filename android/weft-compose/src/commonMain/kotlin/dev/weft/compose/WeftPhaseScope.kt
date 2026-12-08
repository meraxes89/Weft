package dev.weft.compose

import androidx.compose.runtime.Stable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.invalidateLayer
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import dev.weft.playhead.WeftPlayheadExtrapolator
import dev.weft.weftNanoTime

/**
 * Restricts 120 Hz Weft phase/playhead sampling to draw-phase and layer-phase receivers.
 */
@DslMarker
public annotation class WeftRenderPhaseDsl

/**
 * Debug/CI tripwire that rejects reading 120 Hz Weft values inside Compose composition.
 */
public object WeftSnapshotGuard {
    /**
     * When `true` (default), reading a [WeftPhaseSource] while a Compose composition
     * snapshot read observer is active throws [IllegalStateException].
     */
    public var strictDebugChecks: Boolean = true

    public inline fun assertNotInComposition() {
        if (strictDebugChecks && Snapshot.current.readObserver != null) {
            error(
                "Weft invariant violation: 120 Hz Weft values cannot be read in Composition. " +
                    "Move read into Modifier.weftPhaseCanvas, Modifier.weftPhaseLayer, " +
                    "Modifier.weftLayer, or Modifier.weftCanvasScope.",
            )
        }
    }
}

/**
 * Draw/layer-phase-only 120 Hz normalized phase source (`0f..1f`).
 * Never exposes `State<Float>` so Compose `RecomposeScope`s cannot subscribe to frame ticks.
 */
@Stable
public interface WeftPhaseSource {
    public val isActive: Boolean
    public fun sampleFloat(frameTimeNanos: Long): Float
}

/**
 * Receiver valid ONLY inside [Modifier.weftPhaseCanvas] and [Modifier.weftPhaseLayer].
 */
@WeftRenderPhaseDsl
public class WeftPhaseScope internal constructor() {
    @PublishedApi
    internal var frameTimeNanos: Long = 0L

    public fun WeftPhaseSource.readFloat(): Float {
        WeftSnapshotGuard.assertNotInComposition()
        return sampleFloat(frameTimeNanos)
    }

    public fun WeftPlayheadExtrapolator.readPositionMs(): Long {
        WeftSnapshotGuard.assertNotInComposition()
        return positionMs
    }
}

/**
 * Zero-allocation, idle-parked normalized animation phase (`0f..1f`) sampled strictly
 * in draw or layer phase.
 */
@Stable
public class WeftAnimatedPhaseSource internal constructor(
    public val tag: String,
    durationMs: Int,
    private val reverse: Boolean,
    initialPhase: Float,
) : WeftPhaseSource {

    private val safeDurationNs: Long = (durationMs.coerceAtLeast(1).toLong()) * 1_000_000L
    private var startNanos: Long = 0L
    private var hasStart: Boolean = false
    private var currentPhase: Float = initialPhase.coerceIn(0f, 1f)

    override var isActive: Boolean = false
        internal set

    internal fun setActiveState(active: Boolean) {
        if (isActive == active) return
        isActive = active
        if (!active) {
            hasStart = false
        }
    }

    override fun sampleFloat(frameTimeNanos: Long): Float {
        WeftSnapshotGuard.assertNotInComposition()
        if (!isActive) return currentPhase
        val nowNs = if (frameTimeNanos > 0L) frameTimeNanos else weftNanoTime()
        if (!hasStart) {
            startNanos = nowNs
            hasStart = true
        }
        val elapsedNs = (nowNs - startNanos).coerceAtLeast(0L)
        val rawCycle = (elapsedNs % safeDurationNs).toFloat() / safeDurationNs.toFloat()
        val phase =
            if (!reverse) {
                rawCycle
            } else {
                val periodIndex = (elapsedNs / safeDurationNs) and 1L
                if (periodIndex == 0L) rawCycle else 1f - rawCycle
            }
        currentPhase = phase
        return phase
    }
}

/** Unboxed SAM drawer for [Modifier.weftPhaseCanvas]. */
public fun interface WeftPhaseDrawer {
    public fun ContentDrawScope.draw(scope: WeftPhaseScope, phase: Float)
}

/** Unboxed SAM updater for [Modifier.weftPhaseLayer]. */
public fun interface WeftPhaseLayerUpdater {
    public fun GraphicsLayerScope.update(scope: WeftPhaseScope, phase: Float)
}

/**
 * Draws a [WeftPhaseSource] strictly in the Compose draw phase with 0 recompositions/sec
 * and automatic 0 Hz idle parking via [WeftWakeAuthority].
 */
public fun Modifier.weftPhaseCanvas(
    source: WeftAnimatedPhaseSource,
    active: Boolean = source.isActive,
    drawContentBefore: Boolean = true,
    onDraw: WeftPhaseDrawer,
): Modifier = this then WeftPhaseCanvasElement(
    source = source,
    active = active,
    drawContentBefore = drawContentBefore,
    onDraw = onDraw,
)

/**
 * Applies a [WeftPhaseSource] to a Compose layer strictly in the placement/layer phase
 * with 0 recompositions/sec and automatic 0 Hz idle parking via [WeftWakeAuthority].
 */
public fun Modifier.weftPhaseLayer(
    source: WeftAnimatedPhaseSource,
    active: Boolean = source.isActive,
    onUpdate: WeftPhaseLayerUpdater,
): Modifier = this then WeftPhaseLayerElement(
    source = source,
    active = active,
    onUpdate = onUpdate,
)

private data class WeftPhaseCanvasElement(
    val source: WeftAnimatedPhaseSource,
    val active: Boolean,
    val drawContentBefore: Boolean,
    val onDraw: WeftPhaseDrawer,
) : ModifierNodeElement<WeftPhaseCanvasNode>() {
    override fun create(): WeftPhaseCanvasNode =
        WeftPhaseCanvasNode(source, active, drawContentBefore, onDraw)

    override fun update(node: WeftPhaseCanvasNode) {
        node.update(source, active, drawContentBefore, onDraw)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftPhaseCanvas"
        properties["tag"] = source.tag
        properties["active"] = active
    }
}

private class WeftPhaseCanvasNode(
    private var source: WeftAnimatedPhaseSource,
    private var active: Boolean,
    private var drawContentBefore: Boolean,
    private var onDraw: WeftPhaseDrawer,
) : Modifier.Node(), DrawModifierNode {

    private val phaseScope = WeftPhaseScope()
    private var lastFrameNanos: Long = 0L
    private var lease: WeftWakeLease? = null

    override fun onAttach() {
        syncLease()
    }

    override fun onDetach() {
        lease?.release()
        lease = null
    }

    fun update(
        newSource: WeftAnimatedPhaseSource,
        newActive: Boolean,
        newDrawContentBefore: Boolean,
        newOnDraw: WeftPhaseDrawer,
    ) {
        val sourceChanged = source !== newSource
        if (sourceChanged) {
            lease?.release()
            lease = null
            source = newSource
        }
        active = newActive
        drawContentBefore = newDrawContentBefore
        onDraw = newOnDraw
        source.setActiveState(active)
        if (isAttached) {
            syncLease()
            invalidateDraw()
        }
    }

    private fun syncLease() {
        val currentLease = lease ?: WeftWakeAuthority.Global.createLease(source.tag) { frameNanos ->
            lastFrameNanos = frameNanos
            if (isAttached) invalidateDraw()
        }.also { lease = it }
        source.setActiveState(active)
        currentLease.setActive(active)
    }

    override fun ContentDrawScope.draw() {
        if (drawContentBefore) drawContent()
        phaseScope.frameTimeNanos = lastFrameNanos
        val phase = source.sampleFloat(lastFrameNanos)
        with(onDraw) {
            draw(phaseScope, phase)
        }
    }
}

private data class WeftPhaseLayerElement(
    val source: WeftAnimatedPhaseSource,
    val active: Boolean,
    val onUpdate: WeftPhaseLayerUpdater,
) : ModifierNodeElement<WeftPhaseLayerNode>() {
    override fun create(): WeftPhaseLayerNode = WeftPhaseLayerNode(source, active, onUpdate)

    override fun update(node: WeftPhaseLayerNode) {
        node.update(source, active, onUpdate)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftPhaseLayer"
        properties["tag"] = source.tag
        properties["active"] = active
    }
}

private class WeftPhaseLayerNode(
    private var source: WeftAnimatedPhaseSource,
    private var active: Boolean,
    private var onUpdate: WeftPhaseLayerUpdater,
) : Modifier.Node(), LayoutModifierNode {

    private val phaseScope = WeftPhaseScope()
    private var lastFrameNanos: Long = 0L
    private var lease: WeftWakeLease? = null

    override fun onAttach() {
        syncLease()
    }

    override fun onDetach() {
        lease?.release()
        lease = null
    }

    fun update(
        newSource: WeftAnimatedPhaseSource,
        newActive: Boolean,
        newOnUpdate: WeftPhaseLayerUpdater,
    ) {
        val sourceChanged = source !== newSource
        if (sourceChanged) {
            lease?.release()
            lease = null
            source = newSource
        }
        active = newActive
        onUpdate = newOnUpdate
        source.setActiveState(active)
        if (isAttached) {
            syncLease()
            invalidateLayer()
        }
    }

    private fun syncLease() {
        val currentLease = lease ?: WeftWakeAuthority.Global.createLease(source.tag) { frameNanos ->
            lastFrameNanos = frameNanos
            if (isAttached) invalidateLayer()
        }.also { lease = it }
        source.setActiveState(active)
        currentLease.setActive(active)
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                phaseScope.frameTimeNanos = lastFrameNanos
                val phase = source.sampleFloat(lastFrameNanos)
                with(onUpdate) {
                    update(phaseScope, phase)
                }
            }
        }
    }
}

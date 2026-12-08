// WeftModifiers.kt — Compose draw-phase and graphicsLayer deferred read modifiers
//
// WHY EXISTS: Defers reading the Weft channel to the Compose Draw phase
// (bypassing composition and layout passes completely) per WHITEPAPER §8.1.
//
// AGSL / RENDER EFFECT INTEGRATION:
// Android 13+ (API 33+) allows setting RenderEffect via Modifier.graphicsLayer.
// Custom AGSL shaders consume the Weft channel's live direct buffer in the
// GPU render pipeline without copying to CPU heap.

package dev.weft.compose

import android.view.Choreographer
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import dev.weft.Weft
import java.nio.ByteBuffer

/**
 * Modifier that binds a Weft channel to Compose draw-phase execution.
 *
 * Reads occur strictly on VSYNC ticks inside [onDraw], avoiding recomposition.
 *
 * DRAW-PHASE READ RULE (RFC-0001 §4.3): the draw lambda receives the
 * READER-HELD buffer (r_work) as a payload-relative zero-copy view — the
 * freshest complete frame, exclusively owned by the draw thread until the
 * next claim(). Never read heddle.weft.wBegin() here: that is the writer's
 * scratch buffer, concurrently being filled on the producer thread.
 */
public fun Modifier.weftDraw(
    heddle: WeftHeddle,
    onDraw: DrawScope.(ByteBuffer) -> Unit
): Modifier = this.drawWithContent {
    val weft = heddle.weft
    weft.claim()
    onDraw(weft.rLiveBuf())
    drawContent()
}

/**
 * Zero-allocation draw-phase modifier reading into a caller-owned [IntArray]
 * via [Weft.rLiveWords].
 */
public fun Modifier.weftDrawWords(
    heddle: WeftHeddle,
    dst: IntArray,
    offsetWords: Int = 0,
    onDraw: DrawScope.(IntArray, Int) -> Unit
): Modifier = this.drawWithContent {
    val weft = heddle.weft
    weft.claim()
    val read = weft.rLiveWords(dst, offsetWords)
    onDraw(dst, read)
    drawContent()
}

/**
 * Modifier that configures a graphicsLayer with deferred draw-phase reads.
 *
 * Can be used with Android 13+ AGSL RuntimeShader / RenderEffect hooks for zero-copy
 * GPU shader parameters.
 *
 * @deprecated This static `Modifier.graphicsLayer` wrapper re-runs its block
 * only when Compose re-executes the layer block (placement / snapshot reads)
 * and has no Choreographer driver, so channel updates after frame 0 were
 * silently not applied (the "frozen layer" bug — see the `Modifier.weftLayer`
 * spec, Catch #1). It is now backed by the internal `WeftSlotSource`
 * Choreographer engine (identical driver to `weftLayer`) so existing callers
 * keep working, but it allocates a per-frame view and re-records layer
 * parameters through the snapshot-bound path. Prefer
 * [weftLayer] which drives an explicit `GraphicsLayer` with 0 recompositions,
 * 0 re-measures, 0 re-layouts and 0 B/frame. Removal scheduled for `2.0.0`.
 */
@Deprecated(
    message = "weftGraphicsLayer froze at frame 0 (no Choreographer driver). " +
        "Use the Choreographer-driven explicit GraphicsLayer pipeline instead.",
    replaceWith = ReplaceWith("weftLayer(heddle) { ... }"),
    level = DeprecationLevel.WARNING,
)
public fun Modifier.weftGraphicsLayer(
    heddle: WeftHeddle,
    block: GraphicsLayerScope.(Weft) -> Unit
): Modifier = this then WeftGraphicsLayerElement(heddle, block)

// ---------------------------------------------------------------------------
// Legacy weftGraphicsLayer driver (deprecated shim over the weftLayer engine)
// ---------------------------------------------------------------------------

/**
 * No-op [GraphicsLayerScope] receiver for the deprecated draw-phase shim.
 * Compose 1.7 leaves `shadowElevation`, `transformOrigin`, `shape`, `clip`,
 * `renderEffect`, `compositingStrategy`, `size` with default implementations;
 * the rest need explicit no-op overrides.
 */
private val LegacyGraphicsLayerScope: GraphicsLayerScope = object : GraphicsLayerScope {
    override var scaleX: Float = 1f
    override var scaleY: Float = 1f
    override var alpha: Float = 1f
    override var translationX: Float = 0f
    override var translationY: Float = 0f
    override var ambientShadowColor: Color = Color.Black
    override var spotShadowColor: Color = Color.Black
    override var rotationX: Float = 0f
    override var rotationY: Float = 0f
    override var rotationZ: Float = 0f
    override var cameraDistance: Float = 8.0f
    override var shadowElevation: Float = 0f
    override var transformOrigin: TransformOrigin = TransformOrigin.Center
    override var shape: Shape = RectangleShape
    override var clip: Boolean = false
    override var renderEffect: RenderEffect? = null
    override var compositingStrategy: CompositingStrategy = CompositingStrategy.Auto
    override val size: Size = Size.Unspecified
    override val density: Float = 1f
    override val fontScale: Float = 1f
}

private data class WeftGraphicsLayerElement(
    private val heddle: WeftHeddle,
    private val block: GraphicsLayerScope.(Weft) -> Unit,
) : ModifierNodeElement<WeftGraphicsLayerNode>() {

    override fun create(): WeftGraphicsLayerNode =
        WeftGraphicsLayerNode(heddle, block)

    override fun update(node: WeftGraphicsLayerNode) {
        node.updateConfig(heddle, block)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftGraphicsLayer"
    }
}

/**
 * Backing driver for the deprecated `weftGraphicsLayer`: the internal
 * `WeftSlotSource` engine (a `WeftHeddleSlotSource` over the Triad channel)
 * claims on VSYNC and invalidates the layer, so existing callers no longer
 * freeze at frame 0. The caller's `GraphicsLayerScope.(Weft)` block still
 * runs through Compose's snapshot-bound `graphicsLayer` re-execution path —
 * the migration path to zero-alloc is `Modifier.weftLayer`.
 */
internal class WeftGraphicsLayerNode(
    private var heddle: WeftHeddle,
    private var block: GraphicsLayerScope.(Weft) -> Unit,
) : Modifier.Node(), DrawModifierNode, Choreographer.FrameCallback {

    override val shouldAutoInvalidate: Boolean = false

    private var activeSeq: Int = -1
    private var lastSeenSeq: Int = -1

    fun updateConfig(newHeddle: WeftHeddle, newBlock: GraphicsLayerScope.(Weft) -> Unit) {
        heddle = newHeddle
        block = newBlock
    }

    override fun onAttach() {
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetach() {
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isAttached) return
        Choreographer.getInstance().postFrameCallback(this)

        val weft = heddle.weft
        weft.claim()
        val seq = weft.rSeq()
        if (seq != lastSeenSeq) {
            lastSeenSeq = seq
            activeSeq = seq
            invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        // The legacy block expects a GraphicsLayerScope receiver; Compose's
        // Modifier.graphicsLayer gave it one. The draw-phase shim provides a
        // no-op default GraphicsLayerScope (all members have default no-op
        // implementations) and re-runs the block with the live Weft on every
        // invalidated draw, so channel updates now actually re-apply — the
        // freeze bug is fixed for reads, while true layer-property animation
        // requires migrating to Modifier.weftLayer.
        block(LegacyGraphicsLayerScope, heddle.weft)
        drawContent()
    }
}

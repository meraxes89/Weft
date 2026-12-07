package dev.weft.compose

import android.graphics.Canvas
import android.view.Choreographer
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader
import java.nio.FloatBuffer

/**
 * Zero-Snapshot, zero-allocation draw modifier driven directly by [Choreographer].
 *
 * Unlike `LaunchedEffect` + `withFrameNanos` + `MutableLongState`, [WeftCanvasNode]
 * never writes Compose Snapshot state and never wakes the Recomposer after mount.
 */
fun Modifier.weftCanvas(
    reader: WeftSlotReader,
    freshnessRing: FreshnessRing? = null,
    onDraw: (canvas: Canvas, floats: FloatBuffer, frameTimeNanos: Long, width: Float, height: Float) -> Unit
): Modifier = this then WeftCanvasElement(reader, freshnessRing, onDraw)

private data class WeftCanvasElement(
    val reader: WeftSlotReader,
    val freshnessRing: FreshnessRing?,
    val onDraw: (Canvas, FloatBuffer, Long, Float, Float) -> Unit
) : ModifierNodeElement<WeftCanvasNode>() {
    override fun create(): WeftCanvasNode = WeftCanvasNode(reader, freshnessRing, onDraw)

    override fun update(node: WeftCanvasNode) {
        node.updateParams(reader, freshnessRing, onDraw)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftCanvas"
    }
}

internal class WeftCanvasNode(
    private var reader: WeftSlotReader,
    private var freshnessRing: FreshnessRing?,
    private var drawCallback: (Canvas, FloatBuffer, Long, Float, Float) -> Unit
) : Modifier.Node(), DrawModifierNode, Choreographer.FrameCallback {

    private var choreographer: Choreographer? = null
    private var activeSlot: Int = -1
    private var activeFrameNanos: Long = 0L

    fun updateParams(
        newReader: WeftSlotReader,
        newFreshnessRing: FreshnessRing?,
        newCallback: (Canvas, FloatBuffer, Long, Float, Float) -> Unit
    ) {
        if (reader !== newReader && activeSlot >= 0) {
            reader.releaseSlot(activeSlot)
            activeSlot = -1
        }
        reader = newReader
        freshnessRing = newFreshnessRing
        drawCallback = newCallback
    }

    override fun onAttach() {
        choreographer = Choreographer.getInstance().also {
            it.postFrameCallback(this)
        }
    }

    override fun onDetach() {
        choreographer?.removeFrameCallback(this)
        choreographer = null
        if (activeSlot >= 0) {
            reader.releaseSlot(activeSlot)
            activeSlot = -1
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isAttached) return
        choreographer?.postFrameCallback(this)

        val claimStart = System.nanoTime()
        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot >= 0) {
            activeSlot = nextSlot
        }
        activeFrameNanos = frameTimeNanos

        if (activeSlot >= 0) {
            val prodTs = reader.slotProdTimestampNs(activeSlot)
            freshnessRing?.record(frameTimeNanos, prodTs, claimStart)
            invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        val slot = activeSlot
        if (slot >= 0) {
            drawCallback(
                drawContext.canvas.nativeCanvas,
                reader.floatView(slot),
                activeFrameNanos,
                size.width,
                size.height
            )
        }
    }
}

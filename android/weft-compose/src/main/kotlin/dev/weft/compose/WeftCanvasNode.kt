package dev.weft.compose

import android.graphics.Canvas
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader
import java.nio.FloatBuffer

/**
 * Zero-Snapshot, zero-allocation draw modifier driven directly by Choreographer.
 *
 * Unlike `LaunchedEffect` + `withFrameNanos` + `MutableLongState`, [WeftCanvasNode]
 * never writes Compose Snapshot state and never wakes the Recomposer after mount.
 *
 * Workstream 4: the shared slot-claiming / Choreographer / FreshnessRing /
 * `releaseSlot` / reader-swap / AutoPark lifecycle now lives in [BaseWeftDrawNode];
 * this class keeps only the raw android.graphics.Canvas draw specialization
 * (external behaviour and the public [weftCanvas] API are unchanged).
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
    reader: WeftSlotReader,
    freshnessRing: FreshnessRing?,
    private var drawCallback: (Canvas, FloatBuffer, Long, Float, Float) -> Unit,
) : BaseWeftDrawNode(
    source = WeftSlotReaderSource(reader),
    sourceKey = reader,
    enabled = true,
    idlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing = freshnessRing,
    scheduler = WeftFrameScheduler.AndroidChoreographer,
) {

    fun updateParams(
        newReader: WeftSlotReader,
        newFreshnessRing: FreshnessRing?,
        newCallback: (Canvas, FloatBuffer, Long, Float, Float) -> Unit,
    ) {
        drawCallback = newCallback
        updateBaseConfig(
            newSourceKey = newReader,
            newSourceFactory = { WeftSlotReaderSource(newReader) },
            newEnabled = true,
            newIdlePolicy = WeftIdlePolicy.Continuous,
            newFreshnessRing = newFreshnessRing,
            forceRedrawIfActive = false,
        )
    }

    override fun ContentDrawScope.draw() {
        val slot = activeSlot
        if (slot >= 0) {
            drawCallback(
                drawContext.canvas.nativeCanvas,
                source.floatView(slot),
                activeFrameNanos,
                size.width,
                size.height
            )
        }
    }
}

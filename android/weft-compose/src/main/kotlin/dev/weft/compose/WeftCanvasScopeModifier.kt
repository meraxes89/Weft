// WeftCanvasScopeModifier.kt — Modifier.weftCanvasScope + unboxed SAM drawer (Workstream 4)
//
// WHY EXISTS (StreamifyWeft spec §4.2, Catch #2): a plain Kotlin lambda type like
// `(DrawScope, FloatBuffer, IntBuffer, Long) -> Unit` compiles to Function4<..., Long>
// and autoboxes the nanosecond timestamp (24-48 B per 120 Hz VSYNC, since values
// beyond LongCache's [-128, 127] never hit the cache). Declaring an explicit
// `fun interface WeftCanvasScopeDrawer` compiles the call site to a primitive
// JVM descriptor `(DrawScope, FloatBuffer, IntBuffer, long) -> void` — ZERO boxing,
// while callers keep identical trailing-lambda ergonomics.

package dev.weft.compose

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Unboxed SAM drawer for [Modifier.weftCanvasScope].
 * Compiles to `(DrawScope, FloatBuffer, IntBuffer, long) -> void` with ZERO `Long`
 * autoboxing.
 *
 * Allocation guidance: pre-allocate `Path()`, `Paint()`, `Stroke()`, and `FloatArray`
 * outside [draw] via `remember { ... }`, and call `path.rewind()` inside [draw] to
 * preserve 0 B/frame.
 */
public fun interface WeftCanvasScopeDrawer {
    /** Runs in the Compose [DrawScope] phase on every newly claimed slot (0 B/frame). */
    public fun DrawScope.draw(floats: FloatBuffer, ints: IntBuffer, frameTimeNanos: Long)
}

/**
 * Compose [DrawScope] variant of [weftCanvas].
 *
 * Runs [onDraw] with `ContentDrawScope` as receiver on new Weft slots with
 * 0 recompositions, 0 layout passes, and 0 B/frame allocation. While no slot has
 * been claimed yet the modifier draws nothing (procedural surface semantics);
 * set [drawContentAfter] to draw the wrapped content underneath/after the drawer.
 *
 * @param reader slot channel reader claimed once per Choreographer frame
 * @param idlePolicy `Continuous` (default — safe for external C11 producers) or
 * `AutoPark(idleFrames, wakeChannel)` for Kotlin producers with a wake hook
 * @param drawContentAfter when true, also draws the wrapped content after [onDraw]
 */
public fun Modifier.weftCanvasScope(
    reader: WeftSlotReader,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    drawContentAfter: Boolean = false,
    onDraw: WeftCanvasScopeDrawer,
): Modifier = this then WeftCanvasScopeElement(
    sourceKey = reader,
    sourceFactory = { WeftSlotReaderSource(reader) },
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    drawContentAfter = drawContentAfter,
    onDraw = onDraw,
)

private data class WeftCanvasScopeElement(
    val sourceKey: Any,
    val sourceFactory: () -> WeftSlotSource,
    val enabled: Boolean,
    val idlePolicy: WeftIdlePolicy,
    val freshnessRing: FreshnessRing?,
    val drawContentAfter: Boolean,
    val onDraw: WeftCanvasScopeDrawer,
) : ModifierNodeElement<WeftCanvasScopeNode>() {

    override fun create(): WeftCanvasScopeNode = WeftCanvasScopeNode(
        source = sourceFactory(),
        sourceKey = sourceKey,
        enabled = enabled,
        idlePolicy = idlePolicy,
        freshnessRing = freshnessRing,
        drawContentAfter = drawContentAfter,
        onDraw = onDraw,
    )

    override fun update(node: WeftCanvasScopeNode) {
        node.update(
            newSourceKey = sourceKey,
            newSourceFactory = sourceFactory,
            newEnabled = enabled,
            newIdlePolicy = idlePolicy,
            newFreshnessRing = freshnessRing,
            newDrawContentAfter = drawContentAfter,
            newOnDraw = onDraw,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftCanvasScope"
        properties["enabled"] = enabled
        properties["drawContentAfter"] = drawContentAfter
    }
}

/**
 * DrawScope specialization over [BaseWeftDrawNode] — no per-frame Choreographer or
 * slot lifecycle code of its own.
 */
internal class WeftCanvasScopeNode(
    source: WeftSlotSource,
    sourceKey: Any,
    enabled: Boolean,
    idlePolicy: WeftIdlePolicy,
    freshnessRing: FreshnessRing?,
    private var drawContentAfter: Boolean,
    private var onDraw: WeftCanvasScopeDrawer,
    scheduler: WeftFrameScheduler = WeftFrameScheduler.AndroidChoreographer,
) : BaseWeftDrawNode(source, sourceKey, enabled, idlePolicy, freshnessRing, scheduler) {

    fun update(
        newSourceKey: Any,
        newSourceFactory: () -> WeftSlotSource,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        newDrawContentAfter: Boolean,
        newOnDraw: WeftCanvasScopeDrawer,
    ) {
        val changed = (newOnDraw !== onDraw || newDrawContentAfter != drawContentAfter)
        drawContentAfter = newDrawContentAfter
        onDraw = newOnDraw
        updateBaseConfig(
            newSourceKey = newSourceKey,
            newSourceFactory = newSourceFactory,
            newEnabled = newEnabled,
            newIdlePolicy = newIdlePolicy,
            newFreshnessRing = newFreshnessRing,
            forceRedrawIfActive = changed,
        )
    }

    override fun ContentDrawScope.draw() {
        val slot = activeSlot
        if (slot >= 0) {
            with(onDraw) {
                draw(source.floatView(slot), source.intView(slot), activeFrameNanos)
            }
        }
        if (drawContentAfter) drawContent()
    }
}

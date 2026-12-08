// WeftShaderNodes.kt — Zero-allocation dual-mode shader modifier nodes
//
// WHY EXISTS (StreamifyWeft spec §2): two purpose-built modes around AOSP Catch #1 —
// RenderEffect.createRuntimeShaderEffect snapshots RuntimeShader uniforms IMMUTABLY, so:
//
//   Direct Draw Mode (WeftShaderDrawNode): one pre-allocated android.graphics.Paint holding
//   the compiled RuntimeShader, mutated in place inside Choreographer.doFrame — strictly
//   0 B/frame even on active 120 Hz frames (no RenderEffect wrapper involved).
//
//   RenderEffect Mode (WeftShaderEffectNode): LayoutModifierNode + an explicit GraphicsLayer
//   (requireGraphicsContext().createGraphicsLayer() + placeable.placeWithLayer(0, 0, layer))
//   with a cursor-indexed UniformDirtyTracker. Idle/unchanged frames emit 0
//   buildRuntimeRenderEffect() calls and 0 invalidateLayer() calls; only epsilon-dirty
//   frames rebuild the ~48 B short-lived wrapper.
//
// API ISOLATION (AOSP Catch #4): these nodes never mention android.graphics.RuntimeShader
// or android.graphics.RenderEffect in any field or signature — all platform dispatch is
// delegated to WeftShaderBackend (Agsl33Backend / Blur31Backend / NoOpCompatBackend).
//
// ZERO-SNAPSHOT RULE: no Compose Snapshot state reads/writes in doFrame or the draw phase;
// geometry is captured into plain fields during measure/draw.

package dev.weft.compose.shader

import android.graphics.Canvas
import android.graphics.Paint
import android.view.Choreographer
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.Constraints
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.placeWithLayer
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.invalidateLayer
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.node.requireLayoutDirection
import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader
import dev.weft.compose.pacer.WeftClaimSource
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * RenderEffect Mode — `Modifier.weftShaderEffect` (Liquid Glass, refraction, blur).
 *
 * Owns an explicit [GraphicsLayer] placed around the child subtree
 * (`placeable.placeWithLayer(0, 0, layer)`) and drives it from [Choreographer]:
 * steady-state frames (no new slot, or uniforms within epsilon) emit 0
 * `createRuntimeShaderEffect` calls and 0 [invalidateLayer] calls.
 */
internal class WeftShaderEffectNode(
    private var reader: WeftSlotReader,
    private var agslSource: String,
    private var inputShaderName: String,
    private var enabled: Boolean,
    private val uniformEpsilon: Float,
    private var freshnessRing: FreshnessRing?,
    internal var onBlurFallback: (WeftBlurFallbackScope.() -> Unit)?,
    internal var onUniforms: WeftShaderEffectScope.() -> Unit,
) : Modifier.Node(), LayoutModifierNode, Choreographer.FrameCallback, WeftClaimSource {

    override val shouldAutoInvalidate: Boolean get() = false

    private var backend: WeftShaderBackend? = null
    private var scope: WeftUniformScopeImpl = WeftUniformScopeImpl(NoOpCompatBackend, uniformEpsilon)
    private val blurScope = WeftBlurFallbackScopeImpl()
    private var layer: GraphicsLayer? = null
    private var choreographer: Choreographer? = null
    private var activeSlot: Int = -1
    private var claimCount: Long = 0L
    private var lastClaimNanos: Long = 0L
    private var lastEffect: ComposeRenderEffect? = null

    override val claimEpoch: Long get() = claimCount
    override val lastClaimFrameNanos: Long get() = lastClaimNanos

    private val outlinePath: Path = Path()

    fun updateParams(
        newReader: WeftSlotReader,
        newAgslSource: String,
        newInputShaderName: String,
        newEnabled: Boolean,
        newFreshnessRing: FreshnessRing?,
        newOnBlurFallback: (WeftBlurFallbackScope.() -> Unit)?,
        newOnUniforms: WeftShaderEffectScope.() -> Unit,
    ) {
        if (reader !== newReader && activeSlot >= 0) {
            reader.releaseSlot(activeSlot)
            activeSlot = -1
        }
        reader = newReader
        freshnessRing = newFreshnessRing
        onBlurFallback = newOnBlurFallback
        onUniforms = newOnUniforms
        if (inputShaderName != newInputShaderName) {
            inputShaderName = newInputShaderName
            scope.forceNextDirty() // rebuild the wrapper with the new sampling input name
        }
        if (!newEnabled) releaseActiveSlot()
        enabled = newEnabled
        if (agslSource != newAgslSource) {
            agslSource = newAgslSource
            compile()
        }
    }

    override fun onAttach() {
        layer = requireGraphicsContext().createGraphicsLayer()
        compile()
        choreographer = Choreographer.getInstance().also { it.postFrameCallback(this) }
    }

    override fun onDetach() {
        choreographer?.removeFrameCallback(this)
        choreographer = null
        releaseActiveSlot()
        lastEffect = null
        layer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        layer = null
    }

    private fun compile() {
        backend = WeftShaderBackendFactory.create(agslSource)
        scope = WeftUniformScopeImpl(backend!!, uniformEpsilon)
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = -1
            reader.releaseSlot(slot)
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        scope.updateGeometry(placeable.width.toFloat(), placeable.height.toFloat(), density)
        return layout(placeable.width, placeable.height) {
            val l = layer
            if (l != null) placeable.placeWithLayer(0, 0, l) else placeable.place(0, 0)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isAttached) return
        choreographer?.postFrameCallback(this)

        val b = backend
        // API < 31 NoOp: never class-loads Agsl33Backend/Blur31Backend, never claims.
        if (!enabled || b == null || (!b.supportsAgsl && !b.supportsBlurFallback)) return
        // Blur-only backend without a fallback lambda: nothing to render — skip claiming.
        if (!b.supportsAgsl && onBlurFallback == null) return

        val claimStart = System.nanoTime()
        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot < 0) return // No new frame: 0 B, 0 GPU work, no invalidateLayer().

        activeSlot = nextSlot
        claimCount++
        lastClaimNanos = frameTimeNanos
        val prodTs = reader.slotProdTimestampNs(nextSlot)
        freshnessRing?.record(frameTimeNanos, prodTs, claimStart)

        val l = layer ?: return
        if (b.supportsAgsl) {
            scope.beginPass(
                nextSlot,
                reader.floatView(nextSlot),
                reader.intView(nextSlot),
                frameTimeNanos,
                prodTs,
            )
            scope.onUniforms()
            val dirty = scope.endPass()
            if (dirty) {
                // AOSP Catch #1: only epsilon-dirty frames rebuild the immutable snapshot.
                l.renderEffect = b.buildRuntimeRenderEffect(inputShaderName)
            }
            if (dirty || scope.layerPropsDirty) {
                applyLayerProps(l)
                invalidateLayer()
            }
        } else {
            val fallback = onBlurFallback ?: return
            blurScope.beginPass(
                reader.floatView(nextSlot),
                reader.intView(nextSlot),
                scope.widthPx,
                scope.heightPx,
                scope.density,
            )
            blurScope.fallback()
            val nextEffect = b.resolveBlurEffect(blurScope.blurRadiusPx)
            if (nextEffect !== lastEffect || blurScope.propsDirty) {
                l.renderEffect = nextEffect
                lastEffect = nextEffect
                applyBlurLayerProps(l)
                invalidateLayer()
            }
        }
    }

    private fun applyLayerProps(l: GraphicsLayer) {
        l.alpha = scope.alpha
        l.clip = scope.clip
        applyOutline(l, scope.shape)
    }

    private fun applyBlurLayerProps(l: GraphicsLayer) {
        l.alpha = blurScope.alpha
        l.clip = blurScope.clip
        applyOutline(l, blurScope.shape)
    }

    private fun applyOutline(l: GraphicsLayer, shape: Shape) {
        val w = scope.widthPx
        val h = scope.heightPx
        if (w <= 0f || h <= 0f) return
        val outline = shape.createOutline(Size(w, h), requireLayoutDirection(), requireDensity())
        outlinePath.reset()
        outlinePath.addOutline(outline)
        l.setPathOutline(outlinePath)
    }
}

/**
 * Direct Draw Mode — `Modifier.weftShaderDraw` (visualizer, mesh backdrop, ambient glow).
 *
 * Holds one pre-allocated [Paint] whose shader is the compiled RuntimeShader (bound once
 * in [onAttach]) and mutates it in place inside [doFrame] — strictly 0 B/frame at 120 Hz.
 * Only claims trigger [invalidateDraw].
 */
internal class WeftShaderDrawNode(
    private var reader: WeftSlotReader,
    private var agslSource: String,
    private var enabled: Boolean,
    private var freshnessRing: FreshnessRing?,
    internal var onFallbackDraw: ((Canvas, FloatBuffer, IntBuffer, Float, Float) -> Unit)?,
    internal var onUniforms: WeftUniformScope.() -> Unit,
) : Modifier.Node(), DrawModifierNode, Choreographer.FrameCallback, WeftClaimSource {

    override val shouldAutoInvalidate: Boolean get() = false

    /** Allocated exactly once at node creation (spec: never re-allocated per frame). */
    private val paint: Paint = Paint()

    private var backend: WeftShaderBackend? = null
    private var scope: WeftUniformScopeImpl = WeftUniformScopeImpl(NoOpCompatBackend)
    private var paintBound: Boolean = false
    private var choreographer: Choreographer? = null
    private var activeSlot: Int = -1
    private var claimCount: Long = 0L
    private var lastClaimNanos: Long = 0L

    override val claimEpoch: Long get() = claimCount
    override val lastClaimFrameNanos: Long get() = lastClaimNanos

    fun updateParams(
        newReader: WeftSlotReader,
        newAgslSource: String,
        newEnabled: Boolean,
        newFreshnessRing: FreshnessRing?,
        newOnFallbackDraw: ((Canvas, FloatBuffer, IntBuffer, Float, Float) -> Unit)?,
        newOnUniforms: WeftUniformScope.() -> Unit,
    ) {
        if (reader !== newReader && activeSlot >= 0) {
            reader.releaseSlot(activeSlot)
            activeSlot = -1
        }
        reader = newReader
        freshnessRing = newFreshnessRing
        onFallbackDraw = newOnFallbackDraw
        onUniforms = newOnUniforms
        if (!newEnabled) releaseActiveSlot()
        enabled = newEnabled
        if (agslSource != newAgslSource) {
            agslSource = newAgslSource
            compile()
        }
    }

    override fun onAttach() {
        compile()
        choreographer = Choreographer.getInstance().also { it.postFrameCallback(this) }
    }

    override fun onDetach() {
        choreographer?.removeFrameCallback(this)
        choreographer = null
        releaseActiveSlot()
    }

    private fun compile() {
        val b = WeftShaderBackendFactory.create(agslSource)
        backend = b
        scope = WeftUniformScopeImpl(b)
        paintBound = b.bindToPaint(paint)
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = -1
            reader.releaseSlot(slot)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isAttached) return
        choreographer?.postFrameCallback(this)
        if (!enabled) return

        val claimStart = System.nanoTime()
        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot < 0) return // No new frame: 0 work, 0 invalidateDraw().

        activeSlot = nextSlot
        claimCount++
        lastClaimNanos = frameTimeNanos
        val prodTs = reader.slotProdTimestampNs(nextSlot)
        freshnessRing?.record(frameTimeNanos, prodTs, claimStart)

        // Mutates the RuntimeShader held by [paint] in place (0 B/frame).
        scope.beginPass(
            nextSlot,
            reader.floatView(nextSlot),
            reader.intView(nextSlot),
            frameTimeNanos,
            prodTs,
        )
        scope.onUniforms()
        scope.endPass()
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        // Capture geometry for the next doFrame uniform pass (plain field, no Snapshot state).
        scope.updateGeometry(size.width, size.height, density)

        val slot = activeSlot
        if (slot >= 0 && paintBound) {
            // Strictly 0 B/frame: no ShaderBrush wrapper, no offscreen FBO. The shader
            // rect replaces content drawing (procedural / data-texture surface mode).
            drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
        } else {
            val fallback = onFallbackDraw
            if (slot >= 0 && fallback != null) {
                // API < 33 safe fallback (2D Canvas legacy path).
                fallback(
                    drawContext.canvas.nativeCanvas,
                    reader.floatView(slot),
                    reader.intView(slot),
                    size.width,
                    size.height,
                )
            } else {
                drawContent()
            }
        }
    }
}

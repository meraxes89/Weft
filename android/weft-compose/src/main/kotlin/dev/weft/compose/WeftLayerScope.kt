package dev.weft.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.layer.CompositingStrategy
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
 * View methods return pre-mapped buffers only; callers use absolute indexed
 * reads so `position`/`limit` are never mutated across shared readers.
 */
internal interface WeftSlotSource {
    fun claimNext(prevSlot: Int): Int
    fun releaseSlot(slot: Int)
    fun slotProdTimestampNs(slot: Int): Long
    fun floatView(slot: Int): FloatBuffer
    fun intView(slot: Int): IntBuffer

    /**
     * Pre-mapped native-order byte view of the slot's payload (Workstream 4:
     * `WeftPlayheadLayout`'s 32-byte binary struct is read from this view with
     * absolute indexed gets — no position/limit mutation, 0 B/frame).
     */
    fun byteView(slot: Int): ByteBuffer

    /**
     * Debug-only single-consumer exclusivity guard for standalone
     * `Modifier.weftLayer(reader)`. Attaching a raw [WeftSlotReader] to two
     * standalone nodes pins/unpins the same hazard slot from two drivers and
     * tears frames; this returns false for the second attach. The hub
     * implementation short-circuits to true (one claim for N siblings).
     */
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
    override fun byteView(slot: Int): ByteBuffer = reader.byteView(slot)

    /**
     * `claimNext` on [WeftSlotReader] does not itself detect re-entrant
     * consumers, so exclusivity is tracked by reader identity in a JVM-weak
     * side registry (never touched from the frame hot path).
     */
    override fun acquireExclusiveConsumer(): Boolean = exclusiveConsumers.retain(reader)
    override fun releaseExclusiveConsumer() {
        exclusiveConsumers.release(reader)
    }

    private companion object {
        // Weak keys: a collected reader implicitly releases its lease; no
        // pin on reader lifetime from this registry.
        val exclusiveConsumers = WeakIdentityRegistry()
    }
}

/** JVM-side single-consumer lease registry keyed by weak reader identity. */
internal class WeakIdentityRegistry {
    private val held = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, Any>()
    )

    /** Returns false when [key] is already leased to another caller. */
    fun retain(key: Any): Boolean = synchronized(held) {
        if (held.containsKey(key)) {
            held.remove(key)
            return false
        }
        held[key] = LEASE
        return true
    }

    fun release(key: Any) = synchronized(held) {
        held.remove(key)
    }

    fun isHeld(key: Any): Boolean = synchronized(held) {
        held.containsKey(key)
    }

    private companion object {
        val LEASE = Any()
    }
}

/**
 * Legacy [WeftHeddle] adapter: exposes the Triad (3-buffer, SPSC) channel
 * through [WeftSlotSource] so the deprecated `Modifier.weftGraphicsLayer`
 * gets a real Choreographer-driven engine instead of the frozen static
 * `Modifier.graphicsLayer` wrapper.
 *
 * Triad is SPSC with an implicit reader-held slot, so:
 *  - `claimNext` maps Triad's "never fails" claim onto Weft's freshness
 *    convention: only a *new* sequence number reports a slot (avoids
 *    re-invalidating on every VSYNC when the producer is idle).
 *  - `releaseSlot` is a no-op (matching [dev.weft.WeftTriadSlotChannel]).
 */
internal class WeftHeddleSlotSource(
    private val heddle: WeftHeddle,
) : WeftSlotSource {

    private var lastSeq: Int = -1

    override fun claimNext(prevSlot: Int): Int {
        val weft = heddle.weft
        weft.claim()
        val seq = weft.rSeq()
        return if (seq != lastSeq) {
            lastSeq = seq
            0
        } else {
            SLOT_NONE
        }
    }

    override fun releaseSlot(slot: Int) {
        // Triad SPSC holds one slot implicitly via r_work; no explicit unpin.
    }

    override fun slotProdTimestampNs(slot: Int): Long =
        // Triad has no per-slot producer timestamp; age falls back to 0 and
        // callers extrapolate from frameTimeNanos alone.
        0L

    override fun floatView(slot: Int): FloatBuffer {
        val buf = heddle.weft.rLiveBuf()
        return buf.asFloatBuffer()
    }

    override fun intView(slot: Int): IntBuffer {
        val buf = heddle.weft.rLiveBuf()
        return buf.asIntBuffer()
    }

    override fun byteView(slot: Int): ByteBuffer {
        // Triad exposes a single reader-held live buffer; the playhead layout's
        // 32-byte struct reads it with absolute indexed gets.
        return heddle.weft.rLiveBuf()
    }
}

/**
 * Node-owned, mutable, zero-allocation [WeftLayerScope] that forwards property
 * mutations directly into an explicit [GraphicsLayer] (`RenderNode`), skipping
 * redundant JNI calls and caching `Shape -> Outline` conversions across frames.
 *
 * One instance lives for the whole [WeftLayerNode] lifetime; [prepareFrame]
 * overwrites its primitive fields in place so `block(scope)` runs against
 * fresh data with 0 heap allocations and 0 Long/Float boxing.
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
        get() = layer?.cameraDistance ?: DefaultCameraDistance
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
            target.setRectOutline(Offset.Zero, Size(widthPx, heightPx))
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
        val DefaultCameraDistance = 8.0f
    }
}

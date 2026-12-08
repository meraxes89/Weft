// WeftUniformScopeImpl.kt — Flat-array cursor dirty tracker (0 B/frame)
//
// WHY EXISTS (StreamifyWeft spec §2.5, AOSP Catch #1): RenderEffect.createRuntimeShaderEffect
// snapshots RuntimeShader's uniform buffer IMMUTABLY at wrap time, and both Compose and
// HWUI skip identical RenderEffect references. So the node must rebuild the wrapper ONLY
// when at least one uniform moved beyond epsilon (or a bound texture's frameStamp advanced).
// This tracker keeps uniform history in flat primitive arrays (FloatArray/IntArray/
// LongArray) indexed by a per-frame setter cursor — O(1) compares, zero allocation,
// no HashMap<String, Float>, no vararg boxing. Arrays expand once at frame-0 warmup only
// if a shader binds more than the default capacity.

package dev.weft.compose.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import dev.weft.compose.texture.WeftBitmapTexture
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.abs

/**
 * Tracks uniform deltas in flat primitive arrays with O(1) cursor indexing (0 B/frame).
 * Automatically expands arrays only once during frame-0 warmup if a shader binds
 * more than the default capacity.
 */
internal class WeftUniformScopeImpl(
    private val backend: WeftShaderBackend,
    private val epsilon: Float = 1e-4f,
) : WeftShaderEffectScope {

    private var floatCache = FloatArray(64)
    private var intCache = IntArray(16)
    private var texStampCache = LongArray(8) { Long.MIN_VALUE }

    private var floatCursor = 0
    private var intCursor = 0
    private var texCursor = 0
    private var lastFloatCount = -1
    private var lastIntCount = -1
    private var lastTexCount = -1

    internal var uniformsDirty: Boolean = true
        private set
    internal var layerPropsDirty: Boolean = false
        private set

    override var floats: FloatBuffer = EMPTY_FLOAT
        private set
    override var ints: IntBuffer = EMPTY_INT
        private set
    override var slotIndex: Int = -1
        private set
    override var frameTimeNanos: Long = 0L
        private set
    override var prodTimestampNs: Long = 0L
        private set
    override var ageSeconds: Float = 0f
        private set
    override var widthPx: Float = 0f
        private set
    override var heightPx: Float = 0f
        private set
    override var density: Float = 1f
        private set

    private var _alpha: Float = 1f
    private var _clip: Boolean = false
    private var _shape: Shape = RectangleShape

    override var alpha: Float
        get() = _alpha
        set(value) {
            if (abs(value - _alpha) > epsilon) {
                _alpha = value
                layerPropsDirty = true
            }
        }

    override var clip: Boolean
        get() = _clip
        set(value) {
            if (value != _clip) {
                _clip = value
                layerPropsDirty = true
            }
        }

    override var shape: Shape
        get() = _shape
        set(value) {
            if (value !== _shape) {
                _shape = value
                layerPropsDirty = true
            }
        }

    fun updateGeometry(w: Float, h: Float, d: Float) {
        if (w != widthPx || h != heightPx || d != density) {
            widthPx = w
            heightPx = h
            density = d
            forceNextDirty()
        }
    }

    fun forceNextDirty() {
        lastFloatCount = -1 // Forces full uniform push & RenderEffect rebuild on next pass
    }

    fun beginPass(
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
        ageSeconds = delta * 1e-9f

        floatCursor = 0
        intCursor = 0
        texCursor = 0
        uniformsDirty = (lastFloatCount < 0)
        layerPropsDirty = false
    }

    fun endPass(): Boolean {
        if (floatCursor != lastFloatCount || intCursor != lastIntCount || texCursor != lastTexCount) {
            uniformsDirty = true
            lastFloatCount = floatCursor
            lastIntCount = intCursor
            lastTexCount = texCursor
        }
        return uniformsDirty
    }

    override fun markDirty() {
        uniformsDirty = true
    }

    private fun checkFloat(v: Float): Boolean {
        val i = floatCursor++
        if (i >= floatCache.size) floatCache = floatCache.copyOf(floatCache.size * 2)
        val changed = (lastFloatCount < 0) || abs(v - floatCache[i]) > epsilon
        if (changed) {
            floatCache[i] = v
            uniformsDirty = true
        }
        return changed
    }

    private fun checkInt(v: Int): Boolean {
        val i = intCursor++
        if (i >= intCache.size) intCache = intCache.copyOf(intCache.size * 2)
        val changed = (lastIntCount < 0) || (v != intCache[i])
        if (changed) {
            intCache[i] = v
            uniformsDirty = true
        }
        return changed
    }

    private fun checkTexStamp(stamp: Long): Boolean {
        val i = texCursor++
        if (i >= texStampCache.size) {
            val oldSize = texStampCache.size
            texStampCache = texStampCache.copyOf(oldSize * 2)
            for (k in oldSize until texStampCache.size) texStampCache[k] = Long.MIN_VALUE
        }
        val changed = (lastTexCount < 0) || (stamp != texStampCache[i])
        if (changed) {
            texStampCache[i] = stamp
            uniformsDirty = true
        }
        return changed
    }

    override fun setFloat(name: String, v0: Float) {
        if (checkFloat(v0)) backend.setFloat1(name, v0)
    }

    override fun setFloat(name: String, v0: Float, v1: Float) {
        val c0 = checkFloat(v0)
        val c1 = checkFloat(v1)
        if (c0 || c1) backend.setFloat2(name, v0, v1)
    }

    override fun setFloat(name: String, v0: Float, v1: Float, v2: Float) {
        val c0 = checkFloat(v0)
        val c1 = checkFloat(v1)
        val c2 = checkFloat(v2)
        if (c0 || c1 || c2) backend.setFloat3(name, v0, v1, v2)
    }

    override fun setFloat(name: String, v0: Float, v1: Float, v2: Float, v3: Float) {
        val c0 = checkFloat(v0)
        val c1 = checkFloat(v1)
        val c2 = checkFloat(v2)
        val c3 = checkFloat(v3)
        if (c0 || c1 || c2 || c3) backend.setFloat4(name, v0, v1, v2, v3)
    }

    override fun setInt(name: String, v0: Int) {
        if (checkInt(v0)) backend.setInt1(name, v0)
    }

    override fun setInt(name: String, v0: Int, v1: Int) {
        val c0 = checkInt(v0)
        val c1 = checkInt(v1)
        if (c0 || c1) backend.setInt2(name, v0, v1)
    }

    override fun setColor(name: String, color: Color) {
        val argb = color.toArgb()
        if (checkInt(argb)) backend.setColorArgb(name, argb)
    }

    override fun setInputBuffer(name: String, texture: WeftBitmapTexture) {
        if (checkTexStamp(texture.frameStamp)) backend.setInputBuffer(name, texture)
    }

    override fun setInputShader(name: String, texture: WeftBitmapTexture) {
        if (checkTexStamp(texture.frameStamp)) backend.setInputShader(name, texture)
    }

    private companion object {
        val EMPTY_BYTES: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        val EMPTY_FLOAT: FloatBuffer = EMPTY_BYTES.asFloatBuffer()
        val EMPTY_INT: IntBuffer = EMPTY_BYTES.asIntBuffer()
    }
}

/**
 * Fallback receiver handed to `onBlurFallback` on API 31-32 (Blur31Backend path).
 * Tracks blur radius / alpha / clip / shape with plain dirty flags (non-hot path).
 */
internal class WeftBlurFallbackScopeImpl : WeftBlurFallbackScope {

    override var floats: FloatBuffer = ByteBuffer.allocateDirect(4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        private set
    override var ints: IntBuffer = ByteBuffer.allocateDirect(4)
        .order(ByteOrder.nativeOrder())
        .asIntBuffer()
        private set
    override var widthPx: Float = 0f
        private set
    override var heightPx: Float = 0f
        private set
    override var density: Float = 1f
        private set

    private var _blurRadiusPx: Float = 0f
    private var _alpha: Float = 1f
    private var _clip: Boolean = false
    private var _shape: Shape = RectangleShape

    internal var propsDirty: Boolean = true
        private set

    override var blurRadiusPx: Float
        get() = _blurRadiusPx
        set(value) {
            if (value != _blurRadiusPx) {
                _blurRadiusPx = value
                propsDirty = true
            }
        }

    override var alpha: Float
        get() = _alpha
        set(value) {
            if (value != _alpha) {
                _alpha = value
                propsDirty = true
            }
        }

    override var clip: Boolean
        get() = _clip
        set(value) {
            if (value != _clip) {
                _clip = value
                propsDirty = true
            }
        }

    override var shape: Shape
        get() = _shape
        set(value) {
            if (value !== _shape) {
                _shape = value
                propsDirty = true
            }
        }

    fun beginPass(
        floatBuf: FloatBuffer,
        intBuf: IntBuffer,
        widthPx: Float,
        heightPx: Float,
        density: Float,
    ) {
        floats = floatBuf
        ints = intBuf
        this.widthPx = widthPx
        this.heightPx = heightPx
        this.density = density
        propsDirty = false
    }
}

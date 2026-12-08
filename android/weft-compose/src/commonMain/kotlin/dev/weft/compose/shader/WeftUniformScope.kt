// WeftUniformScope.kt — Public zero-allocation uniform binding receivers
//
// WHY EXISTS (StreamifyWeft spec §2.3, AOSP Catch #4): these public interfaces must have
// ZERO API 31/33 Android framework types (`RuntimeShader`, `RenderEffect`) in any field
// or signature so call sites remain 100% ART-verification safe down to API 26. All
// platform dispatch lives behind the internal WeftShaderBackend implementations.
//
// ZERO-ALLOC RULES: explicit 1/2/3/4-argument primitive setters (never `vararg FloatArray`
// boxing, never HashMap<String, Float>). Because shader call sites invoke setters in a
// fixed order per frame, the backing UniformDirtyTracker compares against cursor-indexed
// flat arrays in O(1).

package dev.weft.compose.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import dev.weft.WeftFloatView
import dev.weft.WeftIntView
import dev.weft.compose.texture.WeftBitmapTexture

/**
 * Zero-allocation uniform binding receiver passed to `Modifier.weftShaderEffect` and
 * `Modifier.weftShaderDraw`.
 *
 * Exposes ZERO API 31/33 Android framework types (`RuntimeShader`, `RenderEffect`) in its
 * signatures so call sites remain 100% ART-verification safe down to API 26.
 */
public interface WeftUniformScope {
    // --- Slot Data Views (pre-mapped DirectByteBuffers; indexed reads only) ---
    public val floats: WeftFloatView
    public val ints: WeftIntView
    public val slotIndex: Int

    public fun floatAt(index: Int): Float = floats.get(index)
    public fun intAt(index: Int): Int = ints.get(index)

    // --- Unboxed Timing & Geometry ---
    public val frameTimeNanos: Long
    public val prodTimestampNs: Long
    public val ageSeconds: Float
    public val widthPx: Float
    public val heightPx: Float
    public val density: Float

    // --- Zero-Alloc Scalar & Vector Uniform Setters (no vararg FloatArray!) ---
    public fun setFloat(name: String, v0: Float)
    public fun setFloat(name: String, v0: Float, v1: Float)
    public fun setFloat(name: String, v0: Float, v1: Float, v2: Float)
    public fun setFloat(name: String, v0: Float, v1: Float, v2: Float, v3: Float)

    public fun setInt(name: String, v0: Int)
    public fun setInt(name: String, v0: Int, v1: Int)
    public fun setColor(name: String, color: Color)

    /**
     * Binds a [WeftBitmapTexture] as a RAW non-color data buffer
     * (`RuntimeShader.setInputBuffer` on API 33+, bypassing sRGB gamma and alpha
     * premultiplication).
     */
    public fun setInputBuffer(name: String, texture: WeftBitmapTexture)

    /**
     * Binds a [WeftBitmapTexture] as a color-managed image shader
     * (`RuntimeShader.setInputShader`).
     */
    public fun setInputShader(name: String, texture: WeftBitmapTexture)

    /** Forces a RenderEffect re-wrap on this frame regardless of epsilon diff. */
    public fun markDirty()
}

/**
 * Extended receiver for `Modifier.weftShaderEffect` allowing layer clipping/alpha
 * alongside AGSL.
 */
public interface WeftShaderEffectScope : WeftUniformScope {
    public var alpha: Float
    public var clip: Boolean
    public var shape: Shape
}

/**
 * Extended receiver for the API 31-32 fallback blur configuration in
 * `Modifier.weftShaderEffect`.
 */
public interface WeftBlurFallbackScope {
    public val floats: WeftFloatView
    public val ints: WeftIntView
    public val widthPx: Float
    public val heightPx: Float
    public val density: Float

    public fun floatAt(index: Int): Float = floats.get(index)
    public fun intAt(index: Int): Int = ints.get(index)

    /** Desired Gaussian blur radius in pixels (quantized to 0.5 px buckets; `< 0.5f` -> no blur). */
    public var blurRadiusPx: Float
    public var alpha: Float
    public var clip: Boolean
    public var shape: Shape
}

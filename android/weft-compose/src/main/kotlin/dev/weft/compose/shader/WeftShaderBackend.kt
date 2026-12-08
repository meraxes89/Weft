// WeftShaderBackend.kt — Strictly isolated platform backends (AOSP Catch #4)
//
// WHY EXISTS: Any class with a field, signature, or direct bytecode reference to
// android.graphics.RuntimeShader (API 33) or android.graphics.RenderEffect (API 31)
// triggers ART soft-verification failures or NoClassDefFoundError on older devices —
// even behind `if (Build.VERSION.SDK_INT >= 33)`. WeftShaderEffectNode, WeftShaderDrawNode,
// and the public WeftUniformScope therefore NEVER mention those types; all platform calls
// live here, behind WeftShaderBackend, and are only class-loaded at or above their
// @RequiresApi level via WeftShaderBackendFactory SDK dispatch.

package dev.weft.compose.shader

import android.graphics.Paint
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.util.SparseArray
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import dev.weft.compose.texture.WeftBitmapTexture

internal interface WeftShaderBackend {
    val supportsAgsl: Boolean
    val supportsBlurFallback: Boolean

    fun setFloat1(name: String, v0: Float) {}
    fun setFloat2(name: String, v0: Float, v1: Float) {}
    fun setFloat3(name: String, v0: Float, v1: Float, v2: Float) {}
    fun setFloat4(name: String, v0: Float, v1: Float, v2: Float, v3: Float) {}
    fun setInt1(name: String, v0: Int) {}
    fun setInt2(name: String, v0: Int, v1: Int) {}
    fun setColorArgb(name: String, argb: Int) {}
    fun setInputBuffer(name: String, texture: WeftBitmapTexture) {}
    fun setInputShader(name: String, texture: WeftBitmapTexture) {}

    /** Builds a fresh Compose RenderEffect snapshot (called ONLY when the dirty tracker is dirty). */
    fun buildRuntimeRenderEffect(inputShaderName: String): ComposeRenderEffect? = null

    /** Binds the compiled shader once to a reusable Paint for DrawModifierNode mode. */
    fun bindToPaint(paint: Paint): Boolean = false

    /** API 31-32 quantized blur fallback (0 B/frame after warmup). */
    fun resolveBlurEffect(radiusPx: Float): ComposeRenderEffect? = null
}

internal object WeftShaderBackendFactory {
    fun create(agslSource: String): WeftShaderBackend = createForSdk(Build.VERSION.SDK_INT, agslSource)

    /** SDK-explicit dispatch seam (unit-testable without an attached node). */
    fun createForSdk(sdkInt: Int, agslSource: String): WeftShaderBackend = when {
        sdkInt >= Build.VERSION_CODES.TIRAMISU -> Agsl33Backend(agslSource)
        sdkInt >= Build.VERSION_CODES.S -> Blur31Backend
        else -> NoOpCompatBackend
    }
}

/**
 * STRICT ISOLATION: only class in weft-compose referencing android.graphics.RuntimeShader.
 * Never class-loaded below API 33.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class Agsl33Backend(agslSource: String) : WeftShaderBackend {
    override val supportsAgsl: Boolean = true
    override val supportsBlurFallback: Boolean = false

    // Compiled once per node/holder lifetime; never recompiled on uniform updates.
    private val shader: RuntimeShader = RuntimeShader(agslSource)

    override fun setFloat1(name: String, v0: Float) = shader.setFloatUniform(name, v0)
    override fun setFloat2(name: String, v0: Float, v1: Float) = shader.setFloatUniform(name, v0, v1)
    override fun setFloat3(name: String, v0: Float, v1: Float, v2: Float) =
        shader.setFloatUniform(name, v0, v1, v2)
    override fun setFloat4(name: String, v0: Float, v1: Float, v2: Float, v3: Float) =
        shader.setFloatUniform(name, v0, v1, v2, v3)

    override fun setInt1(name: String, v0: Int) = shader.setIntUniform(name, v0)
    override fun setInt2(name: String, v0: Int, v1: Int) = shader.setIntUniform(name, v0, v1)
    override fun setColorArgb(name: String, argb: Int) = shader.setColorUniform(name, argb)

    override fun setInputBuffer(name: String, texture: WeftBitmapTexture) {
        shader.setInputBuffer(name, texture.bitmapShader)
    }

    override fun setInputShader(name: String, texture: WeftBitmapTexture) {
        shader.setInputShader(name, texture.bitmapShader)
    }

    override fun buildRuntimeRenderEffect(inputShaderName: String): ComposeRenderEffect {
        // AOSP CATCH #1: createRuntimeShaderEffect snapshots the current uniform byte
        // buffer + child shader pointers into an immutable SkImageFilter at call time.
        // Mutating RuntimeShader afterwards NEVER propagates — so this wrapper is built
        // only when UniformDirtyTracker confirms a delta > epsilon or a texture stamp bump.
        return AndroidRenderEffect
            .createRuntimeShaderEffect(shader, inputShaderName)
            .asComposeRenderEffect()
    }

    override fun bindToPaint(paint: Paint): Boolean {
        paint.shader = shader
        return true
    }
}

/**
 * STRICT ISOLATION: API 31-32 hardware blur path. Never class-loaded below API 31.
 *
 * Self-contained quantized blur cache (Workstream 2 must not depend on the unmerged
 * Workstream 1 WeftBlurCache): radii quantize into 0.5 px buckets and each bucket's
 * Compose RenderEffect is created at most once, so steady-state lookups allocate 0 B.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal object Blur31Backend : WeftShaderBackend {
    override val supportsAgsl: Boolean = false
    override val supportsBlurFallback: Boolean = true

    private const val STEP_PX = 0.5f
    private const val MAX_RADIUS_PX = 128f
    private const val MAX_BUCKETS = 256 // 128f / 0.5f, precomputed (const requires literals)

    private val cache = SparseArray<ComposeRenderEffect>(MAX_BUCKETS)

    override fun resolveBlurEffect(radiusPx: Float): ComposeRenderEffect? {
        if (radiusPx < STEP_PX) return null // sub-0.5 px -> no blur at all
        val bucket = (radiusPx / STEP_PX + 0.5f).toInt().coerceAtMost(MAX_BUCKETS)
        val cached = cache.get(bucket)
        if (cached != null) return cached
        val radius = bucket * STEP_PX
        val effect = AndroidRenderEffect
            .createBlurEffect(radius, radius, android.graphics.Shader.TileMode.CLAMP)
            .asComposeRenderEffect()
        cache.put(bucket, effect)
        return effect
    }
}

/** Zero-cost fallback for API 26-30: no AGSL, no RenderEffect — safe no-op. */
internal object NoOpCompatBackend : WeftShaderBackend {
    override val supportsAgsl: Boolean = false
    override val supportsBlurFallback: Boolean = false
}

package dev.weft.compose.shader

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.util.SparseArray
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Paint as ComposePaint
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import dev.weft.compose.texture.WeftBitmapTexture

internal actual object WeftShaderBackendFactory {
    actual fun create(agslSource: String, skslSource: String): WeftShaderBackend =
        createForSdk(Build.VERSION.SDK_INT, agslSource)

    /** SDK-explicit dispatch seam (unit-testable without an attached node). */
    fun createForSdk(sdkInt: Int, agslSource: String): WeftShaderBackend = when {
        sdkInt >= Build.VERSION_CODES.TIRAMISU -> Agsl33Backend(agslSource)
        sdkInt >= Build.VERSION_CODES.S -> Blur31Backend
        else -> NoOpCompatBackend
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class Agsl33Backend(agslSource: String) : WeftShaderBackend {
    override val supportsAgsl: Boolean = true
    override val supportsBlurFallback: Boolean = false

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
        return AndroidRenderEffect
            .createRuntimeShaderEffect(shader, inputShaderName)
            .asComposeRenderEffect()
    }

    override fun bindToPaint(paint: ComposePaint): Boolean {
        paint.asFrameworkPaint().shader = shader
        return true
    }
}

@RequiresApi(Build.VERSION_CODES.S)
internal object Blur31Backend : WeftShaderBackend {
    override val supportsAgsl: Boolean = false
    override val supportsBlurFallback: Boolean = true

    private const val STEP_PX = 0.5f
    private const val MAX_BUCKETS = 256

    private val cache = SparseArray<ComposeRenderEffect>(MAX_BUCKETS)

    override fun resolveBlurEffect(radiusPx: Float): ComposeRenderEffect? {
        if (radiusPx < STEP_PX) return null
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

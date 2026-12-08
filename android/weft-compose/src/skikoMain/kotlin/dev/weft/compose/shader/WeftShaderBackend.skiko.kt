package dev.weft.compose.shader

import androidx.compose.ui.graphics.Paint as ComposePaint
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import dev.weft.compose.texture.WeftBitmapTexture
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder

internal actual object WeftShaderBackendFactory {
    actual fun create(agslSource: String, skslSource: String): WeftShaderBackend =
        SkikoShaderBackend(skslSource)
}

internal class SkikoShaderBackend(skslSource: String) : WeftShaderBackend {
    override val supportsAgsl: Boolean = true
    override val supportsBlurFallback: Boolean = false

    private val effect: RuntimeEffect = RuntimeEffect.makeForShader(skslSource)
    private val builder: RuntimeShaderBuilder = RuntimeShaderBuilder(effect)

    override fun setFloat1(name: String, v0: Float) = builder.uniform(name, v0)
    override fun setFloat2(name: String, v0: Float, v1: Float) = builder.uniform(name, v0, v1)
    override fun setFloat3(name: String, v0: Float, v1: Float, v2: Float) =
        builder.uniform(name, v0, v1, v2)
    override fun setFloat4(name: String, v0: Float, v1: Float, v2: Float, v3: Float) =
        builder.uniform(name, v0, v1, v2, v3)

    override fun setInt1(name: String, v0: Int) = builder.uniform(name, v0)
    override fun setInt2(name: String, v0: Int, v1: Int) = builder.uniform(name, v0, v1)

    override fun setColorArgb(name: String, argb: Int) {
        val a = ((argb ushr 24) and 0xFF) / 255f
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        builder.uniform(name, r, g, b, a)
    }

    override fun setInputBuffer(name: String, texture: WeftBitmapTexture) {
        builder.child(name, texture.skiaShader)
    }

    override fun setInputShader(name: String, texture: WeftBitmapTexture) {
        builder.child(name, texture.skiaShader)
    }

    override fun buildRuntimeRenderEffect(inputShaderName: String): ComposeRenderEffect {
        return ImageFilter.makeRuntimeShader(
            runtimeShaderBuilder = builder,
            shaderName = inputShaderName,
            input = null,
        ).asComposeRenderEffect()
    }

    override fun bindToPaint(paint: ComposePaint): Boolean {
        paint.asFrameworkPaint().shader = builder.makeShader()
        return true
    }

    override fun refreshDrawPaint(paint: ComposePaint) {
        paint.asFrameworkPaint().shader = builder.makeShader()
    }
}

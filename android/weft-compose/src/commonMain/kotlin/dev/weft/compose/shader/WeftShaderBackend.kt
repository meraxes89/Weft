package dev.weft.compose.shader

import androidx.compose.ui.graphics.Paint as ComposePaint
import androidx.compose.ui.graphics.RenderEffect as ComposeRenderEffect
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

    /** Binds the compiled shader once to a reusable Compose Paint for DrawModifierNode mode. */
    fun bindToPaint(paint: ComposePaint): Boolean = false

    /** Refreshes Paint shader on platforms where RuntimeShaderBuilder emits a new Shader per frame (Skiko). */
    fun refreshDrawPaint(paint: ComposePaint) {}

    /** Quantized blur fallback (0 B/frame after warmup). */
    fun resolveBlurEffect(radiusPx: Float): ComposeRenderEffect? = null
}

internal expect object WeftShaderBackendFactory {
    fun create(agslSource: String, skslSource: String = agslSource): WeftShaderBackend
}

/** Zero-cost fallback when AGSL / RenderEffect is unavailable. */
internal object NoOpCompatBackend : WeftShaderBackend {
    override val supportsAgsl: Boolean = false
    override val supportsBlurFallback: Boolean = false
}

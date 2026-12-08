// WeftShaderModifiers.kt — Public AGSL modifier entry points (dual-mode)
//
// WHY EXISTS (StreamifyWeft spec §2.6): exposes the two purpose-built shader modes with
// ZERO API 31/33 framework types in any public signature (AOSP Catch #4):
//
//   Modifier.weftShaderEffect — RenderEffect mode sampling the child subtree
//     (Liquid Glass, refraction, blur). Steady-state frames emit 0 RenderEffect wraps.
//
//   Modifier.weftShaderDraw — Direct draw mode on a pre-allocated Paint
//     (visualizer, mesh backdrop, ambient glow). Strictly 0 B/frame at 120 Hz.
//
// Both drive from Choreographer (never recomposition), claim slots only when a new frame
// was published, and pair every claim with releaseSlot() on detach / reader swap /
// enabled = false.

package dev.weft.compose.shader

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import dev.weft.FreshnessRing
import dev.weft.WeftFloatView
import dev.weft.WeftIntView
import dev.weft.WeftSlotReader

/**
 * RenderEffect Mode: samples the child subtree as `"content"` (or [inputShaderName]) into
 * an AGSL shader wrapped by `RenderEffect.createRuntimeShaderEffect`, applied via an
 * explicit GraphicsLayer.
 *
 * Steady-state / idle frames emit 0 `createRuntimeShaderEffect` calls and 0
 * `invalidateLayer()` calls — only uniforms moving beyond [uniformEpsilon] (or a bound
 * texture's `frameStamp` advancing) rebuild the wrapper (~48 B short-lived).
 *
 * API routing: API 33+ AGSL; API 31-32 quantized hardware blur via [onBlurFallback];
 * API 26-30 safe no-op. Consumers never write `Agsl33Isolated` boilerplate.
 *
 * @param reader slot channel reader claimed once per Choreographer frame
 * @param agslSource AGSL shader source; must declare `uniform shader <inputShaderName>;`
 * @param inputShaderName the child-subtree sampling input uniform name
 * @param uniformEpsilon float dirty threshold (default `1e-4f`)
 * @param onBlurFallback API 31-32 blur configuration lambda (invoked per claimed frame)
 * @param onUniforms zero-allocation uniform binding lambda (invoked per claimed frame)
 */
public fun Modifier.weftShaderEffect(
    reader: WeftSlotReader,
    agslSource: String,
    inputShaderName: String = "content",
    enabled: Boolean = true,
    uniformEpsilon: Float = 1e-4f,
    freshnessRing: FreshnessRing? = null,
    onBlurFallback: (WeftBlurFallbackScope.() -> Unit)? = null,
    skslSource: String = agslSource,
    onUniforms: WeftShaderEffectScope.() -> Unit,
): Modifier = this then WeftShaderEffectElement(
    reader, agslSource, skslSource, inputShaderName, enabled, uniformEpsilon, freshnessRing,
    onBlurFallback, onUniforms,
)

/**
 * Direct Draw Mode: fills the modifier area with an AGSL shader held on a single
 * pre-allocated Paint, mutated in place — strictly 0 B/frame even on active 120 Hz frames.
 * The shader rect replaces content drawing (procedural / data-texture surface mode).
 *
 * API routing: API 33+ AGSL draw; API < 33 invokes [onFallbackDraw] on the legacy 2D
 * Canvas path (when provided), otherwise draws content unchanged.
 *
 * @param onFallbackDraw legacy 2D Canvas fallback receiving the claimed slot's float/int
 * views plus the draw width/height in pixels
 */
public fun Modifier.weftShaderDraw(
    reader: WeftSlotReader,
    agslSource: String,
    enabled: Boolean = true,
    freshnessRing: FreshnessRing? = null,
    onFallbackDraw: ((Canvas, WeftFloatView, WeftIntView, Float, Float) -> Unit)? = null,
    skslSource: String = agslSource,
    onUniforms: WeftUniformScope.() -> Unit,
): Modifier = this then WeftShaderDrawElement(
    reader, agslSource, skslSource, enabled, freshnessRing, onFallbackDraw, onUniforms,
)

private data class WeftShaderEffectElement(
    val reader: WeftSlotReader,
    val agslSource: String,
    val skslSource: String,
    val inputShaderName: String,
    val enabled: Boolean,
    val uniformEpsilon: Float,
    val freshnessRing: FreshnessRing?,
    val onBlurFallback: (WeftBlurFallbackScope.() -> Unit)?,
    val onUniforms: WeftShaderEffectScope.() -> Unit,
) : ModifierNodeElement<WeftShaderEffectNode>() {

    override fun create(): WeftShaderEffectNode = WeftShaderEffectNode(
        reader, agslSource, inputShaderName, enabled, uniformEpsilon, freshnessRing,
        onBlurFallback, onUniforms, skslSource = skslSource,
    )

    override fun update(node: WeftShaderEffectNode) {
        node.updateParams(
            reader, agslSource, skslSource, inputShaderName, enabled, freshnessRing,
            onBlurFallback, onUniforms,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftShaderEffect"
        properties["inputShaderName"] = inputShaderName
        properties["enabled"] = enabled
        properties["uniformEpsilon"] = uniformEpsilon
    }
}

private data class WeftShaderDrawElement(
    val reader: WeftSlotReader,
    val agslSource: String,
    val skslSource: String,
    val enabled: Boolean,
    val freshnessRing: FreshnessRing?,
    val onFallbackDraw: ((Canvas, WeftFloatView, WeftIntView, Float, Float) -> Unit)?,
    val onUniforms: WeftUniformScope.() -> Unit,
) : ModifierNodeElement<WeftShaderDrawNode>() {

    override fun create(): WeftShaderDrawNode = WeftShaderDrawNode(
        reader, agslSource, enabled, freshnessRing, onFallbackDraw, onUniforms,
        skslSource = skslSource,
    )

    override fun update(node: WeftShaderDrawNode) {
        node.updateParams(
            reader, agslSource, skslSource, enabled, freshnessRing, onFallbackDraw, onUniforms,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftShaderDraw"
        properties["enabled"] = enabled
    }
}

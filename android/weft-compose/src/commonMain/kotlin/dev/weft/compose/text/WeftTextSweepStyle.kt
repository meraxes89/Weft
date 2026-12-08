package dev.weft.compose.text

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import dev.weft.WeftFloatView
import dev.weft.WeftIntView

/**
 * Unboxed SAM interface extracting `(positionMs, playbackRate)` from a Weft
 * slot. Primitive/holder-only parameter types guarantee 0 B heap allocation
 * per VSYNC (spec Catch #5).
 */
public fun interface WeftPlayheadExtractor {
    /**
     * Reads the playhead from the slot buffers into the reusable [out]
     * sample holder:
     * - `out.positionMs`: media playhead in milliseconds
     * - `out.playbackRate`: 0f when paused, 1.0f during normal playback
     *   (used for bounded dead-reckoning at display rate)
     */
    public fun extract(floats: WeftFloatView, ints: WeftIntView, out: WeftPlayheadSample)
}

/** Reusable, field-mutable playhead sample (allocated once per node). */
public class WeftPlayheadSample {
    public var positionMs: Long = 0L
    public var playbackRate: Float = 0f
}

/**
 * Visual style for `Modifier.weftTextSweep`. Immutable; rebuilt only on
 * theme/density change. Free of `android.*` framework types (KMP-ready).
 */
@Immutable
public data class WeftTextSweepStyle(
    val unsungColor: Color,
    val sungColor: Color,
    val glowPalette: WeftGlowPalette? = null,
    val enableWordLift: Boolean = false,
    /** Peak lift in px (negative = up), e.g. `-3.5.dp` in px. */
    val maxLiftPx: Float = 0f,
    /** Peak uniform scale of the active word, e.g. `1.045f`. */
    val maxScale: Float = 1.0f,
    val attackMs: Float = 75f,
    val tailMs: Float = 260f,
    /** Vertical clip padding protecting Indic matras, ascenders & glow halos. */
    val verticalClipPadPx: Float = 8f,
    /** Dead-reckoning extrapolation clamp for the playhead. */
    val maxExtrapolationMs: Long = 250L,
    /** Soft wipe feather width in px across the moving sweep frontier (`0f` = hard edge). */
    val featherWidthPx: Float = 14f,
)

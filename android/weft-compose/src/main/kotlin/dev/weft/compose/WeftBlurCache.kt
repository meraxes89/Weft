package dev.weft.compose

import android.os.Build
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import kotlin.math.roundToInt

/**
 * Fixed-bucket quantized [RenderEffect] cache for zero-allocation dynamic
 * blur transitions (AppleMusicLyricsLines).
 *
 * Designed to be shared across an entire screen or `LazyColumn`: one instance
 * remembered at screen scope serves every lyric row.
 * - Radius below [minVisibleRadiusPx] returns `null`, bypassing the GPU blur
 *   pass completely.
 * - Steady-state frames: 0 B allocated, 0 RenderNode JNI calls (the
 *   `WeftLayerScope.renderEffect` setter is guarded by reference identity).
 * - Transition frames after initial bucket warmup: 0 B allocated across all
 *   sibling items.
 * - Safe no-op (`null`) on Android API < 31 where hardware RenderEffect is
 *   unavailable.
 */
@Stable
public class WeftBlurCache(
    public val maxRadiusPx: Float = 24f,
    public val stepPx: Float = 0.5f,
    public val minVisibleRadiusPx: Float = 0.5f,
    public val edgeTreatment: TileMode = TileMode.Decal,
) {
    init {
        require(maxRadiusPx > 0f) { "maxRadiusPx must be > 0" }
        require(stepPx > 0f) { "stepPx must be > 0" }
    }

    private val invStep: Float = 1f / stepPx
    private val bucketCount: Int = (maxRadiusPx * invStep).roundToInt().coerceAtLeast(1)
    private val cache: Array<RenderEffect?> = arrayOfNulls(bucketCount + 1)

    /**
     * Returns a cached [RenderEffect] for [radiusPx], or `null` if unblurred
     * or API < 31. Must be called on the UI thread (same thread as the
     * `weftLayer` doFrame application).
     *
     * Zero allocations on every path except the first miss per bucket:
     * `radiusPx` values within the same [stepPx] bucket return the identical
     * instance (identity-stable across calls, so `renderEffect =` setters
     * skip the redundant RenderNode JNI call).
     */
    public fun getOrNull(radiusPx: Float): RenderEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (radiusPx < minVisibleRadiusPx) return null

        val idx = (radiusPx * invStep).roundToInt().coerceIn(1, bucketCount)
        var effect = cache[idx]
        if (effect == null) {
            val quantized = idx * stepPx
            effect = BlurEffect(
                radiusX = quantized,
                radiusY = quantized,
                edgeTreatment = edgeTreatment,
            )
            cache[idx] = effect
        }
        return effect
    }

    /** Optional pre-warm during screen idle/init to guarantee 0 B even on the very first transition. */
    public fun prewarm() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        for (i in 1..bucketCount) {
            if (cache[i] == null) {
                val r = i * stepPx
                cache[i] = BlurEffect(r, r, edgeTreatment)
            }
        }
    }

    /** Drops all cached effects (e.g. when leaving the screen scope). */
    public fun clear() {
        cache.fill(null)
    }
}

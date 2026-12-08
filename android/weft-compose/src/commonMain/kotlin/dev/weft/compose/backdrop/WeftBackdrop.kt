package dev.weft.compose.backdrop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.layer.drawLayer
import dev.weft.compose.pacer.WeftClaimEpoch
import dev.weft.compose.pacer.WeftClaimGate
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Configuration for quantized 0.25x [WeftBackdropGate] FBO pacing.
 */
@Immutable
public data class WeftBackdropConfig(
    public val scale: Float = 0.25f,
    public val quantizePx: Int = 32,
    public val minIntervalNanos: Long = 33_333_333L,
    public val freezeVelocityPxPerSec: Float = 1200f,
    public val resumeVelocityPxPerSec: Float = 400f,
    public val flingScrimAlphaBoost: Float = 0.05f,
    public val freezeOnFling: Boolean = true,
) {
    init {
        require(scale in 0.1f..1.0f) { "scale must be in 0.1..1.0" }
        require(quantizePx >= 1) { "quantizePx must be >= 1" }
        require(resumeVelocityPxPerSec <= freezeVelocityPxPerSec) {
            "resumeVelocityPxPerSec must be <= freezeVelocityPxPerSec"
        }
    }

    /** Quantizes a viewport dimension to `ceil(viewport * scale)` rounded up to [quantizePx]. */
    public fun quantizedDimensionPx(viewportPx: Int): Int {
        if (viewportPx <= 0) return quantizePx
        val scaled = ceil(viewportPx * scale).toInt().coerceAtLeast(1)
        val rem = scaled % quantizePx
        return if (rem == 0) scaled else scaled + (quantizePx - rem)
    }
}

/**
 * Fling-aware backdrop FBO gate built on [WeftClaimGate].
 *
 * Freezes Layer 0 backdrop re-capture when scroll velocity exceeds [WeftBackdropConfig.freezeVelocityPxPerSec]
 * and resumes 30 Hz capture once velocity settles below [WeftBackdropConfig.resumeVelocityPxPerSec].
 */
@Stable
public class WeftBackdropGate(
    public val config: WeftBackdropConfig = WeftBackdropConfig(),
) {
    public val claimGate: WeftClaimGate = WeftClaimGate(
        minIntervalNanos = config.minIntervalNanos,
        cadenceDivisor = 1,
    )

    public var isFlingFrozen: Boolean = false
        private set

    public fun updateScrollVelocity(velocityPxPerSec: Float) {
        if (!config.freezeOnFling) {
            isFlingFrozen = false
            return
        }
        val speed = abs(velocityPxPerSec)
        if (!isFlingFrozen && speed > config.freezeVelocityPxPerSec) {
            isFlingFrozen = true
        } else if (isFlingFrozen && speed < config.resumeVelocityPxPerSec) {
            isFlingFrozen = false
            claimGate.invalidate()
        }
    }

    public fun setScrollInProgress(scrolling: Boolean) {
        if (!config.freezeOnFling) {
            isFlingFrozen = false
            return
        }
        if (scrolling && !isFlingFrozen) {
            isFlingFrozen = true
        } else if (!scrolling && isFlingFrozen) {
            isFlingFrozen = false
            claimGate.invalidate()
        }
    }

    public fun effectiveScrimAlpha(baseAlpha: Float): Float =
        if (isFlingFrozen) (baseAlpha + config.flingScrimAlphaBoost).coerceIn(0f, 1f) else baseAlpha

    public fun shouldCaptureBackdrop(currentEpoch: WeftClaimEpoch, frameTimeNanos: Long): Boolean {
        if (isFlingFrozen) return false
        return claimGate.shouldRecord(currentEpoch, frameTimeNanos)
    }

    public fun markBackdropCaptured(currentEpoch: WeftClaimEpoch, frameTimeNanos: Long) {
        claimGate.markRecorded(currentEpoch, frameTimeNanos)
    }

    public fun invalidate() {
        claimGate.invalidate()
    }
}

/**
 * Isolates a low-frequency Layer 0 backdrop plane from a 120 Hz Layer 1 foreground overlay
 * so 120 Hz foreground redraws (e.g. MiniPlayer playhead hairline) never dirty Layer 0's FBO.
 */
@Composable
public fun WeftGlassSiblingContainer(
    modifier: Modifier = Modifier,
    backdropPlane: @Composable BoxScope.() -> Unit,
    foregroundPlane: @Composable BoxScope.() -> Unit,
) {
    Box(modifier = modifier) {
        // Layer 0: Cached low-frequency glass backdrop plane
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawWithCache {
                    val layer = obtainGraphicsLayer()
                    onDrawWithContent {
                        layer.record { this@onDrawWithContent.drawContent() }
                        drawLayer(layer)
                    }
                },
            content = backdropPlane,
        )
        // Layer 1: Independent 120 Hz interactive foreground sibling
        Box(
            modifier = Modifier.matchParentSize(),
            content = foregroundPlane,
        )
    }
}

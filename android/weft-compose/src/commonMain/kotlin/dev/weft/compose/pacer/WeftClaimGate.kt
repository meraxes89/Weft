// WeftClaimGate.kt — Zero-allocation FBO / backdrop capture pacer
//
// WHY EXISTS (StreamifyWeft spec §4): expensive offscreen FBO captures
// (layerBackdrop, GraphicsLayer.record { drawContent() }) must never re-record blindly at
// 120 Hz on mid-tier GPUs (Adreno 613). They must be gated by (1) upstream Weft claim
// epochs, (2) minimum wall-time interval, (3) claim cadence division, and (4) adaptive
// frame-budget backoff — all with zero allocation on the pacing hot path.

package dev.weft.compose.pacer

import androidx.compose.runtime.Stable
import dev.weft.telemetry.WeftTelemetry

/**
 * Monotonic claim epoch counter — the "frame currency" of Weft capture coordination.
 *
 * A [WeftClaimSource]'s epoch starts at `0` and increments by exactly 1 every time its
 * underlying `claimNext()` returns a slot `>= 0`. Consumers gate work on epoch deltas
 * (see [WeftClaimGate]) instead of wall-clock time alone, so paused channels cause
 * exactly zero re-records.
 */
public typealias WeftClaimEpoch = Long

/**
 * Lightweight, zero-allocation monotonic claim epoch exposed by frame hubs and shader
 * nodes ([dev.weft.compose.shader.WeftShaderDrawNode], [dev.weft.compose.shader.WeftShaderEffectNode]).
 */
public interface WeftClaimSource {
    /** Monotonically increments by 1 every time `claimNext()` returns `>= 0`. Starts at 0. */
    public val claimEpoch: WeftClaimEpoch

    /** Frame timestamp (Choreographer frameTimeNanos) of the most recent claim. */
    public val lastClaimFrameNanos: Long
}

/**
 * Zero-allocation FBO / backdrop capture pacer.
 *
 * Gates expensive `GraphicsLayer.record { ... }` calls against:
 * 1. Upstream Weft claim epochs (skips recording when nothing new was published).
 * 2. Minimum wall-time interval ([minIntervalNanos], e.g. `16_666_667L` for a 60 Hz cap).
 * 3. Claim cadence divisor ([cadenceDivisor], e.g. `2` = every 2nd claimed VSYNC).
 * 4. Optional adaptive frame-budget backoff ([frameBudgetNanos]) under GPU load: after 3
 *    consecutive frames breaching 80% of the budget the effective divisor doubles
 *    (e.g. 60 Hz -> 30 Hz), recovering after 30 consecutive cool frames (< 60% budget).
 *
 * Typical usage:
 * ```kotlin
 * if (gate.shouldRecord(source.claimEpoch, frameTimeNanos)) {
 *     layer.record { drawContent() }
 *     gate.markRecorded(source.claimEpoch, frameTimeNanos)
 * }
 * ```
 */
@Stable
public class WeftClaimGate(
    public val minIntervalNanos: Long = 0L,
    public val cadenceDivisor: Int = 1,
    public val frameBudgetNanos: Long = 0L,
    public val maxAdaptiveDivisor: Int = 4,
) {
    init {
        require(minIntervalNanos >= 0L) { "minIntervalNanos must be >= 0" }
        require(cadenceDivisor >= 1) { "cadenceDivisor must be >= 1" }
        require(maxAdaptiveDivisor >= cadenceDivisor) { "maxAdaptiveDivisor must be >= cadenceDivisor" }
    }

    public var lastRecordedEpoch: Long = -1L
        private set
    public var lastRecordedFrameNanos: Long = Long.MIN_VALUE
        private set

    private var forceNext: Boolean = true
    private var adaptiveDivisor: Int = cadenceDivisor
    private var consecutiveHotFrames: Int = 0
    private var consecutiveCoolFrames: Int = 0

    /** Fast check: did upstream advance at least once since our last FBO capture? */
    public fun hasNewFrameSince(currentEpoch: WeftClaimEpoch): Boolean =
        forceNext || (currentEpoch > lastRecordedEpoch)

    /**
     * Full pacing gate for single-source FBO capture.
     * Returns `true` iff the backdrop should execute `record { ... }` on this VSYNC.
     */
    public fun shouldRecord(currentEpoch: WeftClaimEpoch, frameTimeNanos: Long): Boolean {
        if (forceNext) return true
        if (currentEpoch <= lastRecordedEpoch) {
            WeftTelemetry.recordBackdropSkipped()
            return false
        }

        val epochDelta = currentEpoch - lastRecordedEpoch
        if (epochDelta < adaptiveDivisor) {
            WeftTelemetry.recordBackdropSkipped()
            return false
        }

        if (minIntervalNanos > 0L && lastRecordedFrameNanos != Long.MIN_VALUE) {
            val elapsed = frameTimeNanos - lastRecordedFrameNanos
            // Apply 0.5 ms jitter slack so 60 Hz pacing doesn't alias into 40 Hz at 120 Hz VSYNC.
            val effectiveInterval = (minIntervalNanos - JITTER_SLACK_NS).coerceAtLeast(0L)
            if (elapsed < effectiveInterval) {
                WeftTelemetry.recordBackdropSkipped()
                return false
            }
        }
        return true
    }

    /** Convenience overload reading directly from a [WeftClaimSource] (e.g. a frame hub). */
    public fun shouldRecord(source: WeftClaimSource, frameTimeNanos: Long): Boolean =
        shouldRecord(source.claimEpoch, frameTimeNanos)

    /** Multi-source composite gate (zero allocation: combines two independent epochs). */
    public fun shouldRecord(epochA: WeftClaimEpoch, epochB: WeftClaimEpoch, frameTimeNanos: Long): Boolean =
        shouldRecord(epochA + epochB, frameTimeNanos)

    /** Must be called immediately after executing `backdropLayer.record { ... }`. */
    public fun markRecorded(currentEpoch: WeftClaimEpoch, frameTimeNanos: Long) {
        lastRecordedEpoch = currentEpoch
        lastRecordedFrameNanos = frameTimeNanos
        forceNext = false
        WeftTelemetry.recordBackdropRecorded()
    }

    /** Forces the next [shouldRecord] to return `true` (e.g., on theme, artwork, or bounds change). */
    public fun invalidate() {
        forceNext = true
    }

    /**
     * Optional adaptive GPU-pressure feedback (feed from `FrameMetrics.TOTAL_DURATION`).
     * Steps the backdrop FBO cadence down (e.g. 60 Hz -> 30 Hz) if frames breach 80% of
     * [frameBudgetNanos] for 3 consecutive reports, and recovers after 30 consecutive
     * cool frames (< 60% budget). No-op when [frameBudgetNanos] is 0.
     */
    public fun reportFrameDurationNanos(durationNanos: Long) {
        if (frameBudgetNanos <= 0L) return
        val hotThreshold = (frameBudgetNanos * 4L) / 5L   // 80% (~6.66 ms @ 120 Hz)
        val coolThreshold = (frameBudgetNanos * 3L) / 5L  // 60% (~5.00 ms @ 120 Hz)

        if (durationNanos > hotThreshold) {
            consecutiveCoolFrames = 0
            if (++consecutiveHotFrames >= 3 && adaptiveDivisor < maxAdaptiveDivisor) {
                adaptiveDivisor = (adaptiveDivisor * 2).coerceAtMost(maxAdaptiveDivisor)
                consecutiveHotFrames = 0
            }
        } else if (durationNanos < coolThreshold && adaptiveDivisor > cadenceDivisor) {
            consecutiveHotFrames = 0
            if (++consecutiveCoolFrames >= 30) {
                adaptiveDivisor = (adaptiveDivisor / 2).coerceAtLeast(cadenceDivisor)
                consecutiveCoolFrames = 0
            }
        }
    }

    private companion object {
        const val JITTER_SLACK_NS: Long = 500_000L // 0.5 ms VSYNC phase tolerance
    }
}

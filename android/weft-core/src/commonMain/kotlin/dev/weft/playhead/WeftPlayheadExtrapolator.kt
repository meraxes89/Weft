// WeftPlayheadExtrapolator.kt — Velocity-feedforward PLL playhead extrapolator (Workstream 4)
//
// WHY EXISTS (StreamifyWeft spec §1 Catch #1): a first-order low-pass catch-up filter
// tracking a ramp T(t) = v*t exhibits a permanent steady-state tracking error of
// tau * v (3.0 full seconds behind at Steady's catchUpMs = 3000 and 1.0x). This PLL
// instead predicts forward along playback velocity FIRST (p_k = x_{k-1} + dt * v)
// and exponentially bleeds only the residual phase error (T_k - p_k) over catchUpMs:
//
//     x_k = p_k + (T_k - p_k) * (1 - exp(-dt / catchUpMs))
//
// => 0.0 ms steady-state lag at any speed and any catchUpMs, frame-rate independent
// (60 / 90 / 120 / 144 Hz), while still smoothing 20 Hz producer jitter.
//
// Also handles (spec Catch #3/#4): durationMs <= 0 (`C.TIME_UNSET`) as unbounded,
// negative clock skew clamping, non-finite/negative speed sanitization, seek-epoch /
// snap-threshold immediate snapping (including backward), and automatic stall
// quiescence past maxExtrapolationMs (stepIntermediateFrame() returns false).
//
// Pure Kotlin (KMP-ready: zero android.* imports).

package dev.weft.playhead

import dev.weft.WeftByteView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Reusable, zero-allocation playhead state holder & velocity-feedforward PLL extrapolator.
 * Lives exclusively on the consumer (UI) thread inside a node or WeftFrameHub.
 */
public class WeftPlayheadExtrapolator(
    public var config: WeftPlayheadConfig = WeftPlayheadConfig.Sweep,
) {
    // Last reported slot state
    private var hasSample: Boolean = false
    private var reportedMs: Long = 0L
    private var reportedProdTsNs: Long = 0L
    private var lastSeekEpoch: Int = Int.MIN_VALUE

    // Public zero-alloc primitive readouts for DrawScope / WeftLayerScope / WeftTextSweep
    public var positionExactMs: Double = 0.0
        private set
    public val positionMs: Long
        get() = positionExactMs.toLong()
    public var durationMs: Long = 0L
        private set
    public var speed: Float = 1.0f
        private set
    public var isPlaying: Boolean = false
        private set
    public var isBuffering: Boolean = false
        private set
    public var seekEpoch: Int = 0
        private set
    public var lastFrameTimeNanos: Long = Long.MIN_VALUE
        private set

    /** Normalized playback progress in [0f..1f] (returns 0f when durationMs <= 0). */
    public val progress: Float
        get() {
            val dur = durationMs
            return if (dur > 0L) (positionExactMs / dur.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
        }

    /** True if the producer has stalled beyond maxExtrapolationMs while isPlaying == true. */
    public var isExtrapolationCapped: Boolean = false
        private set

    /**
     * Ingests a newly claimed slot buffer from [WeftPlayheadChannel].
     * Call immediately when `reader.claimNext(activeSlot) >= 0`.
     */
    public fun ingestSlot(buf: WeftByteView, prodTsNs: Long, frameTimeNanos: Long): Boolean {
        val pos = WeftPlayheadLayout.readPositionMs(buf)
        val dur = WeftPlayheadLayout.readDurationMs(buf)
        val spd = WeftPlayheadLayout.readSpeed(buf)
        val flags = WeftPlayheadLayout.readFlags(buf)
        val epoch = WeftPlayheadLayout.readSeekEpoch(buf)

        return ingestValues(
            reportedPositionMs = pos,
            reportedDurationMs = dur,
            reportedSpeed = spd,
            playing = WeftPlayheadLayout.isPlaying(flags),
            buffering = (flags and WeftPlayheadLayout.FLAG_BUFFERING) != 0,
            epoch = epoch,
            prodTsNs = prodTsNs,
            frameTimeNanos = frameTimeNanos,
        )
    }

    /** Primitive-only entry point for deterministic JVM unit tests and custom channels. */
    public fun ingestValues(
        reportedPositionMs: Long,
        reportedDurationMs: Long,
        reportedSpeed: Float,
        playing: Boolean,
        buffering: Boolean = false,
        epoch: Int = 0,
        prodTsNs: Long,
        frameTimeNanos: Long,
    ): Boolean {
        val isFirst = !hasSample
        val epochChanged = isFirst || (epoch != lastSeekEpoch)
        val stateChanged = isFirst ||
            (playing != isPlaying) ||
            (reportedDurationMs != durationMs) ||
            (buffering != isBuffering)

        hasSample = true
        reportedMs = reportedPositionMs.coerceAtLeast(0L)
        durationMs = reportedDurationMs
        speed = if (reportedSpeed.isFinite() && reportedSpeed > 0f) reportedSpeed else 1.0f
        isPlaying = playing
        isBuffering = buffering
        seekEpoch = epoch
        lastSeekEpoch = epoch
        reportedProdTsNs = prodTsNs

        val advanced = stepInternal(frameTimeNanos, forceSnap = epochChanged)
        return advanced || stateChanged || epochChanged
    }

    /**
     * Advances extrapolation on an intermediate VSYNC frame when `claimNext()` returned `-1`.
     *
     * @return `true` iff the visual position changed and the caller MUST invoke `invalidateDraw()`.
     * Returns `false` immediately when `!isPlaying` or when capped during a producer stall
     * (0% wasted GPU/draw work).
     */
    public fun stepIntermediateFrame(frameTimeNanos: Long): Boolean {
        if (!hasSample || !isPlaying || isBuffering) {
            lastFrameTimeNanos = frameTimeNanos
            return false
        }
        return stepInternal(frameTimeNanos, forceSnap = false)
    }

    private fun stepInternal(frameTimeNanos: Long, forceSnap: Boolean): Boolean {
        val prevExact = positionExactMs
        val prevFrameNs = lastFrameTimeNanos
        lastFrameTimeNanos = frameTimeNanos

        val cfg = config
        val rawElapsedMs = if (isPlaying && !isBuffering) {
            // Clamp negative clock skew when a producer publishes mid-frame slightly
            // after Choreographer.frameTimeNanos was latched (spec Catch #3).
            ((frameTimeNanos - reportedProdTsNs).coerceAtLeast(0L)) * 1e-6
        } else {
            0.0
        }

        val capped = isPlaying && !isBuffering && (rawElapsedMs >= cfg.maxExtrapolationMs)
        isExtrapolationCapped = capped
        val clampedElapsedMs = min(rawElapsedMs, cfg.maxExtrapolationMs)

        val rawTarget = reportedMs.toDouble() + clampedElapsedMs * speed.toDouble()
        val targetMs = clampToDuration(rawTarget, durationMs)

        val nextExact: Double = when {
            forceSnap || !isPlaying || isBuffering || cfg.catchUpMs <= 0.0 -> targetMs
            abs(targetMs - prevExact) > cfg.snapThresholdMs -> targetMs
            else -> {
                val dtMs = if (prevFrameNs != Long.MIN_VALUE && frameTimeNanos > prevFrameNs) {
                    ((frameTimeNanos - prevFrameNs) * 1e-6).coerceAtMost(100.0)
                } else {
                    0.0
                }
                // Velocity-feedforward PLL: 0 steady-state lag + exponential error correction
                val effectiveVelocity = if (capped) 0.0 else speed.toDouble()
                val predicted = clampToDuration(prevExact + dtMs * effectiveVelocity, durationMs)
                val alpha = if (dtMs > 0.0) 1.0 - exp(-dtMs / cfg.catchUpMs) else 1.0
                val corrected = predicted + (targetMs - predicted) * alpha
                val bounded = clampToDuration(corrected, durationMs)

                if (cfg.monotonicWhilePlaying) max(prevExact, bounded) else bounded
            }
        }

        positionExactMs = nextExact
        return forceSnap || abs(nextExact - prevExact) > POSITION_EPSILON_MS
    }

    /** Clears all ingested state (used on reader swap / node detach). */
    public fun reset() {
        hasSample = false
        positionExactMs = 0.0
        durationMs = 0L
        speed = 1.0f
        isPlaying = false
        isBuffering = false
        seekEpoch = 0
        lastSeekEpoch = Int.MIN_VALUE
        lastFrameTimeNanos = Long.MIN_VALUE
        isExtrapolationCapped = false
    }

    private companion object {
        const val POSITION_EPSILON_MS = 1e-3 // 1 microsecond change threshold

        fun clampToDuration(valueMs: Double, durMs: Long): Double {
            val nonNeg = max(0.0, valueMs)
            return if (durMs > 0L) min(nonNeg, durMs.toDouble()) else nonNeg
        }
    }
}

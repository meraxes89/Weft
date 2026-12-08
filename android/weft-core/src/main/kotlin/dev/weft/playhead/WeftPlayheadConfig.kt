// WeftPlayheadConfig.kt — 20 Hz -> 120 Hz extrapolation presets (Workstream 4)
//
// Pure Kotlin (KMP-ready: zero android.* imports).

package dev.weft.playhead

/**
 * Configures client-side 20 Hz -> 120 Hz playhead extrapolation and jitter smoothing.
 * Includes drop-in presets matching Streamify's Direct, SweepPlayhead, and SteadyPlayhead
 * policies.
 */
public data class WeftPlayheadConfig(
    /** Maximum wall-clock ms to extrapolate beyond the last producer tick before freezing on stall. */
    public val maxExtrapolationMs: Double = 250.0,
    /** Exponential phase-error catch-up time constant in ms (0.0 = direct exact tracking, no smoothing). */
    public val catchUpMs: Double = 150.0,
    /** Phase error threshold (ms) above which playhead snaps immediately (seeks / severe stalls). */
    public val snapThresholdMs: Double = 500.0,
    /** If true, never step backwards during continuous playback unless seekEpoch or snapThreshold fires. */
    public val monotonicWhilePlaying: Boolean = true,
) {
    init {
        require(maxExtrapolationMs >= 0.0) { "maxExtrapolationMs must be >= 0" }
        require(catchUpMs >= 0.0) { "catchUpMs must be >= 0" }
        require(snapThresholdMs >= 0.0) { "snapThresholdMs must be >= 0" }
    }

    public companion object {
        /** Exact, unsmoothed dead-reckoning for progress rails and numeric timers. */
        public val Direct: WeftPlayheadConfig = WeftPlayheadConfig(
            maxExtrapolationMs = 250.0,
            catchUpMs = 0.0,
            snapThresholdMs = 0.0,
            monotonicWhilePlaying = false,
        )

        /** Matches Streamify's SweepPlayhead (lyrics, seekbars): tight monotonic catch-up. */
        public val Sweep: WeftPlayheadConfig = WeftPlayheadConfig(
            maxExtrapolationMs = 250.0,
            catchUpMs = 150.0,
            snapThresholdMs = 500.0,
            monotonicWhilePlaying = true,
        )

        /** Matches Streamify's SteadyPlayhead (SoundCloudWaveform): ultra-smooth zero-lag scroll. */
        public val Steady: WeftPlayheadConfig = WeftPlayheadConfig(
            maxExtrapolationMs = 1000.0,
            catchUpMs = 3000.0,
            snapThresholdMs = 2000.0,
            monotonicWhilePlaying = true,
        )
    }
}

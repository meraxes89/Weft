package dev.weft.compose.text

/**
 * Pure, zero-allocation sweep and word-lift math for `WeftTextSweep`.
 * Deterministic and JVM-unit-testable across LTR, RTL, wrapped multi-line
 * paragraphs, boundary clamping, and zero-duration segments.
 */
public object WeftSweepMath {

    /**
     * Computes clamped segment progress in [0f..1f].
     * - `positionMs < startMs` -> 0f
     * - `positionMs >= endMs` -> 1f (including zero-duration segments where
     *   `startMs == endMs`)
     */
    public fun segmentProgress(positionMs: Double, startMs: Long, endMs: Long): Float {
        if (positionMs < startMs) return 0f
        if (positionMs >= endMs) return 1f
        // Remaining window is (startMs <= positionMs < endMs) with
        // endMs > startMs, so duration > 0 — the earlier guards make the
        // divide-by-zero and negative-duration cases unreachable.
        val duration = endMs - startMs
        if (duration <= 0L) return 1f
        return ((positionMs - startMs) / duration.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Computes horizontal sweep frontier X for a single span `[left, right]`.
     * - LTR: sweeps left -> right (`left + (right - left) * progress`).
     * - RTL: sweeps right -> left (`right - (right - left) * progress`).
     */
    public fun sweepFrontierX(left: Float, right: Float, progress: Float, isRtl: Boolean): Float {
        val p = progress.coerceIn(0f, 1f)
        return if (isRtl) {
            right - (right - left) * p
        } else {
            left + (right - left) * p
        }
    }

    /**
     * Smooth bell envelope for held-syllable bounce/lift & glow flare.
     * Peaks cleanly during the active segment and decays smoothly over
     * [tailMs] after [endMs] so words settle softly without per-word
     * Compose `Animatable` coroutines.
     */
    public fun emphasisEnvelope(
        positionMs: Double,
        startMs: Long,
        endMs: Long,
        attackMs: Float = 80f,
        tailMs: Float = 260f,
    ): Float {
        if (positionMs <= startMs) return 0f
        val postEnd = positionMs - endMs
        if (postEnd >= tailMs) return 0f

        // Smoothstep attack ramp [startMs .. startMs + attackMs]
        val elapsed = (positionMs - startMs).toFloat()
        val attack = if (attackMs > 0f) smoothstep01(elapsed / attackMs) else 1f

        // Smoothstep release tail [endMs .. endMs + tailMs]
        val release = if (postEnd > 0.0 && tailMs > 0f) {
            1f - smoothstep01(postEnd.toFloat() / tailMs)
        } else 1f

        return (attack * release).coerceIn(0f, 1f)
    }

    private fun smoothstep01(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

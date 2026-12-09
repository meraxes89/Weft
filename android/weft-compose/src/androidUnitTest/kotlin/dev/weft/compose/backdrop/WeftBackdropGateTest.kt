package dev.weft.compose.backdrop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeftBackdropGateTest {

    @Test
    fun quantizesViewportToQuarterRes32PxMultiples() {
        val config = WeftBackdropConfig(scale = 0.25f, quantizePx = 32)
        // Vivo V2336 (1080x2400) -> ceil(270) -> 288, ceil(600) -> 608
        assertEquals(288, config.quantizedDimensionPx(1080))
        assertEquals(608, config.quantizedDimensionPx(2400))
    }

    @Test
    fun velocityHysteresisFreezesDuringFastFlingAndResumesOnSettle() {
        val gate = WeftBackdropGate(
            WeftBackdropConfig(
                minIntervalNanos = 33_333_333L,
                freezeVelocityPxPerSec = 1200f,
                resumeVelocityPxPerSec = 400f,
                flingScrimAlphaBoost = 0.05f,
            ),
        )

        // Initial capture succeeds
        assertTrue(gate.shouldCaptureBackdrop(currentEpoch = 1L, frameTimeNanos = 0L))
        gate.markBackdropCaptured(currentEpoch = 1L, frameTimeNanos = 0L)

        // Unchanged epoch (e.g. 120 Hz Layer 1 playhead tick) skips capture
        assertFalse(gate.shouldCaptureBackdrop(currentEpoch = 1L, frameTimeNanos = 40_000_000L))

        // Fast fling freezes capture and boosts scrim alpha
        gate.updateScrollVelocity(1800f)
        assertTrue(gate.isFlingFrozen)
        assertEquals(0.25f, gate.effectiveScrimAlpha(0.20f), 0.0001f)
        assertFalse(gate.shouldCaptureBackdrop(currentEpoch = 2L, frameTimeNanos = 50_000_000L))

        // Deceleration in hysteresis band (600 px/s) keeps freeze active
        gate.updateScrollVelocity(600f)
        assertTrue(gate.isFlingFrozen)

        // Settled below 400 px/s resumes and invalidates gate
        gate.updateScrollVelocity(300f)
        assertFalse(gate.isFlingFrozen)
        assertTrue(gate.shouldCaptureBackdrop(currentEpoch = 2L, frameTimeNanos = 60_000_000L))
    }
}

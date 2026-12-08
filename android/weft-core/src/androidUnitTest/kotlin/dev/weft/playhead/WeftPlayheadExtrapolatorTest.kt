package dev.weft.playhead

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StreamifyWeft spec §8.1 — [WeftPlayheadExtrapolator] falsifiable checks:
 * the velocity-feedforward PLL must deliver 0.0 ms steady-state lag at any speed
 * and any catchUpMs, cap + quiesce on stalls, freeze when paused, snap on seeks,
 * and never step backwards under jitter (monotonic mode).
 */
class WeftPlayheadExtrapolatorTest {

    private companion object {
        const val MS = 1_000_000L // 1 ms in nanoseconds
        const val VSYNC_NS = 8_333_333L // 120 Hz
    }

    @Test
    fun extrapolatesAt1xAnd1_5xAnd0_5xSpeed() {
        for ((speed, expected) in listOf(1.0f to 10_100.0, 1.5f to 10_150.0, 0.5f to 10_050.0)) {
            val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Sweep)
            ext.ingestValues(
                reportedPositionMs = 10_000L,
                reportedDurationMs = 0L,
                reportedSpeed = speed,
                playing = true,
                prodTsNs = 0L,
                frameTimeNanos = 0L,
            )
            assertEquals(10_000.0, ext.positionExactMs, 0.01)

            val advanced = ext.stepIntermediateFrame(100L * MS)
            assertTrue("position must advance at ${speed}x", advanced)
            assertEquals(
                "100 ms after a 10_000 ms report at ${speed}x",
                expected,
                ext.positionExactMs,
                0.01,
            )
        }
    }

    @Test
    fun zeroSteadyStateLag_inSteady3000msMode() {
        // 20 Hz producer ticks (50 ms apart) at 1.0x for 10 s; 120 Hz consumer steps.
        // A naive first-order catch-up filter would lag tau*v = 3000 ms behind here;
        // the velocity-feedforward PLL must track within 0.1 ms.
        val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Steady)
        val tickPeriodNs = 50L * MS
        var lastTick = -1L

        val totalNs = 10_000L * MS
        var frameNs = 0L
        while (frameNs <= totalNs) {
            val dueTick = frameNs / tickPeriodNs
            if (dueTick > lastTick) {
                lastTick = dueTick
                ext.ingestValues(
                    reportedPositionMs = dueTick * 50L, // exact 1.0x position at tick time
                    reportedDurationMs = 200_000L,
                    reportedSpeed = 1.0f,
                    playing = true,
                    epoch = 0,
                    prodTsNs = dueTick * tickPeriodNs,
                    frameTimeNanos = frameNs,
                )
            } else {
                ext.stepIntermediateFrame(frameNs)
            }
            frameNs += VSYNC_NS
        }

        val truePosMs = totalNs / MS.toDouble()
        assertTrue(
            "Steady(catchUpMs=3000) must show ZERO steady-state lag: " +
                "positionExactMs=${ext.positionExactMs}, true=$truePosMs",
            kotlin.math.abs(ext.positionExactMs - truePosMs) < 0.1,
        )
    }

    @Test
    fun capsAtMaxExtrapolationMs_andSuppressesStallRedraws() {
        val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Sweep) // maxExtrapolationMs = 250
        ext.ingestValues(
            reportedPositionMs = 10_000L,
            reportedDurationMs = 200_000L,
            reportedSpeed = 1.0f,
            playing = true,
            prodTsNs = 0L,
            frameTimeNanos = 0L,
        )

        // Freeze the producer for 2 s while isPlaying == true.
        var frameNs = VSYNC_NS
        while (frameNs <= 2_000L * MS) {
            ext.stepIntermediateFrame(frameNs)
            frameNs += VSYNC_NS
        }

        assertTrue("producer stall must set isExtrapolationCapped", ext.isExtrapolationCapped)
        assertEquals(
            "position caps at reported + maxExtrapolationMs * speed",
            10_250.0,
            ext.positionExactMs,
            0.01,
        )

        // Automatic stall quiescence: 0 redraws once the capped position converges.
        repeat(10) { i ->
            frameNs += VSYNC_NS
            assertFalse(
                "capped stall frame ${i + 1} must suppress invalidateDraw()",
                ext.stepIntermediateFrame(frameNs),
            )
        }
    }

    @Test
    fun pausedFreezesPosition_andSuppressesIntermediateRedraw() {
        val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Sweep)
        ext.ingestValues(
            reportedPositionMs = 5_000L,
            reportedDurationMs = 200_000L,
            reportedSpeed = 1.0f,
            playing = false,
            prodTsNs = 0L,
            frameTimeNanos = 0L,
        )

        var frameNs = 0L
        repeat(120) {
            frameNs += VSYNC_NS
            assertFalse(
                "paused frame must suppress invalidateDraw()",
                ext.stepIntermediateFrame(frameNs),
            )
        }
        assertEquals("paused playhead freezes exactly on reportedMs", 5_000.0, ext.positionExactMs, 0.0)
    }

    @Test
    fun seekEpoch_andSnapThreshold_snapImmediatelyIncludingBackward() {
        val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Sweep) // snapThresholdMs = 500
        ext.ingestValues(
            reportedPositionMs = 10_000L,
            reportedDurationMs = 200_000L,
            reportedSpeed = 1.0f,
            playing = true,
            epoch = 7,
            prodTsNs = 0L,
            frameTimeNanos = 0L,
        )
        // Advance to 10_040 ms.
        ext.stepIntermediateFrame(40L * MS)
        assertEquals(10_040.0, ext.positionExactMs, 0.01)

        // Backward seek of -5 ms WITH a bumped seekEpoch: must snap immediately
        // even though monotonicWhilePlaying = true.
        ext.ingestValues(
            reportedPositionMs = 10_035L,
            reportedDurationMs = 200_000L,
            reportedSpeed = 1.0f,
            playing = true,
            epoch = 8,
            prodTsNs = 40L * MS,
            frameTimeNanos = 40L * MS,
        )
        assertEquals(
            "backward seek with bumped seekEpoch snaps immediately",
            10_035.0,
            ext.positionExactMs,
            0.01,
        )

        // Jump of -600 ms WITHOUT an epoch bump: snaps via snapThresholdMs = 500.
        ext.ingestValues(
            reportedPositionMs = 9_435L,
            reportedDurationMs = 200_000L,
            reportedSpeed = 1.0f,
            playing = true,
            epoch = 8,
            prodTsNs = 48L * MS,
            frameTimeNanos = 48L * MS,
        )
        assertEquals(
            "severe backward jump (beyond snapThresholdMs) snaps immediately",
            9_435.0,
            ext.positionExactMs,
            0.01,
        )
    }

    @Test
    fun monotonicMode_preventsBackwardJitter() {
        val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Sweep) // monotonicWhilePlaying = true
        ext.ingestValues(
            reportedPositionMs = 10_000L,
            reportedDurationMs = 200_000L,
            reportedSpeed = 1.0f,
            playing = true,
            epoch = 3,
            prodTsNs = 0L,
            frameTimeNanos = 0L,
        )
        // Advance to 10_040 ms.
        ext.stepIntermediateFrame(40L * MS)
        assertEquals(10_040.0, ext.positionExactMs, 0.01)

        // Jittered 20 Hz report whose target is 12 ms BEHIND (same seekEpoch).
        ext.ingestValues(
            reportedPositionMs = 10_028L,
            reportedDurationMs = 200_000L,
            reportedSpeed = 1.0f,
            playing = true,
            epoch = 3,
            prodTsNs = 48L * MS,
            frameTimeNanos = 48L * MS,
        )
        assertTrue(
            "monotonic mode must hold position >= 10_040 after backward jitter",
            ext.positionExactMs >= 10_040.0 - 0.001,
        )
        repeat(10) { i ->
            ext.stepIntermediateFrame((56L + i * 8L) * MS)
            assertTrue(
                "subsequent frame ${i + 1} must never step backwards (was ${ext.positionExactMs})",
                ext.positionExactMs >= 10_040.0 - 0.001,
            )
        }
    }

    @Test
    fun handlesUnsetDurationAndNegativeClockSkew() {
        val ext = WeftPlayheadExtrapolator(WeftPlayheadConfig.Sweep)

        // durationMs = C.TIME_UNSET (Long.MIN_VALUE + 1) and a producer that published
        // slightly AFTER frameTimeNanos was latched (negative clock skew).
        ext.ingestValues(
            reportedPositionMs = 10_000L,
            reportedDurationMs = Long.MIN_VALUE + 1L, // C.TIME_UNSET
            reportedSpeed = 1.0f,
            playing = true,
            epoch = 0,
            prodTsNs = 50L * MS, // producer newer than the frame latch below
            frameTimeNanos = 0L,
        )
        assertEquals(0f, ext.progress)
        assertTrue(ext.positionExactMs >= 0.0)
        assertEquals(10_000.0, ext.positionExactMs, 0.01) // elapsed clamped to 0

        // Intermediate frames with frameTimeNanos still below prodTsNs: no exception,
        // non-negative position, progress stays 0f for unbounded duration.
        repeat(5) { i ->
            ext.stepIntermediateFrame((i + 1) * VSYNC_NS) // 0-8.3 ms, still < 50 ms prodTs
            assertTrue(ext.positionExactMs >= 0.0)
        }
        assertEquals(0f, ext.progress)

        // Zero duration and negative reported position are also safe (coerced >= 0).
        ext.ingestValues(
            reportedPositionMs = -5L,
            reportedDurationMs = 0L,
            reportedSpeed = 1.0f,
            playing = false,
            epoch = 1,
            prodTsNs = 100L * MS,
            frameTimeNanos = 100L * MS,
        )
        assertEquals(0.0, ext.positionExactMs, 0.0)
        assertEquals(0f, ext.progress)
    }
}

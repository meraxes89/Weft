package dev.weft.compose.pacer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StreamifyWeft spec §8.1 — [WeftClaimGate] pacing:
 * at 120 Hz with `cadenceDivisor = 2` + `minIntervalNanos = 16.67 ms`, 120 claims trigger
 * exactly 60 records; 3 consecutive 7.5 ms (hot) frame durations step the cadence down to
 * every 4th claim (30 Hz); 30 consecutive cool frames recover the original cadence.
 */
class WeftClaimGateTest {

    private val frameNanos = 8_333_333L // 120 Hz VSYNC

    @Test
    fun cadenceAndAdaptiveBackoff() {
        val gate = WeftClaimGate(
            minIntervalNanos = 16_666_667L, // 60 Hz cap
            cadenceDivisor = 2,
            frameBudgetNanos = 8_333_333L,
            maxAdaptiveDivisor = 4,
        )

        // --- Phase 1: 120 claims at 120 Hz -> exactly 60 records (every 2nd VSYNC) ---
        var records = 0
        var epoch = 0L
        for (f in 1..120) {
            epoch++
            val t = f * frameNanos
            if (gate.shouldRecord(epoch, t)) {
                gate.markRecorded(epoch, t)
                records++
            }
        }
        assertEquals("120 Hz claims with divisor 2 must record exactly 60 captures", 60, records)
        // Records happened on odd claim indices (1, 3, ..., 119): claim 120 is divisor-skipped.
        assertEquals(119L, gate.lastRecordedEpoch)

        // --- Phase 2: 3 consecutive hot frames (7.5 ms > 80% of the 8.33 ms budget)
        //     step the adaptive divisor 2 -> 4 (60 Hz -> 30 Hz effective cadence) ---
        repeat(3) { gate.reportFrameDurationNanos(7_500_000L) }

        val steppedRecordedFrames = mutableListOf<Int>()
        for (f in 121..160) { // 40 more claims -> every 4th records -> 10
            epoch++
            val t = f * frameNanos
            if (gate.shouldRecord(epoch, t)) {
                gate.markRecorded(epoch, t)
                steppedRecordedFrames += f
            }
        }
        assertEquals("after step-down only every 4th claim records (30 Hz)", 10, steppedRecordedFrames.size)
        assertEquals(
            "stepped-down captures are exactly 4 VSYNCs apart (30 Hz)",
            listOf(123, 127, 131, 135, 139, 143, 147, 151, 155, 159),
            steppedRecordedFrames,
        )

        // --- Phase 3: 30 consecutive cool frames (< 60% budget) recover the divisor to 2 ---
        repeat(30) { gate.reportFrameDurationNanos(4_000_000L) }

        var recoveredRecords = 0
        for (f in 161..180) { // 20 more claims -> every 2nd records -> 10
            epoch++
            val t = f * frameNanos
            if (gate.shouldRecord(epoch, t)) {
                gate.markRecorded(epoch, t)
                recoveredRecords++
            }
        }
        assertEquals("recovered cadence records every 2nd claim again", 10, recoveredRecords)
    }

    @Test
    fun noNewEpoch_skipsRecord() {
        val gate = WeftClaimGate(cadenceDivisor = 1)
        assertTrue(gate.shouldRecord(1L, 100L))
        gate.markRecorded(1L, 100L)

        // Upstream did not publish anything new -> must skip even though time advanced.
        assertFalse(gate.hasNewFrameSince(1L))
        assertFalse(gate.shouldRecord(1L, 10_000_000L))
        assertFalse(gate.shouldRecord(0L, 20_000_000L)) // stale epoch is also skipped
    }

    @Test
    fun invalidate_forcesNextRecord() {
        val gate = WeftClaimGate(cadenceDivisor = 1)
        gate.markRecorded(5L, 100L)
        assertFalse(gate.hasNewFrameSince(5L))

        // Theme / artwork / bounds change forces a re-record even without a new claim.
        gate.invalidate()
        assertTrue(gate.hasNewFrameSince(5L))
        assertTrue(gate.shouldRecord(5L, 200L))
        gate.markRecorded(5L, 200L)
        assertFalse(gate.shouldRecord(5L, 300L)) // consumed
    }

    @Test
    fun minInterval_capsIndependentOfCadence() {
        // divisor 1 (every claimed frame) but a 60 Hz wall-clock cap at 120 Hz claims.
        val gate = WeftClaimGate(
            minIntervalNanos = 16_666_667L,
            cadenceDivisor = 1,
        )
        var records = 0
        for (f in 1..120) {
            val t = f * frameNanos
            if (gate.shouldRecord(f.toLong(), t)) {
                gate.markRecorded(f.toLong(), t)
                records++
            }
        }
        assertEquals("60 Hz interval cap halves 120 Hz claims", 60, records)
    }

    @Test
    fun multiSourceCompositeGate_combinesEpochs() {
        val gate = WeftClaimGate(cadenceDivisor = 1)
        // Two independent sources: A publishes (epoch 1), B stays idle (epoch 0).
        assertTrue(gate.shouldRecord(1L, 0L, 100L))
        gate.markRecorded(1L, 100L)
        // Neither source advanced -> skip.
        assertFalse(gate.shouldRecord(1L, 0L, 200L))
        // Only B advanced -> combined epoch moved -> record.
        assertTrue(gate.shouldRecord(1L, 1L, 300L))
        gate.markRecorded(2L, 300L)
    }
}

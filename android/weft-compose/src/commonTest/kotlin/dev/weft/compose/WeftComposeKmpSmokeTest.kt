package dev.weft.compose

import dev.weft.compose.pacer.WeftClaimGate
import dev.weft.compose.threshold.WeftTimestampIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WeftComposeKmpSmokeTest {
    @Test
    fun timestampIndex_and_claimGate_runInCommonTest() {
        val index = WeftTimestampIndex(longArrayOf(1_000L, 2_000L, 3_000L))
        assertEquals(WeftTimestampIndex.NO_INDEX, index.resolve(500L))
        assertEquals(1, index.resolve(2_500L))

        val gate = WeftClaimGate(cadenceDivisor = 2, minIntervalNanos = 0L)
        assertTrue(gate.shouldRecord(currentEpoch = 1L, frameTimeNanos = 10_000_000L))
        gate.markRecorded(currentEpoch = 1L, frameTimeNanos = 10_000_000L)
        assertFalse(gate.shouldRecord(currentEpoch = 2L, frameTimeNanos = 18_333_333L))
        assertTrue(gate.shouldRecord(currentEpoch = 3L, frameTimeNanos = 26_666_666L))
    }
}

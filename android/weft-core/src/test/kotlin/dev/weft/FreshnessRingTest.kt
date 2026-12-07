package dev.weft

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreshnessRingTest {

    @Test
    fun `matches recent frameTimeNanos and consumes entry once`() {
        val ring = FreshnessRing()
        ring.record(frameTimeNanos = 10_000L, prodTsNs = 9_500L, claimMonoNs = 9_900L)
        ring.record(frameTimeNanos = 20_000L, prodTsNs = 19_200L, claimMonoNs = 19_800L)

        val out = LongArray(2)
        assertTrue(ring.matchRecent(10_000L, out))
        assertEquals(9_500L, out[0])
        assertEquals(9_900L, out[1])

        // Second match on same timestamp must return false (already consumed)
        assertFalse(ring.matchRecent(10_000L, out))

        assertTrue(ring.matchRecent(20_000L, out))
        assertEquals(19_200L, out[0])
        assertEquals(19_800L, out[1])
    }

    @Test
    fun `wraparound beyond 256 entries preserves latest frames`() {
        val ring = FreshnessRing()
        for (i in 1..300) {
            ring.record(frameTimeNanos = i * 1000L, prodTsNs = i * 1000L - 50L, claimMonoNs = i * 1000L - 10L)
        }

        val out = LongArray(2)
        // Old entry 10 was overwritten
        assertFalse(ring.matchRecent(10_000L, out))
        // Latest entry 300 is present
        assertTrue(ring.matchRecent(300_000L, out))
        assertEquals(299_950L, out[0])

        ring.reset()
        assertFalse(ring.matchRecent(299_000L, out))
    }
}

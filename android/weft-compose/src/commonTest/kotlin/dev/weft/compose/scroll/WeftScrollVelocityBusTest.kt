package dev.weft.compose.scroll

import kotlin.test.Test
import kotlin.test.assertEquals

class WeftScrollVelocityBusTest {
    @Test
    fun velocityHysteresisTransitionsCleanly() {
        val bus = WeftScrollVelocityBus(
            fastFlingThresholdPxPerSec = 1800f,
            slowResumeThresholdPxPerSec = 1200f,
        )
        assertEquals(WeftScrollTier.Idle, bus.readTier())

        bus.updateVelocity(800f, scrolling = true)
        assertEquals(WeftScrollTier.Slow, bus.readTier())

        bus.updateVelocity(2200f, scrolling = true)
        assertEquals(WeftScrollTier.FastFling, bus.readTier())

        // Stays FastFling inside hysteresis band [1200, 1800)
        bus.updateVelocity(1400f, scrolling = true)
        assertEquals(WeftScrollTier.FastFling, bus.readTier())

        bus.updateVelocity(900f, scrolling = true)
        assertEquals(WeftScrollTier.Slow, bus.readTier())

        bus.updateVelocity(0f, scrolling = false)
        assertEquals(WeftScrollTier.Idle, bus.readTier())
    }

    @Test
    fun lookaheadRangeClampsToTotalCount() {
        assertEquals(4 until 8, WeftLazyPrefetchHost.lookaheadRange(lastVisibleIndex = 3, totalCount = 8, aheadCount = 8))
        assertEquals(IntRange.EMPTY, WeftLazyPrefetchHost.lookaheadRange(lastVisibleIndex = 7, totalCount = 8, aheadCount = 8))
    }
}

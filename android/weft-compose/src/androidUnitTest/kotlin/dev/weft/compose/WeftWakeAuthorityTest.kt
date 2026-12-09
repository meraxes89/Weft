package dev.weft.compose

import dev.weft.telemetry.WeftTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeftWakeAuthorityTest {

    @Test
    fun idleParkDropsVsyncAndTelemetryRecordsZeroLeases() {
        WeftTelemetry.reset()
        val scheduler = FakeWeftFrameScheduler()
        val authority = WeftWakeAuthority(scheduler)

        var ticks = 0
        val lease = authority.createLease("test_shimmer") { ticks++ }

        assertEquals(0, authority.activeCount)
        assertFalse(scheduler.hasPendingCallback)

        lease.setActive(true)
        assertEquals(1, authority.activeCount)
        assertTrue(scheduler.hasPendingCallback)
        assertEquals(1, WeftTelemetry.snapshot().activeWakeLeases)

        // Dispatch 2 frames
        scheduler.fireNextFrame(16_666_666L)
        scheduler.fireNextFrame(33_333_332L)
        assertEquals(2, ticks)
        assertEquals(2L, WeftTelemetry.snapshot().totalFramesDrawn)

        // Park when paused/idle
        lease.setActive(false)
        assertEquals(0, authority.activeCount)
        assertFalse(lease.isActive)
        assertFalse(scheduler.hasPendingCallback)
        assertEquals(0, WeftTelemetry.snapshot().activeWakeLeases)
        assertEquals(1L, WeftTelemetry.snapshot().idleParkedWindows)
    }

    @Test
    fun multipleLeasesOnlyParkWhenLastLeaseReleases() {
        WeftTelemetry.reset()
        val scheduler = FakeWeftFrameScheduler()
        val authority = WeftWakeAuthority(scheduler)

        var ticksA = 0
        var ticksB = 0
        val leaseA = authority.createLease("a") { ticksA++ }
        val leaseB = authority.createLease("b") { ticksB++ }

        leaseA.setActive(true)
        leaseB.setActive(true)
        assertEquals(2, authority.activeCount)
        assertTrue(scheduler.hasPendingCallback)

        scheduler.fireNextFrame(10_000_000L)
        assertEquals(1, ticksA)
        assertEquals(1, ticksB)

        leaseA.release()
        assertEquals(1, authority.activeCount)
        assertTrue(leaseB.isActive)
        assertTrue(scheduler.hasPendingCallback)

        scheduler.fireNextFrame(20_000_000L)
        assertEquals(1, ticksA)
        assertEquals(2, ticksB)

        leaseB.release()
        assertEquals(0, authority.activeCount)
        assertFalse(scheduler.hasPendingCallback)
        assertEquals(0, WeftTelemetry.snapshot().activeWakeLeases)
    }
}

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
        assertEquals(0, scheduler.postedCount)

        lease.setActive(true)
        assertEquals(1, authority.activeCount)
        assertEquals(1, scheduler.postedCount)
        assertEquals(1, WeftTelemetry.snapshot().activeWakeLeases)

        // Dispatch 2 frames
        scheduler.dispatchFrame(16_666_666L)
        scheduler.dispatchFrame(33_333_332L)
        assertEquals(2, ticks)
        assertEquals(2L, WeftTelemetry.snapshot().totalFramesDrawn)

        // Park when paused/idle
        lease.setActive(false)
        assertEquals(0, authority.activeCount)
        assertFalse(lease.isActive)
        assertEquals(0, WeftTelemetry.snapshot().activeWakeLeases)
        assertEquals(1L, WeftTelemetry.snapshot().idleParkedWindows)

        // Dispatching any lingering callback must NOT run ticks or re-post
        val postsBefore = scheduler.postedCount
        scheduler.dispatchFrame(50_000_000L)
        assertEquals(2, ticks)
        assertEquals(postsBefore, scheduler.postedCount)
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

        scheduler.dispatchFrame(10_000_000L)
        assertEquals(1, ticksA)
        assertEquals(1, ticksB)

        leaseA.release()
        assertEquals(1, authority.activeCount)
        assertTrue(leaseB.isActive)

        scheduler.dispatchFrame(20_000_000L)
        assertEquals(1, ticksA)
        assertEquals(2, ticksB)

        leaseB.release()
        assertEquals(0, authority.activeCount)
        assertEquals(0, WeftTelemetry.snapshot().activeWakeLeases)
    }
}

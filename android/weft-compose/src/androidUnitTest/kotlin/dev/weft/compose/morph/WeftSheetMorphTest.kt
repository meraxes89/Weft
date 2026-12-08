package dev.weft.compose.morph

import dev.weft.WeftByteView
import dev.weft.WeftFloatView
import dev.weft.WeftIntView
import dev.weft.WeftSlotReader
import dev.weft.compose.FakeWeftFrameScheduler
import dev.weft.compose.WeftWakeAuthority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private object NoopSlotReader : WeftSlotReader {
    override fun claimNext(prevSlot: Int): Int = -1
    override fun releaseSlot(slot: Int) {}
    override fun slotProdTimestampNs(slot: Int): Long = 0L
    override fun floatView(slot: Int): WeftFloatView = throw UnsupportedOperationException()
    override fun intView(slot: Int): WeftIntView = throw UnsupportedOperationException()
    override fun byteView(slot: Int): WeftByteView = throw UnsupportedOperationException()
}

class WeftSheetMorphTest {

    @Test
    fun phaseStateMachineAcquiresAndReleasesWakeLeaseAndClearsSnapshot() {
        val scheduler = FakeWeftFrameScheduler()
        val authority = WeftWakeAuthority(scheduler)
        val controller = WeftSheetMorphController(NoopSlotReader, authority)

        assertEquals(WeftSheetPhase.Collapsed, controller.phase)
        assertEquals(0, authority.activeCount)
        assertFalse(scheduler.hasPendingCallback)

        controller.beginExpand(miniPlayerLayer = null)
        assertEquals(WeftSheetPhase.Morphing, controller.phase)
        assertEquals(1, authority.activeCount)
        assertTrue(scheduler.hasPendingCallback)

        controller.onSpringSettled(expanded = true)
        assertEquals(WeftSheetPhase.Expanded, controller.phase)
        assertEquals(0, authority.activeCount)
        assertFalse(scheduler.hasPendingCallback)

        var captureInvoked = false
        controller.beginCollapse {
            captureInvoked = true
            null
        }
        assertTrue(captureInvoked)
        assertEquals(WeftSheetPhase.Morphing, controller.phase)
        assertEquals(1, authority.activeCount)

        controller.onSpringSettled(expanded = false)
        assertEquals(WeftSheetPhase.Collapsed, controller.phase)
        assertEquals(0, authority.activeCount)
        assertNull(controller.expandedSnapshot)
    }
}

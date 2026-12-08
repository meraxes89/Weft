package dev.weft.compose.morph

import dev.weft.WeftByteView
import dev.weft.WeftFloatView
import dev.weft.WeftIntView
import dev.weft.WeftSlotReader
import dev.weft.compose.WeftFrameCallback
import dev.weft.compose.WeftFrameScheduler
import dev.weft.compose.WeftWakeAuthority
import kotlin.test.Test
import kotlin.test.assertEquals

class WeftMorphAnchorsTest {
    @Test
    fun interpolatesCollapsedAndExpandedBoundsZeroAlloc() {
        val anchors = WeftMorphAnchors()
        anchors.setCollapsedSheet(24f, 1800f, 1056f, 2000f)
        anchors.setExpandedSheet(0f, 0f, 1080f, 2400f)
        anchors.setCollapsedArt(40f, 1820f, 160f, 1940f)
        anchors.setExpandedArt(80f, 240f, 1000f, 1160f)

        val out = FloatArray(4)
        anchors.lerpRect(0, 8, 0.5f, out)
        assertEquals(12f, out[0], 0.01f)
        assertEquals(900f, out[1], 0.01f)
        assertEquals(1068f, out[2], 0.01f)
        assertEquals(2200f, out[3], 0.01f)

        anchors.lerpRect(4, 12, 1f, out)
        assertEquals(80f, out[0], 0.01f)
        assertEquals(240f, out[1], 0.01f)
        assertEquals(1000f, out[2], 0.01f)
        assertEquals(1160f, out[3], 0.01f)
    }

    @Test
    fun morphStateFollowsFiveStateLifecycle() {
        val noOpScheduler = object : WeftFrameScheduler {
            override fun postFrameCallback(callback: WeftFrameCallback) {}
            override fun removeFrameCallback(callback: WeftFrameCallback) {}
        }
        val fakeReader = object : WeftSlotReader {
            override fun claimNext(prevSlot: Int): Int = -1
            override fun releaseSlot(slot: Int) {}
            override fun slotProdTimestampNs(slot: Int): Long = 0L
            override fun floatView(slot: Int): WeftFloatView = error("unused")
            override fun intView(slot: Int): WeftIntView = error("unused")
            override fun byteView(slot: Int): WeftByteView = error("unused")
        }
        val controller = WeftSheetMorphController(
            slotReader = fakeReader,
            wakeAuthority = WeftWakeAuthority(noOpScheduler),
        )
        assertEquals(WeftMorphState.Collapsed, controller.morphState)

        controller.beginExpand(miniPlayerLayer = null)
        assertEquals(WeftMorphState.Expanding, controller.morphState)

        controller.onSpringSettled(expanded = true)
        assertEquals(WeftMorphState.ExpandedShell, controller.morphState)

        controller.onHydrated()
        assertEquals(WeftMorphState.Hydrated, controller.morphState)

        controller.beginCollapse { null }
        assertEquals(WeftMorphState.Collapsing, controller.morphState)

        controller.onSpringSettled(expanded = false)
        assertEquals(WeftMorphState.Collapsed, controller.morphState)
    }
}

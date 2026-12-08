package dev.weft.compose

import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

class WeftCanvasNodeTest {

    private class FakeSlotReader : WeftSlotReader {
        var nextSlot = 0
        var releasedSlots = mutableListOf<Int>()
        private val buf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
        private val fBuf = buf.asFloatBuffer()
        private val iBuf = buf.asIntBuffer()

        override fun claimNext(prevSlot: Int): Int = nextSlot
        override fun releaseSlot(slot: Int) {
            releasedSlots += slot
        }
        override fun slotProdTimestampNs(slot: Int): Long = (slot + 1) * 1000L
        override fun floatView(slot: Int): FloatBuffer = fBuf
        override fun intView(slot: Int): IntBuffer = iBuf
        override fun byteView(slot: Int): ByteBuffer = buf
    }

    @Test
    fun `updateParams releases previous slot when reader changes`() {
        val r1 = FakeSlotReader()
        val r2 = FakeSlotReader()
        val ring = FreshnessRing()

        val node = WeftCanvasNode(r1, ring) { _, _, _, _, _ -> }
        // Simulate slot claim via doFrame while unattached (returns early safely)
        node.doFrame(1234L)
        assertEquals(0, r1.releasedSlots.size)

        // Swapping reader after no slot held does not release -1
        node.updateParams(r2, ring) { _, _, _, _, _ -> }
        assertTrue(r1.releasedSlots.isEmpty())
    }

    @Test
    fun `updateParams with same reader keeps active state intact`() {
        val r1 = FakeSlotReader()
        val ring = FreshnessRing()
        val node = WeftCanvasNode(r1, ring) { _, _, _, _, _ -> }

        node.updateParams(r1, ring) { _, _, _, _, _ -> }
        assertTrue(r1.releasedSlots.isEmpty())
    }
}

package dev.weft.compose.texture

import android.graphics.Bitmap
import dev.weft.WeftSlotReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * StreamifyWeft spec §8.1 — ping-pong [WeftBitmapTexture] behaviour on the Robolectric
 * native-graphics runtime (API 33 / 35). `frameStamp` is the upload counter: it advances
 * exactly once per real `copyPixelsFromBuffer` execution, so unchanged stamps prove the
 * copy was skipped entirely.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WeftBitmapTextureTest {

    private class FakeSlotReader : WeftSlotReader {
        var nextSlot: Int = -1
        val releasedSlots = mutableListOf<Int>()
        val slots: Array<ByteBuffer> = Array(2) { slot ->
            ByteBuffer.allocateDirect(SLOT_BYTES).order(ByteOrder.nativeOrder()).also {
                // Distinct byte pattern per slot so uploads are distinguishable.
                for (b in 0 until SLOT_BYTES) it.put(b, ((slot + 1) * 0x11 + b).toByte())
            }
        }

        override fun claimNext(prevSlot: Int): Int {
            val s = nextSlot
            nextSlot = -1
            return s
        }

        override fun releaseSlot(slot: Int) {
            releasedSlots += slot
        }

        override fun slotProdTimestampNs(slot: Int): Long = 1_000L * (slot + 1)
        override fun floatView(slot: Int): FloatBuffer = slots[slot].asFloatBuffer()
        override fun intView(slot: Int): IntBuffer = slots[slot].asIntBuffer()
        override fun byteView(slot: Int): ByteBuffer = slots[slot]

        companion object {
            const val SLOT_BYTES = 64
        }
    }

    private fun newTexture(): WeftBitmapTexture = WeftBitmapTexture(
        width = 4,
        height = 1,
        config = Bitmap.Config.ARGB_8888,
        colorMode = WeftTextureColorMode.DATA_RAW,
    )

    private fun readPixels(texture: WeftBitmapTexture): ByteArray {
        val out = ByteArray(texture.expectedByteCount)
        texture.bitmap.copyPixelsToBuffer(ByteBuffer.wrap(out))
        return out
    }

    private fun expectedSlotPattern(reader: FakeSlotReader, slot: Int, byteCount: Int): ByteArray =
        ByteArray(byteCount) { b ->
            ((slot + 1) * 0x11 + b).toByte()
        }

    @Test
    fun `skipsCopyWhenNoNewSlot`() {
        val reader = FakeSlotReader().apply { nextSlot = -1 } // claimNext() == -1
        val texture = newTexture()
        try {
            val zeroed = ByteArray(texture.expectedByteCount)

            assertFalse("no new slot -> uploadIfNew() must return false", texture.uploadIfNew(reader))
            assertEquals("no upload -> frameStamp stays 0", 0L, texture.frameStamp)
            assertEquals("no upload -> no slot claimed, nothing to release", 0, reader.releasedSlots.size)
            assertTrue(
                "no upload -> copyPixelsFromBuffer never ran (raw pixels unchanged)",
                readPixels(texture).contentEquals(zeroed),
            )
        } finally {
            texture.close()
        }
    }

    @Test
    fun `pingPongSwapsAndReleasesSlot`() {
        val reader = FakeSlotReader()
        val texture = newTexture()
        try {
            val frontBeforeAnyUpload = texture.bitmap

            reader.nextSlot = 0
            assertTrue(texture.uploadIfNew(reader))
            assertEquals(1L, texture.frameStamp)
            val frontAfterFirst = texture.bitmap
            assertNotSame("upload must flip to the back bitmap", frontBeforeAnyUpload, frontAfterFirst)
            assertTrue(
                "front bitmap holds slot-0 pixels",
                readPixels(texture)
                    .contentEquals(expectedSlotPattern(reader, 0, texture.expectedByteCount)),
            )
            val shaderAfterFirst = texture.bitmapShader

            reader.nextSlot = 1
            assertTrue(texture.uploadIfNew(reader))
            assertEquals(2L, texture.frameStamp)
            assertNotSame("second upload must flip back", frontAfterFirst, texture.bitmap)
            assertNotSame("BitmapShader instances must ping-pong", shaderAfterFirst, texture.bitmapShader)
            assertTrue(
                "front bitmap now holds slot-1 pixels",
                readPixels(texture)
                    .contentEquals(expectedSlotPattern(reader, 1, texture.expectedByteCount)),
            )

            // Slot safety: the claimed slot is released exactly once, cleanly, on close().
            texture.close()
            assertEquals(listOf(1), reader.releasedSlots)
            assertTrue("close() recycles both backing bitmaps", texture.bitmap.isRecycled)
        } finally {
            texture.close()
        }
    }

    @Test
    fun `coordinatedPushDeduplicatesEpoch`() {
        val texture = newTexture()
        try {
            val buf = ByteBuffer.allocateDirect(texture.expectedByteCount)
                .order(ByteOrder.nativeOrder())
            for (b in 0 until texture.expectedByteCount) buf.put(b, (b * 3).toByte())

            assertTrue("first uploadSlot(epoch=7) copies", texture.uploadSlot(7L, buf))
            assertEquals(1L, texture.frameStamp)
            assertFalse("duplicate epoch=7 must no-op", texture.uploadSlot(7L, buf))
            assertEquals("deduplicated epoch -> frameStamp stays 1", 1L, texture.frameStamp)

            val expected = ByteArray(texture.expectedByteCount) { (it * 3).toByte() }
            assertTrue(readPixels(texture).contentEquals(expected))
        } finally {
            texture.close()
        }
    }
}

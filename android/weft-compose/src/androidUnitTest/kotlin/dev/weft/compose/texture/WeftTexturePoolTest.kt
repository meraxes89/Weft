package dev.weft.compose.texture

import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeImageBitmap(
    override val width: Int,
    override val height: Int,
) : ImageBitmap {
    override val colorSpace: ColorSpace get() = androidx.compose.ui.graphics.colorspace.ColorSpaces.Srgb
    override val config: ImageBitmapConfig get() = ImageBitmapConfig.Argb8888
    override val hasAlpha: Boolean get() = true
    override fun readPixels(buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int, bufferOffset: Int, stride: Int) {}
    override fun prepareToDraw() {}
}

class WeftTexturePoolTest {

    @Test
    fun clampsOversizedArtTo360PxAndGatesFastFling() = runBlocking {
        val pool = WeftTexturePool(maxBytes = 24L * 1024L * 1024L, maxSlotDimensionPx = 360)

        assertEquals(360 to 360, pool.clampDimensions(1080, 1080))
        assertEquals(360 to 180, pool.clampDimensions(1080, 540))
        assertEquals(200 to 200, pool.clampDimensions(200, 200))

        pool.setFlingGate(true)
        assertTrue(pool.isFlingGated)
        val gated = pool.acquireExact("cover_1", 1080, 1080) { w, h -> FakeImageBitmap(w, h) }
        assertNull(gated)

        pool.setFlingGate(false)
        val loaded = pool.acquireExact("cover_1", 1080, 1080) { w, h -> FakeImageBitmap(w, h) }
        assertNotNull(loaded)
        assertEquals(360, loaded!!.width)
        assertEquals(360, loaded.height)
    }

    @Test
    fun evictsLeastRecentlyUsedEntriesAboveMaxBytes() = runBlocking {
        // 360x360x4 = 518,400 bytes per entry -> maxBytes = 1,100,000 holds 2 entries.
        val pool = WeftTexturePool(maxBytes = 1_100_000L, maxSlotDimensionPx = 360)
        pool.acquireExact("k1", 360, 360) { w, h -> FakeImageBitmap(w, h) }
        pool.acquireExact("k2", 360, 360) { w, h -> FakeImageBitmap(w, h) }
        pool.acquireExact("k3", 360, 360) { w, h -> FakeImageBitmap(w, h) }

        assertNull(pool.getCached("k1"))
        assertNotNull(pool.getCached("k2"))
        assertNotNull(pool.getCached("k3"))
        assertTrue(pool.currentBytes <= 1_100_000L)
    }
}

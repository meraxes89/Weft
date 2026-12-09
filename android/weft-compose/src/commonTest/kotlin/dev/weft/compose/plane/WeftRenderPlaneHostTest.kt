package dev.weft.compose.plane

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WeftRenderPlaneHostTest {
    @Test
    fun quantizedAmbientSizeAlignsTo32PxAtQuarterScale() {
        val size = WeftRenderPlaneState.quantizedAmbientSize(1080, 2400)
        assertEquals(0, size.width % 32)
        assertEquals(0, size.height % 32)
        assertEquals(288, size.width)
        assertEquals(608, size.height)
    }

    @Test
    fun ambientCaptureRespects30HzInterval() {
        val state = WeftRenderPlaneState(minAmbientIntervalNs = 33_333_333L)
        assertTrue(state.shouldCaptureAmbient(0L))
        assertFalse(state.shouldCaptureAmbient(16_000_000L))
        assertTrue(state.shouldCaptureAmbient(34_000_000L))

        state.markAmbientDirty()
        assertTrue(state.shouldCaptureAmbient(35_000_000L))
    }
}

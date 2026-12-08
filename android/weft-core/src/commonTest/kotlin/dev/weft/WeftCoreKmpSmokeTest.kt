package dev.weft

import dev.weft.playhead.WeftPlayheadChannel
import dev.weft.playhead.WeftPlayheadExtrapolator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WeftCoreKmpSmokeTest {
    @Test
    fun slotChannel_and_playheadExtrapolator_workInCommonTest() {
        val channel = WeftPlayheadChannel(maxReaders = 2)
        val reader = channel.createReader()
        channel.publish(
            positionMs = 10_000L,
            durationMs = 180_000L,
            speed = 1.0f,
            isPlaying = true,
            prodTsNs = 1_000_000_000L,
        )
        val slot = reader.claimNext(-1)
        assertTrue(slot >= 0)
        val extrapolator = WeftPlayheadExtrapolator()
        val advanced = extrapolator.ingestSlot(
            buf = reader.byteView(slot),
            prodTsNs = reader.slotProdTimestampNs(slot),
            frameTimeNanos = 1_050_000_000L,
        )
        assertTrue(advanced)
        assertEquals(10_050.0, extrapolator.positionExactMs, 0.5)
        reader.releaseSlot(slot)
        channel.close()
    }
}

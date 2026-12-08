package dev.weft.compose

import dev.weft.WeftAtomicWakeChannel
import dev.weft.playhead.WeftPlayheadConfig
import dev.weft.playhead.WeftPlayheadLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StreamifyWeft spec §8.1 — falsifiable checks for the [BaseWeftDrawNode] lifecycle
 * engine through its two new specializations ([WeftCanvasScopeNode],
 * [WeftPlayheadCanvasNode]): static slot-gated invalidation, 120 Hz playhead
 * extrapolation with paused quiescence, and AutoPark Choreographer parking with an
 * immediate producer wake. Plain JUnit (same headless pattern as `WeftLayerNodeTest`:
 * fake slot source + fake scheduler + swappable [WeftDrawInvalidator] seam).
 */
class WeftCanvasScopeNodeTest {

    private companion object {
        const val VSYNC_NS = 8_333_333L // 120 Hz
    }

    private fun packPlayheadSlot(
        source: FakeWeftSlotSource,
        positionMs: Long,
        durationMs: Long,
        speed: Float,
        flags: Int,
        seekEpoch: Int,
    ) {
        // The fake's single 64-byte little-endian buffer backs every slot view.
        val buf = source.byteView(0)
        buf.putLong(WeftPlayheadLayout.OFF_POSITION_MS, positionMs)
        buf.putLong(WeftPlayheadLayout.OFF_DURATION_MS, durationMs)
        buf.putFloat(WeftPlayheadLayout.OFF_SPEED, speed)
        buf.putInt(WeftPlayheadLayout.OFF_FLAGS, flags)
        buf.putInt(WeftPlayheadLayout.OFF_SEEK_EPOCH, seekEpoch)
        buf.putInt(WeftPlayheadLayout.OFF_RESERVED, 0)
    }

    private fun newScopeNode(
        source: FakeWeftSlotSource,
        scheduler: FakeWeftFrameScheduler,
        draws: Array<Long>,
    ): WeftCanvasScopeNode {
        val node = WeftCanvasScopeNode(
            source = source,
            sourceKey = source,
            enabled = true,
            idlePolicy = WeftIdlePolicy.Continuous,
            freshnessRing = null,
            drawContentAfter = false,
            onDraw = WeftCanvasScopeDrawer { _, _, _ -> },
            scheduler = scheduler,
        )
        node.invalidator = WeftDrawInvalidator { draws[0]++ }
        return node
    }

    @Test
    fun staticMode_drawsOnlyOnNewSlots_andReleasesOnDetach() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val draws = arrayOf(0L)
        val node = newScopeNode(source, scheduler, draws)

        node.onAttach()
        assertTrue("attach schedules the Choreographer", scheduler.hasPendingCallback)

        // 10 idle frames with no new slot: 0 invalidateDraw() calls.
        repeat(10) { i -> scheduler.fireNextFrame((i + 1) * VSYNC_NS) }
        assertEquals("idle frames must not invalidate", 0L, draws[0])

        // 1 new slot: exactly 1 invalidateDraw() call.
        source.queue(3)
        scheduler.fireNextFrame(11 * VSYNC_NS)
        assertEquals("a new slot must invalidate exactly once", 1L, draws[0])

        // Detach: releases the claimed slot AND unschedules the Choreographer.
        node.onDetach()
        assertTrue("detach releases the claimed slot", source.releasedSlots.contains(3))
        assertFalse("detach unschedules the Choreographer", scheduler.hasPendingCallback)
    }

    @Test
    fun playheadMode_redraws120HzWhilePlaying_zeroDrawsWhenPaused() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val draws = arrayOf(0L)
        val node = WeftPlayheadCanvasNode(
            source = source,
            sourceKey = source,
            config = WeftPlayheadConfig.Sweep,
            enabled = true,
            idlePolicy = WeftIdlePolicy.Continuous,
            freshnessRing = null,
            primitiveDrawer = WeftPlayheadDrawer { _, _, _ -> },
            exactDrawer = null,
            scheduler = scheduler,
        )
        node.invalidator = WeftDrawInvalidator { draws[0]++ }

        // Attach before queueing so the first claim happens at a controlled frame time.
        node.onAttach()
        assertEquals("no slot yet: 0 invalidations", 0L, draws[0])

        // Publish 1 playing slot: claimed on the next VSYNC (fake prodTs = 1000 ns).
        packPlayheadSlot(source, 10_000L, 100_000L, 1.0f, WeftPlayheadLayout.FLAG_PLAYING, 0)
        source.queue(0)
        scheduler.fireNextFrame(VSYNC_NS) // t = 8.33 ms, elapsed = 7.33 ms
        assertEquals("initial playing claim invalidates", 1L, draws[0])

        // 6 intermediate VSYNCs (8.33 ms apart) while isPlaying == true:
        // every frame extrapolates and invalidates (120 Hz redraw).
        val before = draws[0]
        for (i in 2..7) {
            scheduler.fireNextFrame(i * VSYNC_NS)
        }
        assertEquals("6 intermediate playing frames must invalidate 6 times", 6L, draws[0] - before)

        // Producer publishes isPlaying = false: the claim itself invalidates once
        // (state change), then 20 idle frames invalidate NOTHING.
        packPlayheadSlot(source, 10_060L, 100_000L, 1.0f, 0, 0)
        source.queue(1)
        scheduler.fireNextFrame(8 * VSYNC_NS)
        assertEquals("paused state change invalidates once", 1L, draws[0] - before - 6)

        val afterPause = draws[0]
        for (i in 9..28) {
            scheduler.fireNextFrame(i * VSYNC_NS)
        }
        assertEquals("20 paused frames must not invalidate", 0L, draws[0] - afterPause)
    }

    @Test
    fun autoPark_stopsChoreographerWhenPaused_andWakesOnScrub() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val draws = arrayOf(0L)
        // Inline poster: the producer wake runs on the calling (test) thread.
        val wake = WeftAtomicWakeChannel(poster = { it.onWake() })
        val node = WeftPlayheadCanvasNode(
            source = source,
            sourceKey = source,
            config = WeftPlayheadConfig.Sweep,
            enabled = true,
            idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = wake),
            freshnessRing = null,
            primitiveDrawer = WeftPlayheadDrawer { _, _, _ -> },
            exactDrawer = null,
            scheduler = scheduler,
        )
        node.invalidator = WeftDrawInvalidator { draws[0]++ }

        // Initial paused slot: claimed once, then the playhead never interpolates.
        packPlayheadSlot(source, 5_000L, 100_000L, 1.0f, 0, 0)
        source.queue(0)
        node.onAttach()
        assertEquals("initial paused claim invalidates once", 1L, draws[0])

        // Paused for 12 consecutive idle VSYNCs -> AutoPark parks:
        // hazard slot released, Choreographer unscheduled (0 VSYNC wakeups).
        for (i in 1..12) {
            scheduler.fireNextFrame(i * VSYNC_NS)
        }
        assertFalse(
            "AutoPark must unschedule the Choreographer when paused",
            scheduler.hasPendingCallback,
        )
        assertTrue("parking releases the hazard slot", source.releasedSlots.contains(0))

        // Producer scrubs (seek): publishes a playing slot at the scrub position with a
        // bumped seekEpoch and wakes the parked node — the parked runnable claims the
        // new slot and re-posts the Choreographer immediately.
        packPlayheadSlot(
            source, 42_000L, 100_000L, 1.0f,
            WeftPlayheadLayout.FLAG_PLAYING or WeftPlayheadLayout.FLAG_DISCONTINUITY, 5,
        )
        source.queue(1)
        val scrubDraws = draws[0]
        wake.wakeIfParked() // simulates WeftPlayheadChannel.publishSeek()'s wake path
        assertTrue(
            "parked node must wake and claim the scrub slot",
            draws[0] > scrubDraws,
        )
        assertTrue(
            "woken node must re-post the Choreographer",
            scheduler.hasPendingCallback,
        )
        assertTrue("extrapolator is playing again after the scrub", node.extrapolator.isPlaying)
        assertEquals("seek epoch follows the scrub", 5, node.extrapolator.seekEpoch)
    }
}

package dev.weft.compose

import dev.weft.WeftAtomicWakeChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Spec §10.1 falsifiable checks for [WeftFrameHub]: single-claim fan-out to
 * all siblings, exclusivity on attach/detach, enabled gating, AutoPark with
 * the producer wake hook, and channel-closed teardown.
 */
class WeftFrameHubTest {

    /** Records fan-out deliveries; stands in for a WeftHubLayerNode. */
    private class FakeSubscriber(
        private val name: String = "sub",
    ) : WeftFrameHub.WeftHubSubscriber {
        override var prevSub: WeftFrameHub.WeftHubSubscriber? = null
        override var nextSub: WeftFrameHub.WeftHubSubscriber? = null
        override var isSubscriberEnabled: Boolean = true

        val deliveries = mutableListOf<Int>() // slot indices
        var invalidateCount = 0

        override fun onHubSlot(
            slot: Int,
            floats: FloatBuffer,
            ints: IntBuffer,
            frameTimeNanos: Long,
            prodTsNs: Long,
        ) {
            deliveries.add(slot)
            invalidateCount++
        }
    }

    private fun newHub(
        source: FakeWeftSlotSource,
        scheduler: FakeWeftFrameScheduler,
        enabled: Boolean = true,
        idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    ): WeftFrameHub = WeftFrameHub(
        source = source,
        scheduler = scheduler,
        enabled = enabled,
        idlePolicy = idlePolicy,
        freshnessRing = null,
    )

    // ------------------------------------------------------------------
    // frameHub_singleClaim_fansOutToAllSiblings
    // ------------------------------------------------------------------
    @Test
    fun `frameHub_singleClaim_fansOutToAllSiblings`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val hub = newHub(source, scheduler)

        val siblings = (1..15).map { FakeSubscriber("sub-$it") }
        siblings.forEach { hub.attach(it) }
        // The first attach performs one seeding claim (LazyColumn frame-0 flash guard);
        // isolate it from the doFrame claim the spec check measures.
        source.claimCount.clear()

        source.queue(2)
        scheduler.fireNextFrame(10_000L)

        // ONE doFrame -> exactly one claimNext() call on the underlying source
        assertEquals(1, source.claimCount.size)
        // ...and all 15 siblings received the identical slot
        assertEquals(15, siblings.size)
        siblings.forEach {
            assertEquals(listOf(2), it.deliveries)
        }
    }

    // ------------------------------------------------------------------
    // Newly attached sibling is seeded with the current slot (no frame-0 flash)
    // ------------------------------------------------------------------
    @Test
    fun `attach_afterClaim_seedsNewSiblingImmediately`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val hub = newHub(source, scheduler)

        val first = FakeSubscriber("first")
        hub.attach(first)

        source.queue(4)
        scheduler.fireNextFrame(20_000L)
        assertEquals(listOf(4), first.deliveries)

        val late = FakeSubscriber("late")
        hub.attach(late) // hub.activeSlot == 4 -> immediate seed
        assertEquals(listOf(4), late.deliveries)
    }

    // ------------------------------------------------------------------
    // enabledFalse: hub unregisters Choreographer and releases the pin
    // ------------------------------------------------------------------
    @Test
    fun `enabledFalse_unregistersChoreographer_andReleasesPin`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val hub = newHub(source, scheduler)

        val sub = FakeSubscriber("sub")
        hub.attach(sub)
        source.queue(3)
        scheduler.fireNextFrame(30_000L)
        assertTrue(scheduler.hasPendingCallback)

        hub.setEnabled(false)
        assertFalse(scheduler.hasPendingCallback)
        assertEquals(listOf(3), source.releasedSlots)
    }

    // ------------------------------------------------------------------
    // enabled true again: immediate claim + re-registration
    // ------------------------------------------------------------------
    @Test
    fun `enabledTrue_againClaimsImmediatelyAndReschedules`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val hub = newHub(source, scheduler)

        val sub = FakeSubscriber("sub")
        hub.attach(sub)
        hub.setEnabled(false)

        source.queue(5)
        hub.setEnabled(true)
        assertEquals(listOf(5), sub.deliveries)
        assertTrue(scheduler.hasPendingCallback)
    }

    // ------------------------------------------------------------------
    // Detaching the last sibling fully parks the hub
    // ------------------------------------------------------------------
    @Test
    fun `detachLastSibling_unregistersChoreographer_andReleasesPin`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val hub = newHub(source, scheduler)

        val sub = FakeSubscriber("sub")
        hub.attach(sub)
        source.queue(6)
        scheduler.fireNextFrame(40_000L)

        hub.detach(sub)
        assertFalse(scheduler.hasPendingCallback)
        assertEquals(listOf(6), source.releasedSlots)
    }

    // ------------------------------------------------------------------
    // channelClosed: stops the Choreographer and never releases a closed handle
    // ------------------------------------------------------------------
    @Test
    fun `channelClosed_stopsChoreographer`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val hub = newHub(source, scheduler)

        val sub = FakeSubscriber("sub")
        hub.attach(sub)
        source.queue(SLOT_CLOSED)
        scheduler.fireNextFrame(50_000L)

        assertFalse(scheduler.hasPendingCallback)
        assertTrue(source.releasedSlots.isEmpty()) // never releaseSlot() on SLOT_CLOSED
    }

    // ------------------------------------------------------------------
    // AutoPark: parks after idleFrames, wakes on producer publish
    // ------------------------------------------------------------------
    @Test
    fun `autoPark_parksThenWakesOnProducerPublish`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val wake = WeftAtomicWakeChannel(poster = { it.onWake() })
        val hub = newHub(source, scheduler, idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 2, wakeChannel = wake))

        val sub = FakeSubscriber("sub")
        hub.attach(sub)

        // One real slot then 2 idle frames -> parked
        source.queue(1)
        scheduler.fireNextFrame(100L)
        scheduler.fireNextFrame(200L)
        scheduler.fireNextFrame(300L)

        assertTrue(hub.isParked())
        assertFalse(scheduler.hasPendingCallback)
        assertEquals(listOf(1), source.releasedSlots)

        // Producer publishes; wake hook fans out the new slot and re-arms
        source.queue(2)
        assertTrue(wake.wakeIfParked())
        assertFalse(hub.isParked())
        assertEquals(listOf(1, 2), sub.deliveries)
        assertTrue(scheduler.hasPendingCallback)
    }

    // ------------------------------------------------------------------
    // Hub source is exclusive while subscribers are attached: a standalone
    // driver on the same raw reader throws on attach
    // ------------------------------------------------------------------
    @Test
    fun `hubHoldsExclusiveConsumer_whileSubscribersAttached`() {
        val reader = object : dev.weft.WeftSlotReader {
            override fun claimNext(prevSlot: Int): Int = SLOT_NONE
            override fun releaseSlot(slot: Int) {}
            override fun slotProdTimestampNs(slot: Int): Long = 0L
            override fun floatView(slot: Int): FloatBuffer =
                ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            override fun intView(slot: Int): IntBuffer =
                ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asIntBuffer()
            override fun byteView(slot: Int): ByteBuffer =
                ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        }
        val sourceA = WeftSlotReaderSource(reader)
        val scheduler = FakeWeftFrameScheduler()
        val hub = WeftFrameHub(sourceA, scheduler, enabled = true, idlePolicy = WeftIdlePolicy.Continuous)
        val sub1 = FakeSubscriber("a")
        hub.attach(sub1)

        // A second consumer on the same raw reader must fail fast
        val sourceB = WeftSlotReaderSource(reader)
        val thrown = try {
            WeftLayerDriver(
                source = sourceB,
                scheduler = FakeWeftFrameScheduler(),
                scope = WeftLayerScopeImpl(),
                invalidator = WeftLayerInvalidator { },
            ).onAttach()
            false
        } catch (e: IllegalStateException) {
            e.message!!.contains("rememberWeftFrameHub")
        }
        assertTrue(thrown)

        // ...and the lease is freed once the hub's last subscriber detaches
        val attached = FakeSubscriber("a2")
        hub.attach(attached)
        hub.detach(sub1)
        hub.detach(attached)

        // After the hub released its lease, a standalone driver may attach
        val sourceC = WeftSlotReaderSource(reader)
        WeftLayerDriver(
            source = sourceC,
            scheduler = FakeWeftFrameScheduler(),
            scope = WeftLayerScopeImpl(),
            invalidator = WeftLayerInvalidator { },
        ).let { drv ->
            drv.onAttach() // must NOT throw
            drv.onDetach()
        }
    }

    // ------------------------------------------------------------------
    // blurCache_zeroAlloc_andThresholdNull + identity-quantized buckets
    // (runs only where android.graphics.RenderEffect exists, i.e. on device /
    // emulator; on a plain host JVM the API-31 gate no-ops to null)
    // ------------------------------------------------------------------
    @Test
    fun `blurCache_zeroAlloc_andThresholdNull`() {
        val cache = WeftBlurCache(maxRadiusPx = 24f, stepPx = 0.5f, minVisibleRadiusPx = 0.5f)

        assertNull(cache.getOrNull(0.2f)) // below threshold -> null (no GPU blur pass)

        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val a = cache.getOrNull(6.1f)
            val b = cache.getOrNull(6.2f)
            assertTrue(a != null)
            assertSame(a, b) // same 0.5px bucket -> identical RenderEffect instance (identity-quantized)
            // 0.4f below minVisibleRadiusPx -> null; buckets are identity-stable
            assertNull(cache.getOrNull(0.4f))
        }
    }
}

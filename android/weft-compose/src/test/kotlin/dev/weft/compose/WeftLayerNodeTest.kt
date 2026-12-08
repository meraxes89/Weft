package dev.weft.compose

import android.view.Choreographer
import dev.weft.FreshnessRing
import dev.weft.WeftAtomicWakeChannel
import dev.weft.WeftSlotReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Deterministic slot source mirroring the `WeftHazardReader` contract:
 * a queued list of claim results (consumed one per claimNext call) plus
 * per-slot buffers and release tracking. `SLOT_CLOSED` (-2) closes the
 * channel like the C11 kernel's freed-arena sentinel.
 */
internal class FakeWeftSlotSource : WeftSlotSource {
    private val pending = ArrayDeque<Int>()
    val releasedSlots = mutableListOf<Int>()
    val claimCount = mutableListOf<Int>()

    private val buf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
    private val fBuf = buf.asFloatBuffer()
    private val iBuf = buf.asIntBuffer()

    fun queue(vararg slots: Int) {
        pending.addAll(slots.toList())
    }

    override fun claimNext(prevSlot: Int): Int {
        claimCount.add(prevSlot)
        return if (pending.isEmpty()) SLOT_NONE else pending.removeFirst()
    }

    override fun releaseSlot(slot: Int) {
        releasedSlots.add(slot)
    }

    override fun slotProdTimestampNs(slot: Int): Long = (slot + 1) * 1000L
    override fun floatView(slot: Int): FloatBuffer = fBuf
    override fun intView(slot: Int): IntBuffer = iBuf
    override fun byteView(slot: Int): ByteBuffer = buf
}

/** Records post/remove calls so tests can assert registration state. */
internal class FakeWeftFrameScheduler : WeftFrameScheduler {
    val posted = mutableListOf<Choreographer.FrameCallback>()
    private val removed = mutableListOf<Choreographer.FrameCallback>()

    val hasPendingCallback: Boolean
        get() = posted.isNotEmpty()

    override fun postFrameCallback(callback: Choreographer.FrameCallback) {
        posted.add(callback)
    }

    override fun removeFrameCallback(callback: Choreographer.FrameCallback) {
        posted.removeAll { it === callback }
    }

    fun fireNextFrame(frameTimeNanos: Long) {
        val cb = posted.removeAt(0)
        removed.add(cb)
        cb.doFrame(frameTimeNanos)
    }
}

/**
 * Spec §10.1 falsifiable checks for the standalone [WeftLayerNode] driver
 * (`WeftLayerDriver`), mirroring `WeftCanvasNodeTest`'s plain-JUnit pattern.
 */
class WeftLayerNodeTest {

    private class TestHarness(
        val source: FakeWeftSlotSource,
        val scheduler: FakeWeftFrameScheduler,
        val driver: WeftLayerDriver,
        val scope: WeftLayerScopeImpl,
    )

    private fun harness(
        idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    ): TestHarness {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val scope = WeftLayerScopeImpl()
        val driver = WeftLayerDriver(
            source = source,
            scheduler = scheduler,
            scope = scope,
            invalidator = WeftLayerInvalidator { },
            idlePolicy = idlePolicy,
        )
        return TestHarness(source, scheduler, driver, scope)
    }

    // ------------------------------------------------------------------
    // invalidateLayer_onlyFires_onNewSlot
    // ------------------------------------------------------------------
    @Test
    fun `invalidateLayer_onlyFires_onNewSlot`() {
        val h = harness()
        h.driver.onAttach() // queues claim on attach (enabled default true)
        // Attach performs an immediate claim: no slot queued -> SLOT_NONE, no invalidate.
        h.source.queue(0)
        h.scheduler.fireNextFrame(1000L) // doFrame: claim slot 0 -> invalidate #1
        val afterFirst = h.driver.invalidateCount

        // 10 idle frames: claimNext returns SLOT_NONE each time
        repeat(10) { h.scheduler.fireNextFrame(2000L + it) }
        assertEquals(afterFirst, h.driver.invalidateCount)
        assertEquals(1L, h.driver.invalidateCount)
    }

    // ------------------------------------------------------------------
    // activeSlot_released_onDetach
    // ------------------------------------------------------------------
    @Test
    fun `activeSlot_released_onDetach`() {
        val h = harness()
        h.source.queue(3)
        h.driver.onAttach()
        assertEquals(3, h.driver.activeSlot)
        assertTrue(h.scheduler.hasPendingCallback)

        h.driver.onDetach()
        assertEquals(listOf(3), h.source.releasedSlots)
        assertEquals(SLOT_NONE, h.driver.activeSlot)
        assertFalse(h.scheduler.hasPendingCallback)
    }

    // ------------------------------------------------------------------
    // activeSlot_released_onReaderSwap
    // ------------------------------------------------------------------
    @Test
    fun `activeSlot_released_onReaderSwap`() {
        val readerA = FakeWeftSlotSource()
        val readerB = FakeWeftSlotSource()
        readerA.queue(2)
        val scheduler = FakeWeftFrameScheduler()
        val scopeA = WeftLayerScopeImpl()
        var count = 0L
        val driver = WeftLayerDriver(
            source = readerA,
            scheduler = scheduler,
            scope = scopeA,
            invalidator = WeftLayerInvalidator { count++ },
        )
        driver.onAttach()
        assertEquals(2, driver.activeSlot)

        readerB.queue(5)
        driver.updateConfig(
            newSource = readerB,
            newEnabled = true,
            newIdlePolicy = WeftIdlePolicy.Continuous,
            newFreshnessRing = null,
            newBlock = {},
        )
        assertEquals(listOf(2), readerA.releasedSlots)
        // Reader B claimed immediately (synchronous claim on swap)
        assertEquals(5, driver.activeSlot)
    }

    // ------------------------------------------------------------------
    // enabledFalse_unregistersChoreographer_andReleasesPin
    // ------------------------------------------------------------------
    @Test
    fun `enabledFalse_unregistersChoreographer_andReleasesPin`() {
        val h = harness()
        h.source.queue(4)
        h.driver.onAttach()
        assertEquals(4, h.driver.activeSlot)

        h.driver.updateConfig(
            newSource = null,
            newEnabled = false,
            newIdlePolicy = WeftIdlePolicy.Continuous,
            newFreshnessRing = null,
            newBlock = {},
        )
        assertFalse(h.scheduler.hasPendingCallback)
        assertEquals(listOf(4), h.source.releasedSlots)
        assertEquals(SLOT_NONE, h.driver.activeSlot)
    }

    // ------------------------------------------------------------------
    // channelClosed_stopsChoreographer
    // ------------------------------------------------------------------
    @Test
    fun `channelClosed_stopsChoreographer`() {
        val h = harness()
        h.driver.onAttach()
        h.source.queue(SLOT_CLOSED)
        h.scheduler.fireNextFrame(5000L)

        assertFalse(h.scheduler.hasPendingCallback)
        assertEquals(SLOT_NONE, h.driver.activeSlot)
        assertTrue(h.source.releasedSlots.isEmpty()) // never releaseSlot() on SLOT_CLOSED
    }

    // ------------------------------------------------------------------
    // channelClosed_onImmediateClaim_stopsChoreographer
    // ------------------------------------------------------------------
    @Test
    fun `channelClosed_onImmediateClaim_stopsChoreographer`() {
        val h = harness()
        h.source.queue(SLOT_CLOSED)
        h.driver.onAttach() // immediate claim path sees SLOT_CLOSED
        assertFalse(h.scheduler.hasPendingCallback)
        assertEquals(SLOT_NONE, h.driver.activeSlot)
    }

    // ------------------------------------------------------------------
    // autoPark parks after idleFrames and wakes on producer publish
    // ------------------------------------------------------------------
    @Test
    fun `autoPark_parksAndWakesOnProducerPublish`() {
        val wakeChannel = WeftAtomicWakeChannel(poster = { it.run() }) // inline poster for tests
        val h = harness(idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 3, wakeChannel = wakeChannel))
        h.driver.onAttach()

        // One real slot then idle frames
        h.source.queue(0)
        h.scheduler.fireNextFrame(100L)
        assertFalse(h.driver.isParked())

        // 3 idle frames -> park on the 3rd
        h.scheduler.fireNextFrame(200L)
        h.scheduler.fireNextFrame(300L)
        h.scheduler.fireNextFrame(400L)
        assertTrue(h.driver.isParked())
        assertFalse(h.scheduler.hasPendingCallback)
        // Parked releases the active hazard pin
        assertTrue(h.source.releasedSlots.contains(0))

        // Producer publishes after park: wake hook fires, claims new slot, re-arms Choreographer
        h.source.queue(1)
        wakeChannel.wakeIfParked()
        assertFalse(h.driver.isParked())
        assertEquals(1, h.driver.activeSlot)
        assertTrue(h.scheduler.hasPendingCallback)
    }

    // ------------------------------------------------------------------
    // slot safety: claimed slot never released on SLOT_CLOSED path
    // ------------------------------------------------------------------
    @Test
    fun `updateConfig_blockChange_reappliesOnce`() {
        val h = harness()
        h.source.queue(6)
        h.driver.onAttach()
        val before = h.driver.invalidateCount

        h.driver.updateConfig(
            newSource = null,
            newEnabled = true,
            newIdlePolicy = WeftIdlePolicy.Continuous,
            newFreshnessRing = null,
            newBlock = { translationX = 10f },
        )
        assertEquals(before + 1L, h.driver.invalidateCount)
    }

    // ------------------------------------------------------------------
    // enabled toggle true -> false -> true re-claims synchronously
    // ------------------------------------------------------------------
    @Test
    fun `enabledTrueAfterFalse_claimsImmediately`() {
        val h = harness()
        h.driver.onAttach()
        h.driver.updateConfig(
            newSource = null,
            newEnabled = false,
            newIdlePolicy = WeftIdlePolicy.Continuous,
            newFreshnessRing = null,
            newBlock = {},
        )
        h.source.queue(7)
        h.driver.updateConfig(
            newSource = null,
            newEnabled = true,
            newIdlePolicy = WeftIdlePolicy.Continuous,
            newFreshnessRing = null,
            newBlock = {},
        )
        assertEquals(7, h.driver.activeSlot)
        assertTrue(h.scheduler.hasPendingCallback)
    }

    // ------------------------------------------------------------------
    // Exclusive consumer guard: second attach on the same raw reader throws
    // ------------------------------------------------------------------
    @Test
    fun `exclusiveConsumerGuard_throwsOnRawReaderSharing`() {
        val reader = FakeRealSlotReader()
        val sourceA = WeftSlotReaderSource(reader)
        val schedulerA = FakeWeftFrameScheduler()
        val driverA = WeftLayerDriver(
            source = sourceA,
            scheduler = schedulerA,
            scope = WeftLayerScopeImpl(),
            invalidator = WeftLayerInvalidator { },
        )
        driverA.onAttach() // retains lease on `reader`

        val sourceB = WeftSlotReaderSource(reader)
        val driverB = WeftLayerDriver(
            source = sourceB,
            scheduler = FakeWeftFrameScheduler(),
            scope = WeftLayerScopeImpl(),
            invalidator = WeftLayerInvalidator { },
        )
        val thrown = try {
            driverB.onAttach()
            false
        } catch (e: IllegalStateException) {
            assertTrue(
                "guard message must direct callers to WeftFrameHub, was: ${e.message}",
                e.message!!.contains("rememberWeftFrameHub")
            )
            true
        }
        assertTrue(thrown)
    }

    /** Minimal real-reader stand-in: a raw WeftSlotReader is any user class. */
    private class FakeRealSlotReader : WeftSlotReader {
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
}

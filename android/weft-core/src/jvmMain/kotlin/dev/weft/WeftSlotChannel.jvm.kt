package dev.weft

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray

internal actual fun weftDefaultMainPoster(): (WeftWakeCallback) -> Unit = { cb -> cb.onWake() }

/**
 * Pure-JVM 8-slot lock-free hazard-pin channel backed by pre-mapped DirectByteBuffers.
 * Mirrors C11 `fanout_hp.{h,c}` semantics for Desktop JVM / KMP tests with 0 B/frame reads.
 */
public actual class WeftSlotChannel actual constructor(
    private val slotBytes: Int,
    private val maxReaders: Int,
) : AutoCloseable {

    init {
        require(slotBytes > 0) { "slotBytes must be > 0" }
        require(maxReaders in 1..MAX_READERS) { "maxReaders must be in 1..$MAX_READERS" }
    }

    private val rawBufs = Array(SLOT_COUNT) {
        ByteBuffer.allocateDirect(slotBytes).order(ByteOrder.nativeOrder())
    }
    private val intViews = Array(SLOT_COUNT) { rawBufs[it].asIntBuffer() }
    private val floatViews = Array(SLOT_COUNT) { rawBufs[it].asFloatBuffer() }
    private val prodTs = AtomicLongArray(SLOT_COUNT)
    private val pins = AtomicIntegerArray(MAX_READERS).apply {
        for (i in 0 until MAX_READERS) set(i, -1)
    }
    private val readerActive = AtomicIntegerArray(MAX_READERS)
    private val closed = AtomicBoolean(false)

    private val latestSeq = AtomicInteger(-1)
    private var writeSlot = 0

    public actual fun createReader(): WeftSlotReader {
        check(!closed.get()) { "WeftSlotChannel is closed" }
        for (id in 0 until maxReaders) {
            if (readerActive.compareAndSet(id, 0, 1)) {
                return JvmSlotReader(id)
            }
        }
        error("Max $maxReaders concurrent readers exceeded")
    }

    public actual fun acquireWriteSlot(): Int = writeSlot

    public actual fun floatView(slot: Int): WeftFloatView = floatViews[slot]
    public actual fun intView(slot: Int): WeftIntView = intViews[slot]
    public actual fun byteView(slot: Int): WeftByteView = rawBufs[slot]

    public actual fun publishAndNext(prodTsNs: Long, payloadBytes: Int): Int {
        check(!closed.get()) { "WeftSlotChannel is closed" }
        val published = writeSlot
        prodTs.set(published, prodTsNs)
        latestSeq.set(published)

        // Pick next unpinned slot != published
        var next = (published + 1) and SLOT_MASK
        for (attempt in 0 until SLOT_COUNT) {
            val candidate = (published + 1 + attempt) and SLOT_MASK
            if (!isSlotPinned(candidate)) {
                next = candidate
                break
            }
        }
        writeSlot = next
        return next
    }

    private fun isSlotPinned(slot: Int): Boolean {
        for (id in 0 until maxReaders) {
            if (readerActive.get(id) != 0 && pins.get(id) == slot) return true
        }
        return false
    }

    actual override fun close() {
        closed.set(true)
    }

    private inner class JvmSlotReader(private val readerId: Int) : WeftSlotReader, AutoCloseable {
        private val byteViews = Array(SLOT_COUNT) {
            rawBufs[it].duplicate().order(ByteOrder.nativeOrder())
        }
        private var lastClaimed = -1

        override fun claimNext(prevSlot: Int): Int {
            if (closed.get()) return -2
            val latest = latestSeq.get()
            if (latest < 0 || latest == lastClaimed) return -1
            pins.set(readerId, latest)
            val recheck = latestSeq.get()
            lastClaimed = recheck
            if (recheck != latest) pins.set(readerId, recheck)
            return recheck
        }

        override fun releaseSlot(slot: Int) {
            pins.set(readerId, -1)
        }

        override fun slotProdTimestampNs(slot: Int): Long =
            if (slot < 0) 0L else prodTs.get(slot)

        override fun floatView(slot: Int): FloatBuffer = floatViews[slot]
        override fun intView(slot: Int): IntBuffer = intViews[slot]
        override fun byteView(slot: Int): ByteBuffer = byteViews[slot]

        override fun close() {
            pins.set(readerId, -1)
            readerActive.set(readerId, 0)
        }
    }

    private companion object {
        const val SLOT_COUNT = 8
        const val SLOT_MASK = SLOT_COUNT - 1
        const val MAX_READERS = 6
    }
}

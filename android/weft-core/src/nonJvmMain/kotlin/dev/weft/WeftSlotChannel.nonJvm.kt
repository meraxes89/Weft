package dev.weft

/**
 * Pre-allocated 8-slot channel over ByteArray views for non-JVM targets (iOS / WasmJS).
 */
public actual class WeftSlotChannel actual constructor(
    private val slotBytes: Int,
    private val maxReaders: Int,
) : AutoCloseable {

    init {
        require(slotBytes > 0) { "slotBytes must be > 0" }
        require(maxReaders in 1..MAX_READERS) { "maxReaders must be in 1..$MAX_READERS" }
    }

    private val byteViews = Array(SLOT_COUNT) { createWeftByteView(ByteArray(slotBytes)) }
    private val intViews = Array(SLOT_COUNT) { createWeftIntView(byteViews[it]) }
    private val floatViews = Array(SLOT_COUNT) { createWeftFloatView(byteViews[it]) }
    private val prodTs = LongArray(SLOT_COUNT)
    private val pins = IntArray(MAX_READERS) { -1 }
    private val readerActive = BooleanArray(MAX_READERS)
    private var closed = false
    private val latestSeq = WeftAtomicInt(-1)
    private var writeSlot = 0

    public actual fun createReader(): WeftSlotReader {
        check(!closed) { "WeftSlotChannel is closed" }
        for (id in 0 until maxReaders) {
            if (!readerActive[id]) {
                readerActive[id] = true
                return NonJvmSlotReader(id)
            }
        }
        error("Max $maxReaders concurrent readers exceeded")
    }

    public actual fun acquireWriteSlot(): Int = writeSlot

    public actual fun floatView(slot: Int): WeftFloatView = floatViews[slot]
    public actual fun intView(slot: Int): WeftIntView = intViews[slot]
    public actual fun byteView(slot: Int): WeftByteView = byteViews[slot]

    public actual fun publishAndNext(prodTsNs: Long, payloadBytes: Int): Int {
        check(!closed) { "WeftSlotChannel is closed" }
        val published = writeSlot
        prodTs[published] = prodTsNs
        latestSeq.set(published)
        var next = (published + 1) and SLOT_MASK
        for (attempt in 0 until SLOT_COUNT) {
            val candidate = (published + 1 + attempt) and SLOT_MASK
            var pinned = false
            for (id in 0 until maxReaders) {
                if (readerActive[id] && pins[id] == candidate) {
                    pinned = true
                    break
                }
            }
            if (!pinned) {
                next = candidate
                break
            }
        }
        writeSlot = next
        return next
    }

    actual override fun close() {
        closed = true
    }

    private inner class NonJvmSlotReader(private val readerId: Int) : WeftSlotReader, AutoCloseable {
        private var lastClaimed = -1

        override fun claimNext(prevSlot: Int): Int {
            if (closed) return -2
            val latest = latestSeq.get()
            if (latest < 0 || latest == lastClaimed) return -1
            pins[readerId] = latest
            lastClaimed = latest
            return latest
        }

        override fun releaseSlot(slot: Int) {
            pins[readerId] = -1
        }

        override fun slotProdTimestampNs(slot: Int): Long =
            if (slot < 0) 0L else prodTs[slot]

        override fun floatView(slot: Int): WeftFloatView = floatViews[slot]
        override fun intView(slot: Int): WeftIntView = intViews[slot]
        override fun byteView(slot: Int): WeftByteView = byteViews[slot]

        override fun close() {
            pins[readerId] = -1
            readerActive[readerId] = false
        }
    }

    private companion object {
        const val SLOT_COUNT = 8
        const val SLOT_MASK = SLOT_COUNT - 1
        const val MAX_READERS = 6
    }
}

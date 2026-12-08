package dev.weft

/**
 * Zero-allocation reader contract for Weft channels.
 * All views are pre-mapped at init; [claimNext] and [slotProdTimestampNs]
 * execute zero-alloc reads across all KMP targets (C11 @CriticalNative on Android).
 */
public interface WeftSlotReader {
    public fun claimNext(prevSlot: Int): Int
    public fun releaseSlot(slot: Int)
    public fun slotProdTimestampNs(slot: Int): Long
    public fun floatView(slot: Int): WeftFloatView
    public fun intView(slot: Int): WeftIntView
    public fun byteView(slot: Int): WeftByteView
}

/**
 * Fixed 256-slot LongArray ring joining frame timestamps with
 * FrameMetrics / latch timestamps for zero-allocation producer->latch freshness.
 * Stride = 4 longs: [frameTimeNanos, prodTsNs, claimMonoNs, validFlag].
 */
public class FreshnessRing {
    private val data = LongArray(CAP * STRIDE)
    private var cursor = 0

    public fun record(frameTimeNanos: Long, prodTsNs: Long, claimMonoNs: Long) {
        val base = (cursor and MASK) * STRIDE
        data[base] = frameTimeNanos
        data[base + 1] = prodTsNs
        data[base + 2] = claimMonoNs
        data[base + 3] = 1L
        cursor++
    }

    /**
     * Scan backward <= 16 entries for [vsyncTs]. Returns true if matched and
     * writes [prodTsNs, claimMonoNs] into [outPair] (length >= 2).
     */
    public fun matchRecent(vsyncTs: Long, outPair: LongArray): Boolean {
        val head = cursor - 1
        val limit = if (head >= 15) 16 else (head + 1)
        for (offset in 0 until limit) {
            val idx = ((head - offset) and MASK) * STRIDE
            if (data[idx + 3] == 1L && data[idx] == vsyncTs) {
                outPair[0] = data[idx + 1]
                outPair[1] = data[idx + 2]
                data[idx + 3] = 0L
                return true
            }
        }
        return false
    }

    public fun reset() {
        cursor = 0
        for (i in data.indices) data[i] = 0L
    }

    public companion object {
        public const val CAP: Int = 256
        private const val MASK = CAP - 1
        private const val STRIDE = 4
    }
}

/**
 * Cross-platform lock-free 8-slot hazard-pin channel (C11 NDK on Android,
 * pure-JVM DirectByteBuffer ring on Desktop JVM, pre-allocated ByteArray ring on iOS/WasmJS).
 */
public expect class WeftSlotChannel(
    slotBytes: Int,
    maxReaders: Int = 4,
) : AutoCloseable {
    public fun createReader(): WeftSlotReader
    public fun acquireWriteSlot(): Int
    public fun floatView(slot: Int): WeftFloatView
    public fun intView(slot: Int): WeftIntView
    public fun byteView(slot: Int): WeftByteView
    public fun publishAndNext(prodTsNs: Long = weftNanoTime(), payloadBytes: Int): Int
    override fun close()
}

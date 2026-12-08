package dev.weft

import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Zero-allocation reader contract for [dev.weft.compose.WeftCanvasNode].
 * All views are pre-mapped at init; [claimNext] and [slotProdTimestampNs]
 * execute zero-alloc primitive JNI transitions (@CriticalNative on API 34+).
 */
interface WeftSlotReader {
    fun claimNext(prevSlot: Int): Int
    fun releaseSlot(slot: Int)
    fun slotProdTimestampNs(slot: Int): Long
    fun floatView(slot: Int): FloatBuffer
    fun intView(slot: Int): IntBuffer

    /**
     * Returns a pre-mapped native-order direct [ByteBuffer] backed directly by slot
     * [slot]'s native C11 memory arena (0 B/frame: views are duplicated once at reader
     * construction and reused).
     *
     * Each [WeftSlotReader] owns independent duplicate view instances, so mutating
     * `position`/`limit` (e.g. for `Bitmap.copyPixelsFromBuffer`) never races with other
     * readers on the same channel. Do NOT retain references across [releaseSlot].
     *
     * Pixel layout contract (little-endian ARM64, `ARGB_8888`, 4 B/pixel):
     *
     * | Config | B/pixel | Byte order in this buffer | Packed Int (`intView`, LE) | Use |
     * | :-- | :--: | :-- | :-- | :-- |
     * | `ARGB_8888` | 4 | `[R, G, B, A]` | `(A shl 24) or (B shl 16) or (G shl 8) or R` (`0xAABBGGRR`) | 4-channel FFT / LUT rows |
     * | `ALPHA_8` | 1 | `[A]` | 4 packed pixels per `Int` | single-channel spectrum / mask |
     * | `RGB_565` | 2 | `[lo, hi]` (R5G6B5) | 2 pixels per `Int` | compact gradient LUT |
     *
     * **Producer warning:** Android `Bitmap.copyPixelsFromBuffer` for `ARGB_8888` expects
     * **RGBA byte order (`0xAABBGGRR` on ARM64)**, NOT Android's `Color.argb`
     * (`0xAARRGGBB`). Producers packing 4 metrics per bin into an `IntBuffer` MUST pack
     * `R` in bits `0..7`, `G` in `8..15`, `B` in `16..23`, and `A` in `24..31`.
     */
    fun byteView(slot: Int): ByteBuffer
}

/**
 * Fixed 256-slot LongArray ring joining Choreographer frameTimeNanos with
 * FrameMetrics.VSYNC_TIMESTAMP for zero-allocation producer->latch freshness.
 * Stride = 4 longs: [frameTimeNanos, prodTsNs, claimMonoNs, validFlag].
 */
class FreshnessRing {
    private val data = LongArray(CAP * STRIDE)
    private var cursor = 0

    fun record(frameTimeNanos: Long, prodTsNs: Long, claimMonoNs: Long) {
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
    fun matchRecent(vsyncTs: Long, outPair: LongArray): Boolean {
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

    fun reset() {
        cursor = 0
        for (i in data.indices) data[i] = 0L
    }

    companion object {
        const val CAP = 256
        private const val MASK = CAP - 1
        private const val STRIDE = 4
    }
}

/**
 * Pre-mapped zero-copy Triad slot accessor wrapping a native [Weft] instance.
 */
class WeftTriadSlotChannel(private val weft: Weft) : WeftSlotReader {
    private val handle: Long = weft.nativeHandle
    private val useCritical: Boolean = Build.VERSION.SDK_INT >= 34 && handle != 0L && TriadNative.isLoaded

    private val rawBufs: Array<ByteBuffer>
    private val intViews: Array<IntBuffer>
    private val floatViews: Array<FloatBuffer>
    private val byteViews: Array<ByteBuffer>

    init {
        require(handle != 0L && TriadNative.isLoaded) {
            "WeftTriadSlotChannel requires native libweft_core.so"
        }
        rawBufs = Array(3) { slot ->
            val b = TriadNative.triadSlotBuffer(handle, slot)
                ?: error("Failed to map Triad slot $slot")
            b.order(ByteOrder.nativeOrder())
        }
        intViews = Array(3) { slot -> rawBufs[slot].asIntBuffer() }
        floatViews = Array(3) { slot -> rawBufs[slot].asFloatBuffer() }
        // Per-channel duplicate byte views (independent cursor state, 0 B/frame reads).
        byteViews = Array(3) { slot -> rawBufs[slot].duplicate().order(ByteOrder.nativeOrder()) }
    }

    fun currentWriteSlot(): Int =
        if (useCritical) CriticalNativeBridge.triadCurWriteSlot(handle)
        else TriadNative.triadCurWriteSlot(handle)

    fun writeIntView(slot: Int): IntBuffer = intViews[slot]

    /**
     * Publish [currentWriteSlot] with [prodTsNs] and return the next write slot index.
     */
    fun publishAndNext(seq: Int, payloadLen: Int, prodTsNs: Long): Int {
        val packed = if (useCritical) {
            CriticalNativeBridge.triadPublishWithTs(handle, seq, payloadLen, prodTsNs)
        } else {
            TriadNative.triadPublishWithTs(handle, seq, payloadLen, prodTsNs)
        }
        return packed and 0x7
    }

    override fun claimNext(prevSlot: Int): Int =
        if (useCritical) CriticalNativeBridge.triadClaimSlot(handle)
        else TriadNative.triadClaimSlot(handle)

    override fun releaseSlot(slot: Int) {
        // Triad SPSC holds one slot implicitly via r_work; no explicit unpin needed.
    }

    override fun slotProdTimestampNs(slot: Int): Long =
        if (useCritical) CriticalNativeBridge.triadSlotProdTs(handle)
        else TriadNative.triadSlotProdTs(handle)

    override fun floatView(slot: Int): FloatBuffer = floatViews[slot]
    override fun intView(slot: Int): IntBuffer = intViews[slot]
    override fun byteView(slot: Int): ByteBuffer = byteViews[slot]
}

/**
 * Wait-free writer / per-reader hazard-pin Fanout (core/c/fanout_hp.{h,c}).
 * Supports up to 6 concurrent zero-copy readers across 8 pre-faulted mmap slots.
 */
class WeftHazardFanout(val payloadBytes: Int) : AutoCloseable {
    internal val handle: Long
    private val useCritical: Boolean
    private val rawBufs: Array<ByteBuffer>
    private val intViews: Array<IntBuffer>
    private val floatViews: Array<FloatBuffer>

    init {
        require(TriadNative.isLoaded) { "WeftHazardFanout requires native libweft_core.so" }
        handle = TriadNative.hpFanoutCreate(payloadBytes)
        require(handle != 0L) { "Failed to allocate WeftHazardFanout($payloadBytes)" }
        useCritical = Build.VERSION.SDK_INT >= 34
        rawBufs = Array(SLOT_COUNT) { slot ->
            val b = TriadNative.hpFanoutSlotBuffer(handle, slot)
                ?: error("Failed to map HP fanout slot $slot")
            b.order(ByteOrder.nativeOrder())
        }
        intViews = Array(SLOT_COUNT) { slot -> rawBufs[slot].asIntBuffer() }
        floatViews = Array(SLOT_COUNT) { slot -> rawBufs[slot].asFloatBuffer() }
    }

    fun currentWriteSlot(): Int =
        if (useCritical) CriticalNativeBridge.hpCurWriteSlot(handle)
        else TriadNative.hpFanoutCurWriteSlot(handle)

    fun writeIntView(slot: Int): IntBuffer = intViews[slot]

    fun publishAndNext(prodTsNs: Long, byteLen: Int = payloadBytes): Int =
        if (useCritical) CriticalNativeBridge.hpPublishAndNext(handle, prodTsNs, byteLen)
        else TriadNative.hpFanoutPublishAndNext(handle, prodTsNs, byteLen)

    fun attachReader(): WeftHazardReader {
        val id = TriadNative.hpFanoutReaderAttach(handle)
        require(id >= 0) { "Max 6 concurrent readers exceeded" }
        return WeftHazardReader(handle, id, useCritical, rawBufs, intViews, floatViews)
    }

    override fun close() {
        TriadNative.hpFanoutDestroy(handle)
    }

    companion object {
        const val SLOT_COUNT = 8
        const val NO_SLOT = 0xFF
    }
}

class WeftHazardReader internal constructor(
    private val handle: Long,
    val readerId: Int,
    private val useCritical: Boolean,
    rawBufs: Array<ByteBuffer>,
    private val intViews: Array<IntBuffer>,
    private val floatViews: Array<FloatBuffer>
) : WeftSlotReader, AutoCloseable {

    /**
     * Per-reader duplicate direct byte views (pre-mapped once at reader construction).
     *
     * Unlike the shared [intViews]/[floatViews] arrays above, each reader owns independent
     * `ByteBuffer` duplicates, so mutating `position`/`limit` (e.g. for
     * `Bitmap.copyPixelsFromBuffer` or `WeftBitmapTexture`) never races with other readers
     * attached to the same [WeftHazardFanout]. Returned by [byteView] with 0 B/frame.
     */
    private val byteViews: Array<ByteBuffer> =
        Array(rawBufs.size) { slot -> rawBufs[slot].duplicate().order(ByteOrder.nativeOrder()) }

    override fun claimNext(prevSlot: Int): Int {
        val s = if (useCritical) CriticalNativeBridge.hpClaim(handle, readerId)
        else TriadNative.hpFanoutClaim(handle, readerId)
        return if (s == WeftHazardFanout.NO_SLOT) -1 else s
    }

    override fun releaseSlot(slot: Int) {
        if (useCritical) CriticalNativeBridge.hpRelease(handle, readerId)
        else TriadNative.hpFanoutRelease(handle, readerId)
    }

    override fun slotProdTimestampNs(slot: Int): Long =
        if (slot < 0) 0L
        else if (useCritical) CriticalNativeBridge.hpSlotProdTs(handle, slot)
        else TriadNative.hpFanoutSlotProdTs(handle, slot)

    override fun floatView(slot: Int): FloatBuffer = floatViews[slot]
    override fun intView(slot: Int): IntBuffer = intViews[slot]
    override fun byteView(slot: Int): ByteBuffer = byteViews[slot]

    override fun close() {
        TriadNative.hpFanoutReaderDetach(handle, readerId)
    }
}

class WeftNativeHist : AutoCloseable {
    private var handle: Long = if (TriadNative.isLoaded) TriadNative.histCreate() else 0L

    fun recordNs(ns: Long) {
        if (handle != 0L && ns >= 0L) TriadNative.histRecordNs(handle, ns)
    }

    fun percentileNs(pct: Double): Long =
        if (handle != 0L) TriadNative.histPercentileNs(handle, pct) else 0L

    fun count(): Long = if (handle != 0L) TriadNative.histCount(handle) else 0L

    override fun close() {
        if (handle != 0L) {
            TriadNative.histDestroy(handle)
            handle = 0L
        }
    }
}

object WeftNativeSys {
    val isNativeLoaded: Boolean get() = TriadNative.isLoaded
    private val useCritical = Build.VERSION.SDK_INT >= 34 && TriadNative.isLoaded

    fun monoNs(): Long =
        if (useCritical) CriticalNativeBridge.monoNs()
        else System.nanoTime()

    fun sleepAbsNs(targetMonoNs: Long) {
        if (TriadNative.isLoaded) TriadNative.sleepAbsNs(targetMonoNs)
    }

    fun setTimerSlackNs(slackNs: Long): Int =
        if (TriadNative.isLoaded) TriadNative.setTimerSlackNs(slackNs) else -1

    fun pinToCpu(cpuId: Int): Int =
        if (TriadNative.isLoaded) TriadNative.pinToCpu(cpuId) else -1

    fun vmRssBytes(): Long =
        if (TriadNative.isLoaded) TriadNative.vmRssBytes() else -1L

    fun runKernelMicroBench(payloadBytes: Int = 16384, iters: Int = 4096): LongArray =
        if (TriadNative.isLoaded) TriadNative.runKernelMicroBench(payloadBytes, iters)
        else LongArray(6)

    fun allocAuditReset(armed: Boolean) {
        if (TriadNative.isLoaded) {
            try { TriadNative.allocAuditReset(armed) } catch (_: UnsatisfiedLinkError) {}
        }
    }

    fun allocAuditHotCount(): Long =
        if (TriadNative.isLoaded) {
            try { TriadNative.allocAuditHotCount() } catch (_: UnsatisfiedLinkError) { -1L }
        } else -1L

    fun allocAuditHotBytes(): Long =
        if (TriadNative.isLoaded) {
            try { TriadNative.allocAuditHotBytes() } catch (_: UnsatisfiedLinkError) { -1L }
        } else -1L

    fun allocAuditGcNoiseBytes(): Long =
        if (TriadNative.isLoaded) {
            try { TriadNative.allocAuditGcNoiseBytes() } catch (_: UnsatisfiedLinkError) { -1L }
        } else -1L
}

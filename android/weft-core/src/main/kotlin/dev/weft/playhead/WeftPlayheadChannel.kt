// WeftPlayheadChannel.kt — Zero-allocation lock-free media playhead channel (Workstream 4)
//
// WHY EXISTS (StreamifyWeft spec §2): bridges ~20 Hz media-player position ticks
// (ExoPlayer / Media3 / desktop audio) into the shared 8-slot C11 hazard-pin fanout
// with zero per-publish heap allocation. The 32-byte [WeftPlayheadLayout] payload is
// packed through the fanout's pre-mapped IntBuffer word view (8 little-endian Ints)
// so `byteView(slot).getLong(0)` reads `positionMs` without any byte-level staging.
//
// ADAPTATION NOTE: the spec's reference snippet targeted an idealized
// `WeftSlotChannel(slotBytes, maxReaders).writeInPlace(ts) { ... }`; this repository's
// actual primitive is `WeftHazardFanout` (8 mmap slots, up to 6 readers,
// `publishAndNext(prodTsNs, byteLen)`), so this channel wraps it directly and
// delegates the [WeftWakeable] contract to a [WeftAtomicWakeChannel] (Dekker-safe
// `postAtFrontOfQueue` wake, matching `WeftIdlePolicy.AutoPark`).

package dev.weft.playhead

import dev.weft.WeftAtomicWakeChannel
import dev.weft.WeftHazardFanout
import dev.weft.WeftSlotReader
import dev.weft.WeftWakeable
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lock-free, zero-allocation media playhead channel built over the 8-slot hazard-pin
 * fanout (supports up to 6 concurrent readers or 1 UI WeftFrameHub).
 *
 * Thread safety: a single producer thread calls [publish] / [publishSeek]; consumers
 * claim slots lock-free via [createReader] (each owns an independent hazard pin).
 *
 * Implements [WeftWakeable] so `Modifier.weftPlayheadCanvas` can use
 * `WeftIdlePolicy.AutoPark(idleFrames, wakeChannel = this)`: after parking, the next
 * `publish()` / `publishSeek()` re-posts the parked node within <= 1 VSYNC.
 */
public class WeftPlayheadChannel(
    maxReaders: Int = 4,
) : AutoCloseable, WeftWakeable {

    init {
        // The C11 hazard-pin kernel hard-codes the 6-reader ceiling (fanout_hp.c).
        require(maxReaders in 1..MAX_HAZARD_READERS) {
            "maxReaders must be in 1..$MAX_HAZARD_READERS (C11 hazard-pin limit)"
        }
    }

    private val fanout = WeftHazardFanout(WeftPlayheadLayout.SLOT_BYTES)
    private val seekEpochCounter = AtomicInteger(0)

    // Pre-allocated Dekker-safe UI wake bridge for AutoPark idle policy (0 B steady state).
    private val wake = WeftAtomicWakeChannel()

    /** Creates a new independent hazard-pinned reader (call `close()` on detach). */
    public fun createReader(): WeftSlotReader = fanout.attachReader()

    /**
     * Publishes a regular periodic (~20 Hz) playhead tick directly into the next C11 slot.
     *
     * Zero heap allocation: the 32-byte struct is packed through the pre-mapped
     * 8-word IntBuffer view of the current write slot.
     *
     * @param prodTsNs Monotonic timestamp (`System.nanoTime()` or
     * `AudioTimestamp.nanoTime`) when [positionMs] was sampled.
     */
    public fun publish(
        positionMs: Long,
        durationMs: Long,
        speed: Float = 1.0f,
        isPlaying: Boolean,
        isBuffering: Boolean = false,
        discontinuity: Boolean = false,
        prodTsNs: Long = System.nanoTime(),
    ) {
        val epoch = if (discontinuity) seekEpochCounter.incrementAndGet() else seekEpochCounter.get()
        var flags = 0
        if (isPlaying) flags = flags or WeftPlayheadLayout.FLAG_PLAYING
        if (discontinuity) flags = flags or WeftPlayheadLayout.FLAG_DISCONTINUITY
        if (isBuffering) flags = flags or WeftPlayheadLayout.FLAG_BUFFERING

        val safeSpeed = if (speed.isFinite() && speed > 0f) speed else 1.0f
        val safePos = positionMs.coerceAtLeast(0L)

        // Pack the 32-byte layout as 8 little-endian Ints via the word view:
        // [posLo, posHi, durLo, durHi, speedBits, flags, seekEpoch, reserved].
        val words = fanout.writeIntView(fanout.currentWriteSlot())
        words.put(0, safePos.toInt())
        words.put(1, (safePos ushr 32).toInt())
        words.put(2, durationMs.toInt())
        words.put(3, (durationMs ushr 32).toInt())
        words.put(4, safeSpeed.toRawBits())
        words.put(5, flags)
        words.put(6, epoch)
        words.put(7, 0)

        fanout.publishAndNext(prodTsNs, WeftPlayheadLayout.SLOT_BYTES)

        // Fast path while UI is animating: 1 relaxed atomic load (~2 ns), 0 B allocated.
        // While parked: flips PARKED -> ARMED and re-posts the node runnable to the
        // UI thread within <= 1 VSYNC (Dekker race closure against the re-check claim).
        wake.wakeIfParked()
    }

    /** Convenience for explicit user seeks, track transitions, or loop wraps (always bumps seekEpoch). */
    public fun publishSeek(
        positionMs: Long,
        durationMs: Long,
        speed: Float = 1.0f,
        isPlaying: Boolean,
        prodTsNs: Long = System.nanoTime(),
    ): Unit = publish(
        positionMs = positionMs,
        durationMs = durationMs,
        speed = speed,
        isPlaying = isPlaying,
        discontinuity = true,
        prodTsNs = prodTsNs,
    )

    override fun armWakeCallback(runnable: Runnable) = wake.armWakeCallback(runnable)

    override fun disarmWakeCallback(runnable: Runnable) = wake.disarmWakeCallback(runnable)

    override fun close() {
        fanout.close()
    }

    private companion object {
        /** C11 hazard-pin reader ceiling (`fanout_hp.c` supports up to 6 concurrent readers). */
        const val MAX_HAZARD_READERS = 6
    }
}

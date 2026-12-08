// WeftPlayheadLayout.kt — 32-byte little-endian binary slot contract (Workstream 4)
//
// WHY EXISTS (StreamifyWeft spec §2.1): every playhead slot holds a fixed 32-byte
// little-endian struct fitting inside half of a single 64 B ARM64 cache line with
// natural 8-byte alignment for Long reads. ExoPlayer / Media3 producers, desktop
// audio backends, and UI consumers (weftPlayheadCanvas, WeftTextSweep, WeftFrameHub)
// all share the exact same layout over the same 8-slot hazard-pin fanout.
//
// Pure Kotlin (KMP-ready: zero android.* imports — java.nio / kotlin only).

package dev.weft.playhead

import dev.weft.WeftByteView

/**
 * Binary slot payload contract for [WeftPlayheadChannel] — 32 bytes, little-endian:
 *
 * | Byte Offset | Size | Type | Field |
 * | :---: | :---: | :--- | :--- |
 * | `0` | 8 B | `Long` | `positionMs` (reported media position, >= 0) |
 * | `8` | 8 B | `Long` | `durationMs` (total duration; `<= 0` = unknown / live) |
 * | `16` | 4 B | `Float` | `speed` (playback speed multiplier) |
 * | `20` | 4 B | `Int` | `flags` (bit 0 playing, bit 1 discontinuity, bit 2 buffering) |
 * | `24` | 4 B | `Int` | `seekEpoch` (monotonic discontinuity counter) |
 * | `28` | 4 B | `Int` | `reserved` (schema version / padding, `0` in v1) |
 *
 * The producer timestamp (`prodTsNs`) is NOT part of the 32-byte payload — it is the
 * C11 `weft_slot_t.prod_ts_ns` stamp read via `WeftSlotReader.slotProdTimestampNs(slot)`.
 */
public object WeftPlayheadLayout {

    /** Total slot payload size in bytes (32 B, 8-byte aligned). */
    public const val SLOT_BYTES: Int = 32

    public const val OFF_POSITION_MS: Int = 0
    public const val OFF_DURATION_MS: Int = 8
    public const val OFF_SPEED: Int = 16
    public const val OFF_FLAGS: Int = 20
    public const val OFF_SEEK_EPOCH: Int = 24
    public const val OFF_RESERVED: Int = 28

    /** Bit 0 of `flags`: media is actively advancing. */
    public const val FLAG_PLAYING: Int = 1 shl 0

    /** Bit 1 of `flags`: seek / track transition / loop wrap (bumps `seekEpoch`). */
    public const val FLAG_DISCONTINUITY: Int = 1 shl 1

    /** Bit 2 of `flags`: producer stalled (network buffering) — freeze extrapolation. */
    public const val FLAG_BUFFERING: Int = 1 shl 2

    /** Reads the reported media position in ms ([OFF_POSITION_MS], 8 B LE). */
    public fun readPositionMs(buf: WeftByteView): Long = buf.getLong(OFF_POSITION_MS)

    /** Reads the track duration in ms ([OFF_DURATION_MS], 8 B LE; `<= 0` = unknown). */
    public fun readDurationMs(buf: WeftByteView): Long = buf.getLong(OFF_DURATION_MS)

    /** Reads the playback speed ([OFF_SPEED], 4 B LE float bits). */
    public fun readSpeed(buf: WeftByteView): Float = buf.getFloat(OFF_SPEED)

    /** Reads the packed flags word ([OFF_FLAGS], 4 B LE). */
    public fun readFlags(buf: WeftByteView): Int = buf.getInt(OFF_FLAGS)

    /** Reads the monotonic seek epoch ([OFF_SEEK_EPOCH], 4 B LE). */
    public fun readSeekEpoch(buf: WeftByteView): Int = buf.getInt(OFF_SEEK_EPOCH)

    /** True when [FLAG_PLAYING] is set in [flags]. */
    public fun isPlaying(flags: Int): Boolean = (flags and FLAG_PLAYING) != 0

    /** True when [FLAG_DISCONTINUITY] is set in [flags]. */
    public fun isDiscontinuity(flags: Int): Boolean = (flags and FLAG_DISCONTINUITY) != 0

    /** True when [FLAG_BUFFERING] is set in [flags]. */
    public fun isBuffering(flags: Int): Boolean = (flags and FLAG_BUFFERING) != 0
}

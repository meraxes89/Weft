package dev.weft.compose.threshold

import androidx.compose.runtime.Immutable
import dev.weft.WeftFloatView
import dev.weft.WeftIntView

/**
 * Unboxed SAM interface for extracting a discrete integer state (e.g. the
 * active lyric line index) directly from Weft slot buffers with 0 B JVM
 * autoboxing.
 *
 * Compiles to the JVM descriptor
 * `(Ljava/nio/FloatBuffer;Ljava/nio/IntBuffer;JJ)I` — a standard Kotlin
 * lambda `(FloatBuffer, IntBuffer, Long, Long) -> Int` would compile to
 * `Function4<..., java.lang.Long, java.lang.Long, java.lang.Integer>` and
 * box 56 B on every VSYNC (spec Catch #5). Read the buffers with absolute
 * indexed `get(i)` access only.
 */
public fun interface WeftIndexExtractor {
    /**
     * @param floats pre-mapped float view of the claimed slot
     * @param ints pre-mapped int view of the claimed slot
     * @param frameTimeNanos Choreographer frame timestamp of this claim
     * @param prodTimestampNs producer timestamp stamped into the slot
     * @return the resolved discrete integer (e.g. active line index, or
     * [WeftTimestampIndex.NO_INDEX])
     */
    public fun extract(
        floats: WeftFloatView,
        ints: WeftIntView,
        frameTimeNanos: Long,
        prodTimestampNs: Long,
    ): Int
}

/** Duplicate-timestamp tie-break policy for [WeftTimestampIndex]. */
public enum class WeftTieBreak {
    /** Return the LAST index with `startMs <= positionMs` (standard synced lyrics). */
    LAST,

    /** Return the FIRST index when multiple lines share an identical startMs (duets). */
    FIRST,
}

/**
 * Zero-allocation timestamp-to-line-index resolver over a sorted primitive
 * [LongArray].
 *
 * - Linear playback fast path (99.9% of frames): O(1) — checks `hintIndex`
 *   and `hintIndex + 1` first.
 * - Arbitrary seek/scrub path (forward or backward jump): O(log N) upper-bound
 *   binary search (~9 comparisons for 512 lines).
 * - Intro gap (`positionMs < lineStartsMs[0]`): returns [NO_INDEX].
 * - Optional [lineEndsMs]: returns [NO_INDEX] during instrumental interludes
 *   (`positionMs > lineEndsMs[i]` while the next line has not started).
 *
 * Both the O(1) fast path and the binary-search path apply the same
 * [tieBreak] then end-mask policy, so resolution is order-independent.
 */
@Immutable
public class WeftTimestampIndex(
    public val lineStartsMs: LongArray,
    public val lineEndsMs: LongArray? = null,
    public val tieBreak: WeftTieBreak = WeftTieBreak.LAST,
) {
    init {
        if (lineEndsMs != null) {
            require(lineEndsMs.size == lineStartsMs.size) {
                "lineEndsMs size (${lineEndsMs.size}) != lineStartsMs size (${lineStartsMs.size})"
            }
        }
    }

    /**
     * Resolves the active line index for [positionMs].
     *
     * @param hintIndex the previously resolved index (or [NO_INDEX]) — O(1)
     * linear advance when it still brackets the position.
     */
    public fun resolve(positionMs: Long, hintIndex: Int = NO_INDEX): Int {
        val n = lineStartsMs.size
        if (n == 0 || positionMs < lineStartsMs[0]) return NO_INDEX

        // 1. O(1) linear-playback fast path (no binary search on 99.9% of frames)
        if (hintIndex in 0 until n) {
            val curStart = lineStartsMs[hintIndex]
            val nextStart = if (hintIndex + 1 < n) lineStartsMs[hintIndex + 1] else Long.MAX_VALUE
            if (positionMs >= curStart && positionMs < nextStart) {
                return applyTieBreakAndEndMask(hintIndex, positionMs)
            }
            // Immediate next-line advance check (most common transition!)
            val next = hintIndex + 1
            if (next < n) {
                val nextNextStart = if (next + 1 < n) lineStartsMs[next + 1] else Long.MAX_VALUE
                if (positionMs >= nextStart && positionMs < nextNextStart) {
                    return applyTieBreakAndEndMask(next, positionMs)
                }
            }
        }

        // 2. O(log N) upper-bound binary search for seeks, jumps, or initial lock
        var lo = 0
        var hi = n - 1
        var ans = NO_INDEX
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStartsMs[mid] <= positionMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (ans == NO_INDEX) return NO_INDEX
        return applyTieBreakAndEndMask(ans, positionMs)
    }

    private fun applyTieBreakAndEndMask(idx: Int, positionMs: Long): Int {
        var resolved = idx
        if (tieBreak == WeftTieBreak.FIRST) {
            val targetStart = lineStartsMs[resolved]
            while (resolved > 0 && lineStartsMs[resolved - 1] == targetStart) {
                resolved--
            }
        }
        val ends = lineEndsMs ?: return resolved
        return if (positionMs > ends[resolved]) NO_INDEX else resolved
    }

    public companion object {
        /** Sentinel: no active line (intro gap, interlude, or before first start). */
        public const val NO_INDEX: Int = -1
    }
}

package dev.weft.compose.threshold

import dev.weft.compose.FakeWeftFrameScheduler
import dev.weft.compose.FakeWeftSlotSource
import dev.weft.compose.WeftFrameHub
import dev.weft.compose.WeftIdlePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Spec §7.1 falsifiable checks for the thresholded index bridge:
 * `WeftTimestampIndex` resolution semantics and `WeftIndexObserver`
 * emit-only-on-transition behavior against a deterministic fake hub.
 */
class WeftThresholdTest {

    // ------------------------------------------------------------------
    // emitsOnlyOnIndexChange_andIgnoresSteadyAndIdleFrames
    // ------------------------------------------------------------------
    @Test
    fun `emitsOnlyOnIndexChange_andIgnoresSteadyAndIdleFrames`() {
        val source = FakeWeftSlotSource()
        val scheduler = FakeWeftFrameScheduler()
        val hub = WeftFrameHub(
            source = source,
            scheduler = scheduler,
            enabled = true,
            idlePolicy = WeftIdlePolicy.Continuous,
            freshnessRing = null,
        )

        val emitted = mutableListOf<Int>()
        var extractorValue = -1
        val observer = WeftIndexObserver(
            initialIndex = WeftTimestampIndex.NO_INDEX,
            extractor = WeftIndexExtractor { _, _, _, _ -> extractorValue },
            onTransition = { next, _ -> emitted.add(next) },
        )
        hub.attach(observer)

        // Sequence [-1, -1, 0, 0, 0, 1, 1] + 50 steady -1 frames
        val frames = intArrayOf(-1, -1, 0, 0, 0, 1, 1)
        for (v in frames) {
            extractorValue = v
            source.queue(0) // force a new-slot claim so the hub fans out
            scheduler.fireNextFrame(1_000L)
        }
        // 50 steady frames at the SAME resolved value: extractor stays at 1
        // (steady/idle frames must not emit anything)
        repeat(50) {
            source.queue(0)
            scheduler.fireNextFrame(2_000L)
        }

        assertEquals(listOf(0, 1), emitted) // exactly 2 emissions
    }

    // ------------------------------------------------------------------
    // handlesForwardAndBackwardSeeksAndIntroGap
    // ------------------------------------------------------------------
    @Test
    fun `handlesForwardAndBackwardSeeksAndIntroGap`() {
        // 100 lines starting every 1000 ms
        val starts = LongArray(100) { (it + 1) * 1000L }
        val index = WeftTimestampIndex(starts)

        // Intro gap: pos < starts[0] -> -1
        assertEquals(WeftTimestampIndex.NO_INDEX, index.resolve(999L))

        // Initial lock (binary search, no hint)
        assertEquals(0, index.resolve(1_000L))
        assertEquals(41, index.resolve(42_000L))

        // Forward jump 1 -> 42 (arbitrary seek, O(log N))
        assertEquals(42, index.resolve(43_000L, hintIndex = 1))

        // Backward jump 42 -> 2: 3_500L is inside [3_000, 4_000)
        assertEquals(2, index.resolve(3_500L, hintIndex = 42))

        // Forward again 3 -> 99 (hint + 96 out of range: binary search)
        assertEquals(99, index.resolve(100_500L, hintIndex = 3))

        // Back to -1 intro gap from any hint
        assertEquals(WeftTimestampIndex.NO_INDEX, index.resolve(500L, hintIndex = 50))

        // Linear step: hint brackets the position -> O(1) fast-path.
        // starts[3] = 4000, starts[4] = 5000, so 4_500L is line 3.
        assertEquals(3, index.resolve(4_500L, hintIndex = 3))
        // Immediate next-line advance (hint+1 fast-path): hint 3, position in
        // line 4's window [5_000, 6_000) -> 4
        assertEquals(4, index.resolve(5_500L, hintIndex = 3))
    }

    // ------------------------------------------------------------------
    // duplicateTimestamps_respectTieBreakPolicy
    // ------------------------------------------------------------------
    @Test
    fun `duplicateTimestamps_respectTieBreakPolicy`() {
        val starts = longArrayOf(0L, 8_000L, 12_000L, 12_000L, 20_000L)
        val last = WeftTimestampIndex(starts, tieBreak = WeftTieBreak.LAST)
        val first = WeftTimestampIndex(starts, tieBreak = WeftTieBreak.FIRST)

        assertEquals(3, last.resolve(12_000L)) // idx + 1 (the later duplicate)
        assertEquals(2, first.resolve(12_000L)) // idx (the earlier duplicate)

        // Position inside the duplicate window (before the next distinct start)
        assertEquals(3, last.resolve(15_000L))
        assertEquals(2, first.resolve(15_000L))

        // Hint-based fast path honors the tie-break too
        assertEquals(3, last.resolve(13_000L, hintIndex = 3))
        assertEquals(2, first.resolve(13_000L, hintIndex = 3))
    }

    // ------------------------------------------------------------------
    // optionalEndTimestamps_returnNoIndexInInterlude
    // ------------------------------------------------------------------
    @Test
    fun `optionalEndTimestamps_returnNoIndexInInterlude`() {
        val starts = longArrayOf(0L, 10_000L, 20_000L)
        val ends = longArrayOf(8_000L, 16_000L, 28_000L)
        val index = WeftTimestampIndex(starts, lineEndsMs = ends)

        // pos > lineEndsMs[1] (16s) and < lineStartsMs[2] (20s) -> -1
        assertEquals(WeftTimestampIndex.NO_INDEX, index.resolve(18_000L))
        assertEquals(WeftTimestampIndex.NO_INDEX, index.resolve(16_001L))

        // In-range positions still resolve
        assertEquals(1, index.resolve(15_000L))
        assertEquals(2, index.resolve(28_000L))
        assertEquals(0, index.resolve(7_000L))
    }

    // ------------------------------------------------------------------
    // O(1) fast path consistency vs binary search: identical results
    // across 512 lines and arbitrary seek positions (order-independence)
    // ------------------------------------------------------------------
    @Test
    fun `fastPath_andBinarySearch_agreeOnRandomSeeks`() {
        val starts = LongArray(512) { it * 37L } // strictly increasing
        val index = WeftTimestampIndex(starts)
        val seed = java.util.Random(1234L)

        repeat(2_000) {
            val pos = seed.nextLong() % (512 * 37L + 1_000L)
            val posMs = if (pos < 0) -pos else pos
            val hinted = index.resolve(posMs, hintIndex = seed.nextInt(512))
            val cold = index.resolve(posMs)
            assertEquals("posMs=$posMs", cold, hinted)
        }
    }
}

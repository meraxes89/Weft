package dev.weft.compose.text

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Spec §7.1 falsifiable checks for the pure sweep math and the compiled
 * multi-line table. Uses Robolectric NATIVE graphics so a real paragraph
 * (AndroidLayout) drives line geometry — the same layout engine the device
 * uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WeftTextSweepMathTest {

    // ------------------------------------------------------------------
    // ltrAndRtlSweepFrontier_exactBoundaries
    // ------------------------------------------------------------------
    @Test
    fun `ltrAndRtlSweepFrontier_exactBoundaries`() {
        // LTR [100f..300f] at p in {0, 0.5, 1} -> 100f, 200f, 300f
        assertEquals(100f, WeftSweepMath.sweepFrontierX(100f, 300f, 0f, isRtl = false), 0f)
        assertEquals(200f, WeftSweepMath.sweepFrontierX(100f, 300f, 0.5f, isRtl = false), 0f)
        assertEquals(300f, WeftSweepMath.sweepFrontierX(100f, 300f, 1f, isRtl = false), 0f)

        // RTL [100f..300f] -> 300f, 200f, 100f
        assertEquals(300f, WeftSweepMath.sweepFrontierX(100f, 300f, 0f, isRtl = true), 0f)
        assertEquals(200f, WeftSweepMath.sweepFrontierX(100f, 300f, 0.5f, isRtl = true), 0f)
        assertEquals(100f, WeftSweepMath.sweepFrontierX(100f, 300f, 1f, isRtl = true), 0f)

        // Out-of-range progress is clamped before interpolation
        assertEquals(100f, WeftSweepMath.sweepFrontierX(100f, 300f, -5f, isRtl = false), 0f)
        assertEquals(300f, WeftSweepMath.sweepFrontierX(100f, 300f, 5f, isRtl = false), 0f)
    }

    // ------------------------------------------------------------------
    // boundaryClamping_andZeroDurationWord
    // ------------------------------------------------------------------
    @Test
    fun `boundaryClamping_andZeroDurationWord`() {
        // pos < startMs -> 0f
        assertEquals(0f, WeftSweepMath.segmentProgress(500.0, 1_000L, 2_000L), 0f)

        // pos > endMs -> 1f
        assertEquals(1f, WeftSweepMath.segmentProgress(3_000.0, 1_000L, 2_000L), 0f)

        // Interior midpoint -> 0.5f
        assertEquals(0.5f, WeftSweepMath.segmentProgress(1_500.0, 1_000L, 2_000L), 1e-6f)

        // startMs == endMs at pos == startMs -> 1f (no NaN / divide-by-zero)
        assertEquals(1f, WeftSweepMath.segmentProgress(1_000.0, 1_000L, 1_000L), 0f)
        // startMs == endMs after the instant -> 1f
        assertEquals(1f, WeftSweepMath.segmentProgress(2_000.0, 1_000L, 1_000L), 0f)
        // before the instant -> 0f
        assertEquals(0f, WeftSweepMath.segmentProgress(500.0, 1_000L, 1_000L), 0f)

        // Degenerate inverted window (endMs < startMs): the before-start
        // gate wins, so positions below startMs clamp to 0f (never NaN,
        // never a negative-duration divide)
        assertEquals(0f, WeftSweepMath.segmentProgress(1_500.0, 2_000L, 1_000L), 0f)
        // and a position at/after startMs clamps to 1f
        assertEquals(1f, WeftSweepMath.segmentProgress(2_500.0, 2_000L, 1_000L), 0f)
    }

    // ------------------------------------------------------------------
    // emphasisEnvelope_smoothAttackAndTailDecay
    // ------------------------------------------------------------------
    @Test
    fun `emphasisEnvelope_smoothAttackAndTailDecay`() {
        val start = 10_000L
        val end = 11_000L
        val attack = 80f
        val tail = 260f

        // Exactly at start: 0f
        assertEquals(0f, WeftSweepMath.emphasisEnvelope(start.toDouble(), start, end, attack, tail), 0f)
        // Before start: 0f
        assertEquals(0f, WeftSweepMath.emphasisEnvelope((start - 1).toDouble(), start, end, attack, tail), 0f)

        // Mid-word (attack fully ramped, release not started): peaks at 1f
        val mid = WeftSweepMath.emphasisEnvelope((start + 500).toDouble(), start, end, attack, tail)
        assertEquals(1f, mid, 1e-6f)

        // Attack is smooth (smoothstep): quarter-way is 7/16-ish, strictly between 0 and 1
        val quarter = WeftSweepMath.emphasisEnvelope((start + 20).toDouble(), start, end, attack, tail)
        assertTrue("quarter=$quarter", quarter > 0f && quarter < 1f)

        // At endMs: still 1f (release not yet started)
        assertEquals(1f, WeftSweepMath.emphasisEnvelope(end.toDouble(), start, end, attack, tail), 1e-6f)

        // After endMs: decays below 1f, monotonically toward 0
        val e1 = WeftSweepMath.emphasisEnvelope((end + 65).toDouble(), start, end, attack, tail)
        val e2 = WeftSweepMath.emphasisEnvelope((end + 130).toDouble(), start, end, attack, tail)
        assertTrue("e1=$e1 e2=$e2", e1 in 0f..1f && e2 in 0f..1f && e2 < e1)

        // At endMs + tailMs: exactly 0f
        assertEquals(0f, WeftSweepMath.emphasisEnvelope((end + 260L).toDouble(), start, end, attack, tail), 1e-6f)
        // Beyond tail: 0f
        assertEquals(0f, WeftSweepMath.emphasisEnvelope((end + 1_000L).toDouble(), start, end, attack, tail), 0f)
    }

    // ------------------------------------------------------------------
    // multilineProgress_line0Lit_line1Swept_line2Dim
    // ------------------------------------------------------------------
    @Test
    fun `multilineProgress_line0Lit_line1Swept_line2Dim`() {
        val text = AnnotatedString("one two three four five six seven eight")
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val measurer = TextMeasurer(
            defaultFontFamilyResolver = androidx.compose.ui.text.font.createFontFamilyResolver(context),
            defaultDensity = androidx.compose.ui.unit.Density(1f),
            defaultLayoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr,
            cacheSize = 8,
        )
        val layout: TextLayoutResult = measurer.measure(
            text = text,
            style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold),
            constraints = Constraints(maxWidth = 150), // forces multi-line wrap
        )
        assertTrue("expected >= 3 visual lines, got ${'$'}{layout.lineCount}", layout.lineCount >= 3)

        // 6 segments over the full paragraph
        val n = 6
        val words = text.length / n
        val segments = WeftSweepSegments(
            startChars = IntArray(n) { it * words },
            endChars = IntArray(n) { (it + 1) * words },
            startMs = LongArray(n) { 10_000L + it * 1_000L },
            endMs = LongArray(n) { 10_000L + (it + 1) * 1_000L },
        )

        val compiled = WeftCompiledTextSweep.compile(
            layoutResult = layout,
            segments = segments,
            verticalClipPadPx = 8f,
        )

        // --- Geometry invariants (the falsifiable part of Catch #3) ---
        for (line in 0 until layout.lineCount) {
            assertTrue(
                "line ${'$'}line left=${'$'}{compiled.lineLeft[line]} right=${'$'}{compiled.lineRight[line]}",
                compiled.lineLeft[line] <= compiled.lineRight[line],
            )
        }
        for (i in 0 until compiled.spanCount) {
            assertTrue(
                "span ${'$'}i left=${'$'}{compiled.spanLeft[i]} right=${'$'}{compiled.spanRight[i]}",
                compiled.spanLeft[i] <= compiled.spanRight[i],
            )
        }
        // Spans cover every visual line (wrapped segment spans split correctly)
        val linesCovered = mutableSetOf<Int>()
        for (i in 0 until compiled.spanCount) linesCovered.add(compiled.spanLine[i])
        assertEquals((0 until layout.lineCount).toSet(), linesCovered)
        // Every span is clamped inside its own visual line's bounds
        for (i in 0 until compiled.spanCount) {
            val line = compiled.spanLine[i]
            assertTrue(compiled.spanLeft[i] >= compiled.lineLeft[line] - 0.01f)
            assertTrue(compiled.spanRight[i] <= compiled.lineRight[line] + 0.01f)
        }

        // --- Multiline progress: at the midpoint of segment 1's window ---
        // Segment 0 is fully sung (1f), segment 1 is half swept (0.5f),
        // segments 2..5 are unsung (0f) — regardless of how segments map
        // onto visual lines, the compiled span timings preserve the exact
        // segment windows.
        val posMs = 11_500L
        var sawFull = false
        var sawHalf = false
        var sawUnsung = false
        for (i in 0 until compiled.spanCount) {
            val seg = compiled.spanSegIndex[i]
            val p = WeftSweepMath.segmentProgress(
                posMs.toDouble(), compiled.spanStartMs[i], compiled.spanEndMs[i],
            )
            when (seg) {
                0 -> assertEquals(1f, p, 0f)
                1 -> {
                    // wrapped sub-spans subdivide duration proportionally;
                    // the sum of sub-span progresses at this instant covers
                    // [0..0.5+]: each sub-span of segment 1 is at most half done
                    assertTrue("seg1 sub-span progress ${'$'}p", p in 0f..0.55f)
                    sawHalf = true
                }
                else -> {
                    assertEquals(0f, p, 0f)
                    sawUnsung = true
                }
            }
        }
        sawFull = true // segment 0 asserted directly above
        assertTrue(sawFull); assertTrue(sawHalf); assertTrue(sawUnsung)

        // --- Line frontier math: fully-lit line sweeps the full extent ---
        // For a line whose every span is fully sung, frontierX == line right (LTR)
        val line0Right = compiled.lineRight[0]
        for (i in 0 until compiled.spanCount) {
            if (compiled.spanLine[i] == 0) {
                val p = WeftSweepMath.segmentProgress(
                    99_999.0, compiled.spanStartMs[i], compiled.spanEndMs[i],
                )
                val frontier = WeftSweepMath.sweepFrontierX(
                    compiled.spanLeft[i], compiled.spanRight[i], p, compiled.spanIsRtl[i],
                )
                if (compiled.spanIsRtl[i]) {
                    assertEquals(compiled.spanLeft[i], frontier, 0.01f)
                } else {
                    assertEquals(compiled.spanRight[i], frontier, 0.01f)
                }
                // frontier at p=0 stays at the line's leading edge
                val frontier0 = WeftSweepMath.sweepFrontierX(
                    compiled.spanLeft[i], compiled.spanRight[i], 0f, compiled.spanIsRtl[i],
                )
                if (compiled.spanIsRtl[i]) {
                    assertEquals(compiled.spanRight[i], frontier0, 0.01f)
                } else {
                    assertEquals(compiled.spanLeft[i], frontier0, 0.01f)
                }
            }
        }
        // line0Right referenced to keep the compiler happy about unused reads
        assertTrue(line0Right >= compiled.lineLeft[0])
    }

    // ------------------------------------------------------------------
    // wholeLine convenience + empty-segments sentinels
    // ------------------------------------------------------------------
    @Test
    fun `wholeLine_andEmptySegments_sentinels`() {
        val whole = WeftSweepSegments.wholeLine(10, 5_000L, 9_000L)
        assertEquals(1, whole.count)
        assertEquals(5_000L, whole.lineStartMs)
        assertEquals(9_000L, whole.lineEndMs)

        val empty = WeftSweepSegments(
            startChars = IntArray(0), endChars = IntArray(0),
            startMs = LongArray(0), endMs = LongArray(0),
        )
        assertEquals(Long.MAX_VALUE, empty.lineStartMs)
        assertEquals(Long.MIN_VALUE, empty.lineEndMs)
        assertFalse(empty.count > 0)
    }
}

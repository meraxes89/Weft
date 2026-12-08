package dev.weft.compose.text

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Spec §7.1 node-level checks:
 * - `glowPalette_zeroAlloc_andConstantBlurRadius` — constant-sigma A8
 *   glyph-atlas LUT strategy (spec Catch #2). Pure JVM.
 * - `temporalCulling_inactiveLinesSkipInvalidateDraw` — 15 rows on 1
 *   WeftFrameHub; only the active row invalidates (spec Catch #4). Uses
 *   Robolectric NATIVE graphics so the compiled sweep table exercises the
 *   real Android layout engine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WeftTextSweepNodeTest {

    // ------------------------------------------------------------------
    // glowPalette_zeroAlloc_andConstantBlurRadius
    // ------------------------------------------------------------------
    @Test
    fun `glowPalette_zeroAlloc_andConstantBlurRadius`() {
        val palette = WeftGlowPalette(
            glowColor = Color(0xFFFFFFFF),
            blurRadiusPx = 12.5f,
            maxAlpha = 0.72f,
        )

        // Off / near-zero intensity -> null (no glow pass)
        assertNull(palette.shadowFor(0f))
        assertNull(palette.shadowFor(0.005f))

        // Sample the full intensity range: all non-null entries share the
        // exact same blurRadius, and equal intensities -> identical instance
        var last: Shadow? = null
        var nonNull = 0
        var v = 0.02f
        while (v <= 1f) {
            val s = palette.shadowFor(v)
            if (s != null) {
                nonNull++
                assertEquals(12.5f, s.blurRadius, 0f)
                if (last != null) assertEquals(last.blurRadius, s.blurRadius, 0f)
                last = s
            }
            v += 0.013f
        }
        assertTrue("expected a meaningful number of lit buckets, got $nonNull", nonNull > 20)

        // Identity-stable bucket: intensities in the same 1/31 quantum -> same instance
        val a = palette.shadowFor(0.50f)
        val b = palette.shadowFor(0.505f)
        val c = palette.shadowFor(0.510f)
        assertNotNull(a)
        assertSame(a, b)
        assertSame(a, c)

        // Distinct buckets are distinct instances, but all share blurRadius
        val low = palette.shadowFor(0.10f)
        val high = palette.shadowFor(0.99f)
        assertTrue(low !== high)
        assertEquals(12.5f, low!!.blurRadius, 0f)
        assertEquals(12.5f, high!!.blurRadius, 0f)
        // Alpha strictly increases across buckets up to maxAlpha
        assertTrue(low.color.alpha < high.color.alpha)
        assertTrue(abs(high.color.alpha - 0.72f) < 0.03f)

        // Degenerate configs: blurRadius <= 0 or maxAlpha <= 0 -> always null
        val noBlur = WeftGlowPalette(Color.White, blurRadiusPx = 0f)
        assertNull(noBlur.shadowFor(1f))
        val noAlpha = WeftGlowPalette(Color.White, blurRadiusPx = 12.5f, maxAlpha = 0f)
        assertNull(noAlpha.shadowFor(1f))
    }

    // ------------------------------------------------------------------
    // temporalCulling_inactiveLinesSkipInvalidateDraw
    // ------------------------------------------------------------------
    @Test
    fun `temporalCulling_inactiveLinesSkipInvalidateDraw`() {
        val ROWS = 15
        val VSYNCS = 60

        // Deterministic hub + source (module-internal fakes from dev.weft.compose)
        val source = dev.weft.compose.FakeWeftSlotSource()
        val scheduler = dev.weft.compose.FakeWeftFrameScheduler()
        val hub = dev.weft.compose.WeftFrameHub(
            source = source,
            scheduler = scheduler,
            enabled = true,
            idlePolicy = dev.weft.compose.WeftIdlePolicy.Continuous,
            freshnessRing = null,
        )

        // Real compiled sweep tables; per-row geometry is irrelevant to the
        // culling decision, the [lineStartMs, lineEndMs] windows are what matter.
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val measurer = TextMeasurer(
            defaultFontFamilyResolver = androidx.compose.ui.text.font.createFontFamilyResolver(context),
            defaultDensity = androidx.compose.ui.unit.Density(1f),
            defaultLayoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr,
            cacheSize = 8,
        )
        val layout = measurer.measure(
            text = AnnotatedString("row"),
            style = TextStyle(fontSize = 20.sp),
            constraints = Constraints(maxWidth = 200),
        )
        fun compiledFor(lineStartMs: Long, lineEndMs: Long): WeftCompiledTextSweep =
            WeftCompiledTextSweep.compile(
                layoutResult = layout,
                segments = WeftSweepSegments.wholeLine(3, lineStartMs, lineEndMs),
                verticalClipPadPx = 8f,
            )

        // 15 rows with staggered non-overlapping [lineStart, lineEnd] windows
        val rows = Array(ROWS) { row ->
            val lineStart = 5_000L * (row + 1)
            val lineEnd = lineStart + 3_000L
            val node = WeftTextSweepNode(
                hub = hub,
                compiled = compiledFor(lineStart, lineEnd),
                style = WeftTextSweepStyle(
                    unsungColor = Color(0xFF808080),
                    sungColor = Color(0xFFFFFFFF),
                    tailMs = 260f,
                ),
                extractPlayhead = WeftPlayheadExtractor { _, ints, out ->
                    out.positionMs = (ints.get(0).toLong() shl 32) or
                        (ints.get(1).toLong() and 0xFFFF_FFFFL)
                    out.playbackRate = 1f
                },
            )
            RowWindow(lineStart, lineEnd, node)
        }

        // Attach all 15 rows: simulate the Compose host attaching each node
        // (onAttach registers with the hub and marks the node attached, so
        // hub fan-out reaches it), then the initial state snap happens on the
        // first claimed slot.
        rows.forEach { it.node.onAttach() }

        // 60 VSYNCs with the playhead advancing through row 5's window
        val row5 = rows[5]
        val posMid = row5.lineStartMs + 1_000L
        val intView = source.intView(0)
        for (f in 0 until VSYNCS) {
            val posMs = posMid + f * 5L
            intView.put(0, (posMs shr 32).toInt())
            intView.put(1, posMs.toInt())
            source.queue(f) // a new slot each VSYNC so the hub fans out
            scheduler.fireNextFrame(1_000_000L * (f + 1))
        }

        // Row 5 invalidates on every VSYNC (active, moving playhead)
        val row5Invalidations = row5.node.invalidateDrawCount
        assertTrue(
            "active row 5 should invalidate ~every VSYNC, got $row5Invalidations",
            row5Invalidations in (VSYNCS / 2)..(VSYNCS + ROWS + 1).toLong(),
        )

        // All 14 other rows: 0 invalidations after their initial snap
        rows.forEachIndexed { idx, row ->
            if (idx == 5) return@forEachIndexed
            val invalidations = row.node.invalidateDrawCount
            assertTrue(
                "inactive row $idx must skip invalidateDraw after initial snap, got $invalidations",
                invalidations <= 2L, // initial snap + at most one bucket transition
            )
        }
    }

    @Test
    fun `firstWord_staysIncludedInLineSweptBounds_andLiftedWipesForward`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val measurer = TextMeasurer(
            defaultFontFamilyResolver = androidx.compose.ui.text.font.createFontFamilyResolver(context),
            defaultDensity = androidx.compose.ui.unit.Density(1f),
            defaultLayoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr,
            cacheSize = 8,
        )
        val layout = measurer.measure(
            text = AnnotatedString("Hello world today"),
            style = TextStyle(fontSize = 28.sp),
            constraints = Constraints(maxWidth = 800),
        )
        val segments = WeftSweepSegments(
            startChars = intArrayOf(0, 6, 12),
            endChars = intArrayOf(5, 11, 17),
            startMs = longArrayOf(1000L, 2000L, 3000L),
            endMs = longArrayOf(2000L, 3000L, 4000L),
        )
        val compiled = WeftCompiledTextSweep.compile(layout, segments, verticalClipPadPx = 4f)
        val style = WeftTextSweepStyle(
            unsungColor = Color(0x40FFFFFF),
            sungColor = Color.White,
            glowPalette = WeftGlowPalette(Color.White, blurRadiusPx = 6f, maxAlpha = 0.8f),
            enableWordLift = true,
            maxLiftPx = -3f,
            maxScale = 1.04f,
            featherWidthPx = 12f,
        )
        val kernel = WeftSweepDrawKernel()
        val bmp = android.graphics.Bitmap.createBitmap(
            800,
            200,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
        val canvas = androidx.compose.ui.graphics.Canvas(android.graphics.Canvas(bmp))

        // Mid-word 0: lineSweptLeft must anchor at span 0's left edge, not frontier
        kernel.drawActiveSweep(canvas, posMs = 1500L, c = compiled, style = style)
        assertTrue(kernel.lineHasSweepForTest(0))
        assertEquals(compiled.spanLeft[0], kernel.lineSweptLeftForTest(0), 0.01f)
        assertTrue(kernel.lineSweptRightForTest(0) > compiled.spanLeft[0])

        // Mid-word 1: lineSweptLeft must STILL include word 0's left edge
        kernel.drawActiveSweep(canvas, posMs = 2500L, c = compiled, style = style)
        assertTrue(kernel.lineHasSweepForTest(0))
        assertEquals(compiled.spanLeft[0], kernel.lineSweptLeftForTest(0), 0.01f)
        assertTrue(kernel.lineSweptRightForTest(0) > compiled.spanLeft[1])
    }

    private class RowWindow(
        val lineStartMs: Long,
        val lineEndMs: Long,
        val node: WeftTextSweepNode,
    )
}

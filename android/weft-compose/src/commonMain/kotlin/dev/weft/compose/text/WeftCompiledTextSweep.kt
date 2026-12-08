package dev.weft.compose.text

import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import kotlin.math.max
import kotlin.math.min

/**
 * Domain-agnostic, primitive-packed timing descriptor for a single laid-out
 * text block. Built once per lyric line / track change (NEVER per frame).
 *
 * Invariants:
 * - All arrays have length == [count] (except optional [emphasis] which may be null).
 * - [startChars][i] < [endChars][i] <= text.length.
 * - [startMs][i] <= [endMs][i]; segments are ordered chronologically by [startMs].
 */
@Immutable
public class WeftSweepSegments(
    public val startChars: IntArray,
    public val endChars: IntArray,
    public val startMs: LongArray,
    public val endMs: LongArray,
    /** Optional per-segment emphasis weight in [0f..1f] scaling lift/bounce/glow intensity. */
    public val emphasis: FloatArray? = null,
) {
    public val count: Int get() = startChars.size

    init {
        val n = startChars.size
        require(endChars.size == n && startMs.size == n && endMs.size == n) {
            "WeftSweepSegments arrays must have identical length (got $n)"
        }
        if (emphasis != null) {
            require(emphasis.size == n) { "emphasis length (${emphasis.size}) != count ($n)" }
        }
    }

    public val lineStartMs: Long = if (count > 0) startMs[0] else Long.MAX_VALUE
    public val lineEndMs: Long = if (count > 0) {
        var maxEnd = Long.MIN_VALUE
        for (i in 0 until count) {
            if (endMs[i] > maxEnd) maxEnd = endMs[i]
        }
        maxEnd
    } else Long.MIN_VALUE

    public companion object {
        /** Convenience for line-level sweep without word timestamps (e.g. uniform linear sweep). */
        public fun wholeLine(textLength: Int, startMs: Long, endMs: Long): WeftSweepSegments =
            WeftSweepSegments(
                startChars = intArrayOf(0),
                endChars = intArrayOf(textLength.coerceAtLeast(1)),
                startMs = longArrayOf(startMs),
                endMs = longArrayOf(endMs.coerceAtLeast(startMs)),
            )
    }
}

/**
 * Layout-compiled geometry table for `WeftTextSweepNode`.
 *
 * Every timed segment is pre-resolved into 1..K visual-line sub-spans with
 * exact pixel bounds, BiDi direction, and parent segment timing. During
 * 120 Hz draw(), ZERO calls to `TextLayoutResult.getHorizontalPosition()`
 * or `getBoundingBox()` are made (spec Catch #3).
 *
 * @param layoutResult the whole shaped paragraph — painted directly so
 * Indic/Devanagari shirorekha, matras, Arabic ligatures, and emoji ZWJ
 * clusters keep 100% of their HarfBuzz/ICU shaping.
 */
internal class WeftCompiledTextSweep private constructor(
    val layoutResult: TextLayoutResult,
    val lineCount: Int,
    // Per-visual-line geometry (length = lineCount)
    val lineLeft: FloatArray,
    val lineRight: FloatArray,
    val lineTop: FloatArray,
    val lineBottom: FloatArray,
    val lineIsRtl: BooleanArray,
    // Compiled visual sub-spans (length = spanCount; handles wrapped words)
    val spanCount: Int,
    val spanLine: IntArray,
    val spanSegIndex: IntArray,
    val spanLeft: FloatArray,
    val spanRight: FloatArray,
    val spanTop: FloatArray,
    val spanBottom: FloatArray,
    val spanIsRtl: BooleanArray,
    val spanStartMs: LongArray,
    val spanEndMs: LongArray,
    val spanEmphasis: FloatArray,
    val lineStartMs: Long,
    val lineEndMs: Long,
) {
    companion object {
        /**
         * Resolves `(TextLayoutResult, WeftSweepSegments)` into flat primitive
         * arrays of per-visual-line sub-spans. Called at layout time only
         * (on `TextLayoutResult` or `WeftSweepSegments` identity change).
         *
         * Line-end offsets resolve via `getLineRight/getLineLeft` (never the
         * wrapped-position glitch of `getHorizontalPosition(endOffset)`),
         * mid-line anchors use `getHorizontalPosition` with a
         * `getBoundingBox` edge fallback guarding zero-width trailing
         * combining marks (Indic matras), and every span enforces
         * `left <= right` clamped into its visual line.
         */
        fun compile(
            layoutResult: TextLayoutResult,
            segments: WeftSweepSegments,
            verticalClipPadPx: Float,
        ): WeftCompiledTextSweep {
            val textLen = layoutResult.layoutInput.text.length
            val lc = layoutResult.lineCount

            val lLeft = FloatArray(lc)
            val lRight = FloatArray(lc)
            val lTop = FloatArray(lc)
            val lBottom = FloatArray(lc)
            val lRtl = BooleanArray(lc)

            for (line in 0 until lc) {
                lLeft[line] = layoutResult.getLineLeft(line)
                lRight[line] = layoutResult.getLineRight(line)
                lTop[line] = (layoutResult.getLineTop(line) - verticalClipPadPx).coerceAtLeast(0f)
                lBottom[line] = layoutResult.getLineBottom(line) + verticalClipPadPx
                val lineStartOff = layoutResult.getLineStart(line).coerceIn(0, (textLen - 1).coerceAtLeast(0))
                lRtl[line] = if (textLen > 0) {
                    layoutResult.getParagraphDirection(lineStartOff) == ResolvedTextDirection.Rtl
                } else false
            }

            // First pass: count visual-line sub-spans (usually == segments.count; > count only if a word wraps)
            var totalSpans = 0
            val segCount = segments.count
            for (s in 0 until segCount) {
                if (textLen == 0) break
                val cStart = segments.startChars[s].coerceIn(0, textLen - 1)
                val cEnd = segments.endChars[s].coerceIn(cStart + 1, textLen)
                val firstLine = layoutResult.getLineForOffset(cStart)
                val lastLine = layoutResult.getLineForOffset((cEnd - 1).coerceAtLeast(cStart))
                totalSpans += (lastLine - firstLine + 1)
            }

            val sLine = IntArray(totalSpans)
            val sSegIdx = IntArray(totalSpans)
            val sLeft = FloatArray(totalSpans)
            val sRight = FloatArray(totalSpans)
            val sTop = FloatArray(totalSpans)
            val sBottom = FloatArray(totalSpans)
            val sRtl = BooleanArray(totalSpans)
            val sStartMs = LongArray(totalSpans)
            val sEndMs = LongArray(totalSpans)
            val sEmphasis = FloatArray(totalSpans)

            var out = 0
            for (s in 0 until segCount) {
                if (textLen == 0) break
                val cStart = segments.startChars[s].coerceIn(0, textLen - 1)
                val cEnd = segments.endChars[s].coerceIn(cStart + 1, textLen)
                val segStartMs = segments.startMs[s]
                val segEndMs = max(segStartMs, segments.endMs[s])
                val segEmph = segments.emphasis?.get(s) ?: 1f

                val firstLine = layoutResult.getLineForOffset(cStart)
                val lastLine = layoutResult.getLineForOffset((cEnd - 1).coerceAtLeast(cStart))
                val totalChars = (cEnd - cStart).coerceAtLeast(1)

                for (line in firstLine..lastLine) {
                    val lineStartOff = layoutResult.getLineStart(line)
                    val lineVisibleEnd = layoutResult.getLineEnd(line, visibleEnd = true)
                    val subStart = max(cStart, lineStartOff)
                    val subEnd = min(cEnd, lineVisibleEnd).coerceAtLeast(subStart + 1).coerceAtMost(textLen)

                    val isRtl = layoutResult.getBidiRunDirection(subStart) == ResolvedTextDirection.Rtl

                    // Safe start/end X avoiding wrapped-line X=0 snap & Indic/Arabic ligature inversion
                    val xStart = if (subStart == lineStartOff) {
                        if (isRtl) lRight[line] else lLeft[line]
                    } else {
                        layoutResult.getHorizontalPosition(subStart, usePrimaryDirection = true)
                    }

                    val xEnd = if (subEnd >= lineVisibleEnd) {
                        if (isRtl) lLeft[line] else lRight[line]
                    } else {
                        // Use bounding box of the final character on this line as fallback anchor
                        val posEnd = layoutResult.getHorizontalPosition(subEnd, usePrimaryDirection = false)
                        val lastBox = layoutResult.getBoundingBox((subEnd - 1).coerceIn(0, textLen - 1))
                        val boxEdge = if (isRtl) lastBox.left else lastBox.right
                        // Guard against zero-width trailing combining marks (Indic matras)
                        if (absDiff(posEnd, xStart) < 0.5f && absDiff(boxEdge, xStart) > 0.5f) {
                            boxEdge
                        } else {
                            posEnd
                        }
                    }

                    val minX = min(xStart, xEnd).coerceIn(lLeft[line], lRight[line])
                    val maxX = max(xStart, xEnd).coerceIn(minX, lRight[line])

                    // Proportionally subdivide duration if a single word wraps across visual lines
                    val dur = segEndMs - segStartMs
                    val fracStart = (subStart - cStart).toDouble() / totalChars
                    val fracEnd = (subEnd - cStart).toDouble() / totalChars

                    sLine[out] = line
                    sSegIdx[out] = s
                    sLeft[out] = minX
                    sRight[out] = maxX
                    sTop[out] = lTop[line]
                    sBottom[out] = lBottom[line]
                    sRtl[out] = isRtl
                    sStartMs[out] = segStartMs + (dur * fracStart).toLong()
                    sEndMs[out] = segStartMs + (dur * fracEnd).toLong()
                    sEmphasis[out] = segEmph
                    out++
                }
            }

            return WeftCompiledTextSweep(
                layoutResult = layoutResult,
                lineCount = lc,
                lineLeft = lLeft,
                lineRight = lRight,
                lineTop = lTop,
                lineBottom = lBottom,
                lineIsRtl = lRtl,
                spanCount = out,
                spanLine = sLine,
                spanSegIndex = sSegIdx,
                spanLeft = sLeft,
                spanRight = sRight,
                spanTop = sTop,
                spanBottom = sBottom,
                spanIsRtl = sRtl,
                spanStartMs = sStartMs,
                spanEndMs = sEndMs,
                spanEmphasis = sEmphasis,
                lineStartMs = segments.lineStartMs,
                lineEndMs = segments.lineEndMs,
            )
        }

        private fun absDiff(a: Float, b: Float): Float = if (a >= b) a - b else b - a
    }
}

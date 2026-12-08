package dev.weft.compose.text

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.text.TextLayoutResult
import dev.weft.FreshnessRing
import dev.weft.WeftFloatView
import dev.weft.WeftIntView
import dev.weft.WeftWakeCallback
import dev.weft.compose.WeftFrameCallback
import dev.weft.compose.WeftFrameHub
import dev.weft.compose.WeftFrameScheduler
import dev.weft.compose.WeftIdlePolicy
import dev.weft.compose.defaultWeftFrameScheduler
import dev.weft.weftNanoTime

/** Temporal bucket of a lyric row relative to its [lineStartMs, lineEndMs + tailMs] window. */
internal object WeftTemporalBucket {
    const val BEFORE = 0
    const val ACTIVE = 1
    const val AFTER = 2
}

/**
 * Hub-subscribed draw-phase lyric sweep node (spec §2.4).
 *
 * Lifecycle:
 * - `onHubSlot` (hub's single VSYNC claim): computes the dead-reckoned
 *   `effectivePosMs` and the temporal bucket; rows whose bucket is unchanged
 *   return immediately — 0 `invalidateDraw()` on steady/idle frames (out of
 *   15 visible LazyColumn rows, 14 sleep at 0 CPU / 0 GPU cost).
 * - `ContentDrawScope.draw()`: renders the whole-paragraph
 *   `TextLayoutResult` in 3 passes (base unsung + resting swept +
 *   lifted/scaled active word) using hardware `clipOutRect` punch-outs.
 *
 * All per-frame state lives in node-owned primitive fields; `lifted*`
 * scratch arrays are sized once per compile (16 slots — at most 1–2 words
 * are lifted at any instant).
 */
internal class WeftTextSweepNode(
    private var hub: WeftFrameHub,
    private var compiled: WeftCompiledTextSweep,
    private var style: WeftTextSweepStyle,
    private var extractPlayhead: WeftPlayheadExtractor,
    private val sample: WeftPlayheadSample = WeftPlayheadSample(),
) : Modifier.Node(), DrawModifierNode, WeftFrameHub.WeftHubSubscriber {

    override val shouldAutoInvalidate: Boolean = false

    override var prevSub: WeftFrameHub.WeftHubSubscriber? = null
    override var nextSub: WeftFrameHub.WeftHubSubscriber? = null

    // Temporal culling state (0 B on steady frames)
    private var currentPosMs: Long = Long.MIN_VALUE
    private var lastDrawnBucket: Int = Int.MIN_VALUE
    private var needsInitialSnap: Boolean = true

    // Per-draw kernel (sized once per compile, 0 B/frame)
    private val drawKernel = WeftSweepDrawKernel()

    // Test/telemetry hooks
    internal var invalidateDrawCount: Long = 0L
        private set

    fun updateConfig(
        newHub: WeftFrameHub,
        newCompiled: WeftCompiledTextSweep,
        newStyle: WeftTextSweepStyle,
        newExtractor: WeftPlayheadExtractor,
    ) {
        val hubChanged = newHub !== hub
        if (hubChanged) {
            hub.detach(this)
            newHub.attach(this)
            needsInitialSnap = true
            lastDrawnBucket = Int.MIN_VALUE
        }
        subscribed = isAttached || subscribed
        hub = newHub
        if (newCompiled !== compiled) {
            compiled = newCompiled
            drawKernel.resizeScratch(newCompiled.lineCount)
            needsInitialSnap = true
            lastDrawnBucket = Int.MIN_VALUE
        }
        style = newStyle
        extractPlayhead = newExtractor
    }

    override fun onAttach() {
        drawKernel.resizeScratch(compiled.lineCount)
        subscribed = true
        hub.attach(this)
    }

    override fun onDetach() {
        subscribed = false
        hub.detach(this)
    }

    /**
     * Enabled while subscribed: set in [onAttach] (runs under the Compose
     * host's attach lifecycle; the temporal culling tests call it directly)
     * and cleared in [onDetach].
     */
    private var subscribed: Boolean = false

    override val isSubscriberEnabled: Boolean
        get() = subscribed

    override fun onHubSlot(
        slot: Int,
        floats: WeftFloatView,
        ints: WeftIntView,
        frameTimeNanos: Long,
        prodTsNs: Long,
    ) {
        extractPlayhead.extract(floats, ints, sample)

        // Bounded dead-reckoning: pEff = pSlot + clamp(ageMs, 0, max) * rate
        val ageMs = when {
            prodTsNs <= 0L -> 0L
            frameTimeNanos > prodTsNs -> (frameTimeNanos - prodTsNs) / 1_000_000L
            else -> 0L
        }
        val extrapolate = (ageMs.coerceIn(0L, style.maxExtrapolationMs)) * sample.playbackRate
        val effectivePosMs = sample.positionMs + extrapolate.toLong()

        val tail = style.tailMs
        val lineStart = compiled.lineStartMs
        val lineEndWithTail = compiled.lineEndMs + tail

        val bucket = when {
            effectivePosMs < lineStart -> WeftTemporalBucket.BEFORE
            effectivePosMs <= lineEndWithTail -> WeftTemporalBucket.ACTIVE
            else -> WeftTemporalBucket.AFTER
        }

        // Temporal culling (spec Catch #4): only the ACTIVE row invalidates
        // every VSYNC (the moving sweep frontier is recomputed in draw());
        // BEFORE/AFTER rows return on an unchanged bucket — 0 invalidateDraw
        // after their initial state snap.
        if (bucket != WeftTemporalBucket.ACTIVE && bucket == lastDrawnBucket && !needsInitialSnap) {
            return
        }
        needsInitialSnap = false
        currentPosMs = effectivePosMs
        lastDrawnBucket = bucket
        invalidateDrawCount++
        invalidateDraw()
    }

    /** Internal for direct unit-testing of the bucket decision without a Compose host. */
    internal fun computeBucket(effectivePosMs: Long): Int = when {
        effectivePosMs < compiled.lineStartMs -> WeftTemporalBucket.BEFORE
        effectivePosMs <= compiled.lineEndMs + style.tailMs -> WeftTemporalBucket.ACTIVE
        else -> WeftTemporalBucket.AFTER
    }

    override fun ContentDrawScope.draw() {
        drawKernel.draw(
            canvas = drawContext.canvas,
            bucket = lastDrawnBucket,
            posMs = currentPosMs,
            compiled = compiled,
            style = style,
        )
        drawContent()
    }
}

// ---------------------------------------------------------------------------
// Public Modifier.weftTextSweep entry points
// ---------------------------------------------------------------------------

/**
 * Hub-backed (recommended for LazyColumn lyrics): every visible row attaches
 * to the ONE [WeftFrameHub] claim pass — 1 hazard pin, 1 Choreographer
 * across 15+ rows (spec Catch #4).
 *
 * Recomposition-safe: the `ModifierNodeElement.update` path only swaps
 * compiled table/style/extractor references; `shouldAutoInvalidate = false`
 * keeps layout untouched.
 */
public fun Modifier.weftTextSweep(
    hub: WeftFrameHub,
    layoutResult: TextLayoutResult,
    segments: WeftSweepSegments,
    style: WeftTextSweepStyle,
    extractPlayhead: WeftPlayheadExtractor,
): Modifier = this then WeftTextSweepElement(
    hub = hub,
    layoutResult = layoutResult,
    segments = segments,
    style = style,
    extractPlayhead = extractPlayhead,
)

private data class WeftTextSweepElement(
    private val hub: WeftFrameHub,
    private val layoutResult: TextLayoutResult,
    private val segments: WeftSweepSegments,
    private val style: WeftTextSweepStyle,
    private val extractPlayhead: WeftPlayheadExtractor,
) : ModifierNodeElement<WeftTextSweepNode>() {

    // Layout-time compilation: runs on Element create/update (recomposition
    // of inputs), never inside draw(). The node's draw path consumes only
    // the flat primitive arrays.
    private fun compiled(): WeftCompiledTextSweep = WeftCompiledTextSweep.compile(
        layoutResult = layoutResult,
        segments = segments,
        verticalClipPadPx = style.verticalClipPadPx,
    )

    override fun create(): WeftTextSweepNode =
        WeftTextSweepNode(hub, compiled(), style, extractPlayhead)

    override fun update(node: WeftTextSweepNode) {
        node.updateConfig(hub, compiled(), style, extractPlayhead)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftTextSweep"
        properties["hub"] = hub
        properties["style"] = style
        properties["segmentCount"] = segments.count
        properties["lineCount"] = layoutResult.lineCount
    }
}

// ---------------------------------------------------------------------------
// Standalone single-reader overload (AppleMusicLyricStrip): own Choreographer
// ---------------------------------------------------------------------------

/**
 * Standalone single-reader sweep driver: one `Choreographer.FrameCallback`
 * claiming straight from a [dev.weft.WeftSlotReader] (AutoPark by default so
 * an idle strip is not pinned at 120 Hz).
 *
 * Shares the node's temporal-culling + 3-pass draw logic; only the claim
 * source differs (direct reader claim vs hub fan-out).
 */
internal class WeftTextSweepStandaloneNode(
    private var reader: dev.weft.WeftSlotReader,
    private var compiled: WeftCompiledTextSweep,
    private var style: WeftTextSweepStyle,
    private var extractPlayhead: WeftPlayheadExtractor,
    private var enabled: Boolean,
    private var idlePolicy: WeftIdlePolicy,
    private var freshnessRing: FreshnessRing?,
    private val sample: WeftPlayheadSample = WeftPlayheadSample(),
    private val scheduler: WeftFrameScheduler = defaultWeftFrameScheduler(),
) : Modifier.Node(), DrawModifierNode, WeftFrameCallback {

    override val shouldAutoInvalidate: Boolean = false

    /** Current reader identity — lets Element.update detect reader swaps. */
    val currentReader: dev.weft.WeftSlotReader get() = reader

    private var activeSlot: Int = SLOT_NONE_SENTINEL
    private var callbackScheduled: Boolean = false
    private var consecutiveIdleFrames: Int = 0
    private var parked: Boolean = false
    private var channelClosed: Boolean = false
    private var attachedOnce: Boolean = false

    // Temporal culling state (mirrors the hub node)
    private var currentPosMs: Long = Long.MIN_VALUE
    private var lastDrawnBucket: Int = Int.MIN_VALUE
    private var needsInitialSnap: Boolean = true

    // Per-draw kernel (same 0 B/frame implementation as WeftTextSweepNode)
    private val drawKernel = WeftSweepDrawKernel()

    internal var invalidateDrawCount: Long = 0L
        private set

    fun updateConfig(
        newReader: dev.weft.WeftSlotReader?,
        newCompiled: WeftCompiledTextSweep,
        newStyle: WeftTextSweepStyle,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        newExtractor: WeftPlayheadExtractor,
    ) {
        if (newReader != null && newReader !== reader) {
            releaseActiveSlot()
            unscheduleFrame()
            reader = newReader
            if (isAttached) {
                needsInitialSnap = true
                lastDrawnBucket = Int.MIN_VALUE
                channelClosed = false
                claimImmediate()
                scheduleFrame()
            }
        }
        if (newCompiled !== compiled) {
            compiled = newCompiled
            drawKernel.resizeScratch(newCompiled.lineCount)
            needsInitialSnap = true
            lastDrawnBucket = Int.MIN_VALUE
        }
        style = newStyle
        enabled = newEnabled
        idlePolicy = newIdlePolicy
        freshnessRing = newFreshnessRing
        extractPlayhead = newExtractor

        if (!isAttached) return
        if (!enabled) {
            unscheduleFrame()
            releaseActiveSlot()
            return
        }
        if (newReader != null || channelClosed) {
            channelClosed = false
            claimImmediate()
            scheduleFrame()
        }
    }

    override fun onAttach() {
        attachedOnce = true
        drawKernel.resizeScratch(compiled.lineCount)
        claimImmediate()
        if (enabled) scheduleFrame()
    }

    override fun onDetach() {
        unscheduleFrame()
        releaseActiveSlot()
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackScheduled = false
        if (!isAttached || !enabled) return

        val claimStartNs = if (freshnessRing != null) weftNanoTime() else 0L
        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot == SLOT_CLOSED_SENTINEL) {
            activeSlot = SLOT_NONE_SENTINEL
            channelClosed = true
            return
        }
        if (nextSlot >= 0) {
            consecutiveIdleFrames = 0
            parked = false
            activeSlot = nextSlot
            freshnessRing?.record(
                frameTimeNanos, reader.slotProdTimestampNs(nextSlot), claimStartNs,
            )
            handleSlot(
                floats = reader.floatView(nextSlot),
                ints = reader.intView(nextSlot),
                frameTimeNanos = frameTimeNanos,
                prodTsNs = reader.slotProdTimestampNs(nextSlot),
            )
            scheduleFrame()
            return
        }
        // No new slot: idle VSYNC -> 0 invalidateDraw
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark && policy.wakeChannel != null) {
            if (++consecutiveIdleFrames >= policy.idleFrames) {
                releaseActiveSlot()
                parked = true
                policy.wakeChannel.armWakeCallback(wakeRunnable)
                val lateSlot = reader.claimNext(SLOT_NONE_SENTINEL)
                if (lateSlot >= 0) {
                    policy.wakeChannel.disarmWakeCallback(wakeRunnable)
                    parked = false
                    activeSlot = lateSlot
                    handleSlot(
                        reader.floatView(lateSlot),
                        reader.intView(lateSlot),
                        weftNanoTime(),
                        reader.slotProdTimestampNs(lateSlot),
                    )
                    scheduleFrame()
                }
                return
            }
        }
        scheduleFrame()
    }

    private val wakeRunnable = WeftWakeCallback {
        if (isAttached && enabled && !callbackScheduled) {
            consecutiveIdleFrames = 0
            parked = false
            claimImmediate()
            scheduleFrame()
        }
    }

    private fun claimImmediate() {
        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot == SLOT_CLOSED_SENTINEL) {
            activeSlot = SLOT_NONE_SENTINEL
            channelClosed = true
            return
        }
        if (nextSlot >= 0) {
            activeSlot = nextSlot
            handleSlot(
                reader.floatView(nextSlot),
                reader.intView(nextSlot),
                weftNanoTime(),
                reader.slotProdTimestampNs(nextSlot),
            )
        }
    }

    private fun handleSlot(
        floats: WeftFloatView,
        ints: WeftIntView,
        frameTimeNanos: Long,
        prodTsNs: Long,
    ) {
        extractPlayhead.extract(floats, ints, sample)
        val ageMs = when {
            prodTsNs <= 0L -> 0L
            frameTimeNanos > prodTsNs -> (frameTimeNanos - prodTsNs) / 1_000_000L
            else -> 0L
        }
        val extrapolate = ageMs.coerceIn(0L, style.maxExtrapolationMs) * sample.playbackRate
        val effectivePosMs = sample.positionMs + extrapolate.toLong()

        val bucket = when {
            effectivePosMs < compiled.lineStartMs -> WeftTemporalBucket.BEFORE
            effectivePosMs <= compiled.lineEndMs + style.tailMs -> WeftTemporalBucket.ACTIVE
            else -> WeftTemporalBucket.AFTER
        }
        if (bucket == lastDrawnBucket && !needsInitialSnap) return
        needsInitialSnap = false
        currentPosMs = effectivePosMs
        lastDrawnBucket = bucket
        invalidateDrawCount++
        invalidateDraw()
    }

    private fun scheduleFrame() {
        if (!callbackScheduled && isAttached && enabled && !channelClosed) {
            callbackScheduled = true
            scheduler.postFrameCallback(this)
        }
    }

    private fun unscheduleFrame() {
        if (callbackScheduled) {
            callbackScheduled = false
            scheduler.removeFrameCallback(this)
        }
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = SLOT_NONE_SENTINEL
            reader.releaseSlot(slot)
        }
    }

    override fun ContentDrawScope.draw() {
        drawKernel.draw(
            canvas = drawContext.canvas,
            bucket = lastDrawnBucket,
            posMs = currentPosMs,
            compiled = compiled,
            style = style,
        )
        drawContent()
    }

    private companion object {
        const val SLOT_NONE_SENTINEL = -1
        const val SLOT_CLOSED_SENTINEL = -2
    }
}

/** Standalone single-reader overload (e.g. AppleMusicLyricStrip inside basicMarquee). */
@Suppress("unused") // style params are used via the element data class
public fun Modifier.weftTextSweep(
    reader: dev.weft.WeftSlotReader,
    layoutResult: TextLayoutResult,
    segments: WeftSweepSegments,
    style: WeftTextSweepStyle,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.AutoPark(),
    freshnessRing: FreshnessRing? = null,
    extractPlayhead: WeftPlayheadExtractor,
): Modifier = this then WeftTextSweepStandaloneElement(
    reader = reader,
    layoutResult = layoutResult,
    segments = segments,
    style = style,
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    extractPlayhead = extractPlayhead,
)

private data class WeftTextSweepStandaloneElement(
    private val reader: dev.weft.WeftSlotReader,
    private val layoutResult: TextLayoutResult,
    private val segments: WeftSweepSegments,
    private val style: WeftTextSweepStyle,
    private val enabled: Boolean,
    private val idlePolicy: WeftIdlePolicy,
    private val freshnessRing: FreshnessRing?,
    private val extractPlayhead: WeftPlayheadExtractor,
) : ModifierNodeElement<WeftTextSweepStandaloneNode>() {

    private fun compiled(): WeftCompiledTextSweep = WeftCompiledTextSweep.compile(
        layoutResult = layoutResult,
        segments = segments,
        verticalClipPadPx = style.verticalClipPadPx,
    )

    override fun create(): WeftTextSweepStandaloneNode =
        WeftTextSweepStandaloneNode(reader, compiled(), style, extractPlayhead, enabled, idlePolicy, freshnessRing)

    override fun update(node: WeftTextSweepStandaloneNode) {
        node.updateConfig(
            newReader = if (reader !== node.currentReader) reader else null,
            newCompiled = compiled(),
            newStyle = style,
            newEnabled = enabled,
            newIdlePolicy = idlePolicy,
            newFreshnessRing = freshnessRing,
            newExtractor = extractPlayhead,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftTextSweep"
        properties["enabled"] = enabled
        properties["idlePolicy"] = idlePolicy
        properties["segmentCount"] = segments.count
    }
}

/**
 * Shared 0 B/frame draw kernel used by both [WeftTextSweepNode] and
 * [WeftTextSweepStandaloneNode]. Computes per-line swept bounds (including the
 * first word `[spanLeft, frontier]` / `[frontier, spanRight]`), punches out
 * active lifted spans, and renders a soft feathered wipe across the moving
 * frontier without per-frame allocations.
 */
internal class WeftSweepDrawKernel {
    private var lineSweptLeft: FloatArray = FloatArray(0)
    private var lineSweptRight: FloatArray = FloatArray(0)
    private var lineHasSweep: BooleanArray = BooleanArray(0)
    private var lineHasActiveEdge: BooleanArray = BooleanArray(0)
    private var lineActiveFrontierX: FloatArray = FloatArray(0)
    private var lineActiveSpanLeft: FloatArray = FloatArray(0)
    private var lineActiveSpanRight: FloatArray = FloatArray(0)
    private var lineActiveIsRtl: BooleanArray = BooleanArray(0)

    private val liftedSpanIndices = IntArray(MAX_LIFTED_SPANS)
    private val liftedScale = FloatArray(MAX_LIFTED_SPANS)
    private val liftedDy = FloatArray(MAX_LIFTED_SPANS)
    private val liftedGlow = FloatArray(MAX_LIFTED_SPANS)
    private val liftedFrontierX = FloatArray(MAX_LIFTED_SPANS)
    private val liftedProgress = FloatArray(MAX_LIFTED_SPANS)
    private var liftedCount = 0

    private var cachedStyle: WeftTextSweepStyle? = null
    private val featherSungColors = Array(FEATHER_STEPS) { androidx.compose.ui.graphics.Color.Transparent }

    fun resizeScratch(lineCount: Int) {
        if (lineSweptLeft.size != lineCount) {
            lineSweptLeft = FloatArray(lineCount)
            lineSweptRight = FloatArray(lineCount)
            lineHasSweep = BooleanArray(lineCount)
            lineHasActiveEdge = BooleanArray(lineCount)
            lineActiveFrontierX = FloatArray(lineCount)
            lineActiveSpanLeft = FloatArray(lineCount)
            lineActiveSpanRight = FloatArray(lineCount)
            lineActiveIsRtl = BooleanArray(lineCount)
        }
    }

    private fun ensureFeatherColors(style: WeftTextSweepStyle) {
        if (cachedStyle === style) return
        cachedStyle = style
        val baseAlpha = style.sungColor.alpha
        for (s in 0 until FEATHER_STEPS) {
            val frac = 1f - (s + 0.5f) / FEATHER_STEPS
            featherSungColors[s] = style.sungColor.copy(alpha = baseAlpha * frac)
        }
    }

    fun draw(
        canvas: Canvas,
        bucket: Int,
        posMs: Long,
        compiled: WeftCompiledTextSweep,
        style: WeftTextSweepStyle,
    ) {
        when (bucket) {
            WeftTemporalBucket.BEFORE ->
                paintParagraph(canvas, compiled.layoutResult, style.unsungColor, null)
            WeftTemporalBucket.AFTER ->
                paintParagraph(canvas, compiled.layoutResult, style.sungColor, null)
            else -> drawActiveSweep(canvas, posMs, compiled, style)
        }
    }

    /** Spec §2.4 Step A–D: the 3-pass active sweep, strictly 0 B/frame. */
    internal fun drawActiveSweep(
        canvas: Canvas,
        posMs: Long,
        c: WeftCompiledTextSweep,
        style: WeftTextSweepStyle,
    ) {
        resizeScratch(c.lineCount)
        ensureFeatherColors(style)

        // ---- Step A: line frontiers & lifted spans (pure float math, 0 B) ----
        for (line in 0 until c.lineCount) {
            lineHasSweep[line] = false
            lineHasActiveEdge[line] = false
            lineSweptLeft[line] = c.lineLeft[line]
            lineSweptRight[line] = c.lineLeft[line]
        }
        liftedCount = 0
        for (i in 0 until c.spanCount) {
            val progress = WeftSweepMath.segmentProgress(
                posMs.toDouble(), c.spanStartMs[i], c.spanEndMs[i],
            )
            if (progress <= 0f) continue
            val frontier = WeftSweepMath.sweepFrontierX(
                c.spanLeft[i], c.spanRight[i], progress, c.spanIsRtl[i],
            )
            val spanSweptLeft = if (c.spanIsRtl[i]) frontier else c.spanLeft[i]
            val spanSweptRight = if (c.spanIsRtl[i]) c.spanRight[i] else frontier
            val line = c.spanLine[i]
            if (lineHasSweep[line]) {
                if (spanSweptLeft < lineSweptLeft[line]) lineSweptLeft[line] = spanSweptLeft
                if (spanSweptRight > lineSweptRight[line]) lineSweptRight[line] = spanSweptRight
            } else {
                lineHasSweep[line] = true
                lineSweptLeft[line] = spanSweptLeft
                lineSweptRight[line] = spanSweptRight
            }
            if (progress < 1f) {
                lineHasActiveEdge[line] = true
                lineActiveFrontierX[line] = frontier
                lineActiveSpanLeft[line] = c.spanLeft[i]
                lineActiveSpanRight[line] = c.spanRight[i]
                lineActiveIsRtl[line] = c.spanIsRtl[i]
            }

            if (style.enableWordLift && liftedCount < MAX_LIFTED_SPANS) {
                val env = WeftSweepMath.emphasisEnvelope(
                    posMs.toDouble(), c.spanStartMs[i], c.spanEndMs[i],
                    style.attackMs, style.tailMs,
                ) * c.spanEmphasis[i]
                if (env > 0.01f) {
                    val k = liftedCount
                    liftedSpanIndices[k] = i
                    liftedDy[k] = style.maxLiftPx * env
                    liftedScale[k] = 1f + (style.maxScale - 1f) * env
                    liftedGlow[k] = env
                    liftedFrontierX[k] = frontier
                    liftedProgress[k] = progress
                    liftedCount++
                }
            }
        }

        // ---- Step B: Pass 1 — unsung base with ghost-free punch-out ----
        if (liftedCount > 0) {
            canvas.save()
            for (k in 0 until liftedCount) {
                val i = liftedSpanIndices[k]
                canvas.clipRect(c.spanLeft[i], c.spanTop[i], c.spanRight[i], c.spanBottom[i], ClipOp.Difference)
            }
            paintParagraph(canvas, c.layoutResult, style.unsungColor, null)
            canvas.restore()
        } else {
            paintParagraph(canvas, c.layoutResult, style.unsungColor, null)
        }

        // ---- Step C: Pass 2 — resting swept text per visual line + resting glow ----
        val restingGlow = style.glowPalette?.shadowFor(RESTING_GLOW_INTENSITY)
        for (line in 0 until c.lineCount) {
            if (!lineHasSweep[line]) continue
            if (!style.enableWordLift && lineHasActiveEdge[line] && style.featherWidthPx > 0f) {
                val isRtl = lineActiveIsRtl[line]
                val spanW = (lineActiveSpanRight[line] - lineActiveSpanLeft[line]).coerceAtLeast(0f)
                val halfFeather = minOf(style.featherWidthPx * 0.5f, spanW * 0.35f)
                val bandStart = (lineActiveFrontierX[line] - halfFeather).coerceAtLeast(lineActiveSpanLeft[line])
                val bandEnd = (lineActiveFrontierX[line] + halfFeather).coerceAtMost(lineActiveSpanRight[line])
                val coreLeft = if (isRtl) bandEnd else lineSweptLeft[line]
                val coreRight = if (isRtl) lineSweptRight[line] else bandStart
                if (coreRight > coreLeft) {
                    canvas.save()
                    canvas.clipRect(coreLeft, c.lineTop[line], coreRight, c.lineBottom[line])
                    paintParagraph(canvas, c.layoutResult, style.sungColor, restingGlow)
                    canvas.restore()
                }
                if (bandEnd > bandStart + 0.5f) {
                    drawFeatherBand(canvas, c.layoutResult, bandStart, bandEnd, c.lineTop[line], c.lineBottom[line], isRtl)
                }
                continue
            }

            canvas.save()
            canvas.clipRect(
                lineSweptLeft[line], c.lineTop[line],
                lineSweptRight[line], c.lineBottom[line],
            )
            for (k in 0 until liftedCount) {
                val i = liftedSpanIndices[k]
                if (c.spanLine[i] == line) {
                    canvas.clipRect(c.spanLeft[i], c.spanTop[i], c.spanRight[i], c.spanBottom[i], ClipOp.Difference)
                }
            }
            paintParagraph(canvas, c.layoutResult, style.sungColor, restingGlow)
            canvas.restore()
        }

        // ---- Step D: Pass 3 — active lifted/bouncing segments ----
        for (k in 0 until liftedCount) {
            val i = liftedSpanIndices[k]
            val progress = liftedProgress[k]
            val frontier = liftedFrontierX[k]
            val isRtl = c.spanIsRtl[i]
            val cx = (c.spanLeft[i] + c.spanRight[i]) * 0.5f
            val cy = (c.spanTop[i] + c.spanBottom[i]) * 0.5f
            val glow = style.glowPalette?.shadowFor(liftedGlow[k])

            val spanW = (c.spanRight[i] - c.spanLeft[i]).coerceAtLeast(0f)
            val halfFeather =
                if (progress > 0f && progress < 1f && style.featherWidthPx > 0f) {
                    minOf(style.featherWidthPx * 0.5f, spanW * 0.35f)
                } else {
                    0f
                }
            val bandStart = (frontier - halfFeather).coerceAtLeast(c.spanLeft[i])
            val bandEnd = (frontier + halfFeather).coerceAtMost(c.spanRight[i])

            canvas.save()
            canvas.translate(0f, liftedDy[k])
            canvas.translate(cx, cy)
            canvas.scale(liftedScale[k], liftedScale[k])
            canvas.translate(-cx, -cy)

            if (progress < 1f) {
                val unsungLeft = if (isRtl) c.spanLeft[i] else bandStart
                val unsungRight = if (isRtl) bandEnd else c.spanRight[i]
                if (unsungRight > unsungLeft) {
                    canvas.save()
                    canvas.clipRect(unsungLeft, c.spanTop[i], unsungRight, c.spanBottom[i])
                    paintParagraph(canvas, c.layoutResult, style.unsungColor, null)
                    canvas.restore()
                }
            }

            if (progress > 0f) {
                val sungLeft = if (isRtl) bandEnd else c.spanLeft[i]
                val sungRight = if (isRtl) c.spanRight[i] else bandStart
                if (sungRight > sungLeft) {
                    canvas.save()
                    canvas.clipRect(sungLeft, c.spanTop[i], sungRight, c.spanBottom[i])
                    paintParagraph(canvas, c.layoutResult, style.sungColor, glow)
                    canvas.restore()
                }
                if (bandEnd > bandStart + 0.5f) {
                    drawFeatherBand(canvas, c.layoutResult, bandStart, bandEnd, c.spanTop[i], c.spanBottom[i], isRtl)
                }
            }
            canvas.restore()
        }
    }

    private fun drawFeatherBand(
        canvas: Canvas,
        layoutResult: TextLayoutResult,
        bandStart: Float,
        bandEnd: Float,
        top: Float,
        bottom: Float,
        isRtl: Boolean,
    ) {
        val stepW = (bandEnd - bandStart) / FEATHER_STEPS
        for (s in 0 until FEATHER_STEPS) {
            val x0 = bandStart + s * stepW
            val x1 = x0 + stepW
            val colorIdx = if (isRtl) (FEATHER_STEPS - 1 - s) else s
            canvas.save()
            canvas.clipRect(x0, top, x1, bottom)
            paintParagraph(canvas, layoutResult, featherSungColors[colorIdx], null)
            canvas.restore()
        }
    }

    private fun paintParagraph(
        canvas: androidx.compose.ui.graphics.Canvas,
        layoutResult: TextLayoutResult,
        color: androidx.compose.ui.graphics.Color,
        shadow: androidx.compose.ui.graphics.Shadow?,
    ) {
        if (shadow != null) {
            layoutResult.multiParagraph.paint(canvas, color, shadow, null, null)
        } else {
            layoutResult.multiParagraph.paint(canvas, color, null, null, null)
        }
    }

    internal fun lineSweptLeftForTest(line: Int): Float = lineSweptLeft[line]
    internal fun lineSweptRightForTest(line: Int): Float = lineSweptRight[line]
    internal fun lineHasSweepForTest(line: Int): Boolean = lineHasSweep[line]

    private companion object {
        const val MAX_LIFTED_SPANS = 16
        const val RESTING_GLOW_INTENSITY = 0.35f
        const val FEATHER_STEPS = 5
    }
}

// BaseWeftDrawNode.kt — Shared Choreographer + hazard-pin lifecycle engine (Workstream 4)
//
// WHY EXISTS (StreamifyWeft spec §1 Catch #5): copying WeftCanvasNode's Choreographer,
// FreshnessRing, releaseSlot, reader-swap, and AutoPark machinery into every new draw
// node invites subtle slot-leak divergence. All slot/Choreographer/idle/freshness
// lifecycle now exists in EXACTLY ONE place; WeftCanvasNode, WeftCanvasScopeNode, and
// WeftPlayheadCanvasNode are thin specializations.
//
// ZERO-ALLOC RULES (AGENTS.md): no heap allocation in doFrame(), no Long/Boolean
// boxing (the pre-allocated wakeRunnable is the only Runnable ever created), zero
// Compose SnapshotState reads/writes, 0 invalidateDraw() calls when paused or
// stalled past maxExtrapolationMs (three-branch VSYNC rule from spec §3).
//
// HEADLESS TESTS: `attached` mirrors Modifier.Node.isAttached without requiring a
// Compose coordinator, and [invalidator] is a swappable seam over invalidateDraw()
// (the same plain-JUnit pattern as WeftLayerDriver).

package dev.weft.compose

import androidx.compose.ui.Modifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import dev.weft.FreshnessRing
import dev.weft.WeftWakeCallback
import dev.weft.WeftWakeable
import dev.weft.compose.pacer.WeftClaimSource
import dev.weft.weftNanoTime

/** invalidateDraw() seam: production routes to the Compose draw coordinator; tests count calls. */
internal fun interface WeftDrawInvalidator {
    fun invalidateDraw()
}

/**
 * Shared Choreographer + hazard-pin lifecycle engine for all Weft draw-phase nodes:
 * - [WeftCanvasNode] (raw android.graphics.Canvas)
 * - [WeftCanvasScopeNode] (Compose DrawScope)
 * - [WeftPlayheadCanvasNode] (Compose DrawScope + 20 Hz -> 120 Hz extrapolation)
 */
internal abstract class BaseWeftDrawNode(
    protected var source: WeftSlotSource,
    protected var sourceKey: Any,
    protected var enabled: Boolean,
    protected var idlePolicy: WeftIdlePolicy,
    protected var freshnessRing: FreshnessRing?,
    private val scheduler: WeftFrameScheduler,
) : Modifier.Node(), DrawModifierNode, WeftFrameCallback, WeftClaimSource {

    // CRITICAL: never allow Compose ModifierNodeElement.update() to trigger
    // layout/measure invalidation — redraws are driven exclusively by Choreographer.
    override val shouldAutoInvalidate: Boolean get() = false

    internal var activeSlot: Int = SLOT_NONE
        private set
    protected var activeFrameNanos: Long = 0L
        private set
    protected var activeProdTsNs: Long = 0L
        private set

    private var claimCount: Long = 0L
    override val claimEpoch: Long get() = claimCount
    private var lastClaimNanos: Long = 0L
    override val lastClaimFrameNanos: Long get() = lastClaimNanos

    /** Mirrors [Modifier.Node.isAttached] without requiring a Compose coordinator (headless tests). */
    internal var attached: Boolean = false
        private set

    /** Test/telemetry hook counting production invalidations. */
    internal var invalidateCount: Long = 0L
        private set

    /**
     * invalidateDraw() seam. Production default routes to the Compose draw
     * coordinator; plain-JVM tests swap this for a counting fake (0 B/frame
     * either way — a single pre-allocated SAM instance per node).
     */
    internal var invalidator: WeftDrawInvalidator = WeftDrawInvalidator {
        invalidateCount++
        this@BaseWeftDrawNode.invalidateDraw()
    }

    private var callbackScheduled: Boolean = false
    private var consecutiveIdleFrames: Int = 0

    // Pre-allocated zero-alloc wake runnable for AutoPark (never recreated).
    private val wakeRunnable = WeftWakeCallback {
        if (attached && enabled && !callbackScheduled) {
            consecutiveIdleFrames = 0
            tryImmediateClaim(weftNanoTime())
            scheduleFrame()
        }
    }

    /** Called when a brand-new slot (>= 0) is claimed. Return true to call invalidateDraw(). */
    protected open fun onSlotClaimed(slot: Int, frameTimeNanos: Long, prodTsNs: Long): Boolean = true

    /** Called when claimNext() returned -1. Playhead nodes override this to extrapolate at 120 Hz. */
    protected open fun onIntermediateFrame(frameTimeNanos: Long): Boolean = false

    /** Subclass hook when the source swaps or the node detaches. */
    protected open fun onResetState() {}

    override fun onAttach() {
        check(source.acquireExclusiveConsumer()) {
            "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
        }
        attached = true
        consecutiveIdleFrames = 0
        if (enabled) {
            // Synchronous initial claim prevents a 1-frame blank on LazyColumn item mount.
            tryImmediateClaim(weftNanoTime())
            scheduleFrame()
        }
    }

    override fun onDetach() {
        unscheduleFrame()
        unregisterWakeHook()
        releaseActiveSlot()
        source.releaseExclusiveConsumer()
        attached = false
        onResetState()
    }

    protected fun updateBaseConfig(
        newSourceKey: Any,
        newSourceFactory: () -> WeftSlotSource,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        forceRedrawIfActive: Boolean,
    ) {
        val sourceChanged = newSourceKey !== sourceKey
        val enabledChanged = newEnabled != enabled

        freshnessRing = newFreshnessRing
        idlePolicy = newIdlePolicy

        if (sourceChanged) {
            unscheduleFrame()
            unregisterWakeHook()
            releaseActiveSlot()
            source.releaseExclusiveConsumer()
            onResetState()

            sourceKey = newSourceKey
            source = newSourceFactory()
            if (attached) {
                check(source.acquireExclusiveConsumer()) {
                    "WeftSlotReader is single-consumer; use rememberWeftFrameHub(reader) for multiple UI nodes."
                }
            }
        }

        enabled = newEnabled
        if (!attached) return

        if (!enabled) {
            unscheduleFrame()
            unregisterWakeHook()
            // Release the hazard pin; the last drawn frame stays on screen.
            releaseActiveSlot()
            return
        }

        if (sourceChanged || enabledChanged) {
            consecutiveIdleFrames = 0
            tryImmediateClaim(weftNanoTime())
            scheduleFrame()
        } else if (forceRedrawIfActive && activeSlot >= 0) {
            invalidator.invalidateDraw()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackScheduled = false
        if (!attached || !enabled) return

        val claimStartNs = if (freshnessRing != null) weftNanoTime() else 0L
        val nextSlot = source.claimNext(activeSlot)

        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            return // Channel closed — stop VSYNC polling cleanly (never touch the freed arena).
        }

        if (nextSlot >= 0) {
            consecutiveIdleFrames = 0
            activeSlot = nextSlot
            activeFrameNanos = frameTimeNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            claimCount++
            lastClaimNanos = frameTimeNanos
            freshnessRing?.record(frameTimeNanos, prodTs, claimStartNs)

            if (onSlotClaimed(nextSlot, frameTimeNanos, prodTs)) {
                invalidator.invalidateDraw()
            }
            scheduleFrame()
            return
        }

        // nextSlot == SLOT_NONE (-1): ask the subclass whether intermediate
        // interpolation (e.g. playhead extrapolation) needs a draw this VSYNC.
        if (onIntermediateFrame(frameTimeNanos)) {
            consecutiveIdleFrames = 0
            activeFrameNanos = frameTimeNanos
            invalidator.invalidateDraw()
            scheduleFrame()
            return
        }

        // Truly idle frame: 0% GPU/draw work; optionally park the Choreographer
        // (AutoPark) so an idle LTPO 120 Hz panel steps down instead of being pinned.
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark && policy.wakeChannel != null) {
            if (++consecutiveIdleFrames >= policy.idleFrames) {
                parkUntilProducerWakes(policy.wakeChannel)
                return
            }
        }
        scheduleFrame()
    }

    private fun tryImmediateClaim(nowNanos: Long) {
        val nextSlot = source.claimNext(activeSlot)
        if (nextSlot >= 0) {
            activeSlot = nextSlot
            activeFrameNanos = nowNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            claimCount++
            lastClaimNanos = nowNanos
            if (onSlotClaimed(nextSlot, nowNanos, prodTs)) {
                invalidator.invalidateDraw()
            }
        }
    }

    private fun parkUntilProducerWakes(wakeChannel: WeftWakeable) {
        releaseActiveSlot()
        wakeChannel.armWakeCallback(wakeRunnable)
        // Dekker re-check eliminates the publish-vs-park race window.
        val lateSlot = source.claimNext(SLOT_NONE)
        if (lateSlot >= 0) {
            wakeChannel.disarmWakeCallback(wakeRunnable)
            activeSlot = lateSlot
            activeFrameNanos = weftNanoTime()
            val prodTs = source.slotProdTimestampNs(lateSlot)
            activeProdTsNs = prodTs
            claimCount++
            lastClaimNanos = activeFrameNanos
            if (onSlotClaimed(lateSlot, activeFrameNanos, prodTs)) {
                invalidator.invalidateDraw()
            }
            scheduleFrame()
        }
    }

    private fun scheduleFrame() {
        if (!callbackScheduled && attached && enabled) {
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

    private fun unregisterWakeHook() {
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark) {
            policy.wakeChannel?.disarmWakeCallback(wakeRunnable)
        }
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = SLOT_NONE
            source.releaseSlot(slot)
        }
    }
}

package dev.weft.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import dev.weft.FreshnessRing
import dev.weft.WeftFloatView
import dev.weft.WeftIntView
import dev.weft.WeftSlotReader
import dev.weft.WeftWakeCallback
import dev.weft.WeftWakeable
import dev.weft.telemetry.WeftTelemetry
import dev.weft.weftNanoTime

/**
 * UI-thread frame multiplexer that shares ONE [WeftSlotReader] hazard pin and
 * ONE [Choreographer.FrameCallback] across an arbitrary number of attached
 * `Modifier.weftLayer(hub)` nodes (MiniPlayerSwipe siblings, AppleMusicLyrics
 * LazyColumn rows) without exhausting the 6-reader C11 hazard-pin limit.
 *
 * Per VSYNC: a single ~30 ns `claimNext()` fans out to every attached node
 * through an intrusive doubly-linked list — 0 allocations on LazyColumn item
 * mount/recycle and 0 iterator allocations inside `doFrame()` — guaranteeing
 * same-slot frame coherence across siblings.
 */
@Stable
public class WeftFrameHub internal constructor(
    internal val source: WeftSlotSource,
    private val scheduler: WeftFrameScheduler,
    private var enabled: Boolean = true,
    private var idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    private var freshnessRing: FreshnessRing? = null,
) : WeftFrameCallback {

    private var head: WeftHubSubscriber? = null
    private var subscriberCount: Int = 0
    internal var activeSlot: Int = SLOT_NONE
        private set
    private var activeFrameNanos: Long = 0L
    private var activeProdTsNs: Long = 0L
    private var callbackScheduled: Boolean = false
    private var consecutiveIdleFrames: Int = 0
    private var parked: Boolean = false
    private var channelClosed: Boolean = false

    /**
     * Public subscriber contract: attach arbitrary zero-alloc observers
     * (`WeftIndexObserver`, `WeftTextSweepNode`) to the hub's single VSYNC
     * claim pass. Internal fan-out fields stay `var` for the intrusive list.
     */
    public interface WeftHubSubscriber {
        var prevSub: WeftHubSubscriber?
        var nextSub: WeftHubSubscriber?
        val isSubscriberEnabled: Boolean

        /** Zero-alloc fan-out delivery of the hub's single claimed slot. */
        fun onHubSlot(
            slot: Int,
            floats: WeftFloatView,
            ints: WeftIntView,
            frameTimeNanos: Long,
            prodTsNs: Long,
        )
    }

    /**
     * Explicit gate for gesture-bounded UIs (`hub.setEnabled(isDragging ||
     * isSettling)`): `false` unregisters the Choreographer callback, releases
     * the hazard pin, and leaves every sibling RenderNode at its last visual
     * state — 0 idle VSYNCs.
     */
    public fun setEnabled(active: Boolean) {
        if (enabled == active) return
        enabled = active
        if (!active) {
            unscheduleFrame()
            unregisterWakeHook()
            releaseActiveSlot()
        } else if (subscriberCount > 0) {
            parked = false
            consecutiveIdleFrames = 0
            channelClosed = false
            claimAndDispatchImmediate(weftNanoTime())
            scheduleFrame()
        }
    }

    public fun attach(sub: WeftHubSubscriber) {
        // O(1) zero-alloc intrusive head insert
        sub.prevSub = null
        sub.nextSub = head
        head?.prevSub = sub
        head = sub
        subscriberCount++

        if (subscriberCount == 1) {
            check(source.acquireExclusiveConsumer()) {
                "Underlying WeftSlotReader already attached to another consumer."
            }
            if (enabled) {
                channelClosed = false
                claimAndDispatchImmediate(weftNanoTime())
                scheduleFrame()
            }
        } else if (activeSlot >= 0 && sub.isSubscriberEnabled) {
            // Immediately seed newly mounted LazyColumn item with current slot (no frame-0 flash)
            sub.onHubSlot(
                slot = activeSlot,
                floats = source.floatView(activeSlot),
                ints = source.intView(activeSlot),
                frameTimeNanos = activeFrameNanos,
                prodTsNs = activeProdTsNs,
            )
        }
    }

    public fun detach(sub: WeftHubSubscriber) {
        val prev = sub.prevSub
        val next = sub.nextSub
        if (prev != null) prev.nextSub = next else head = next
        if (next != null) next.prevSub = prev
        sub.prevSub = null
        sub.nextSub = null
        subscriberCount--

        if (subscriberCount == 0) {
            unscheduleFrame()
            unregisterWakeHook()
            releaseActiveSlot()
            source.releaseExclusiveConsumer()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackScheduled = false
        if (subscriberCount == 0 || !enabled) return

        val claimStartNs = if (freshnessRing != null) weftNanoTime() else 0L
        val nextSlot = source.claimNext(activeSlot)
        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            channelClosed = true
            return
        }

        if (nextSlot >= 0) {
            consecutiveIdleFrames = 0
            parked = false
            activeSlot = nextSlot
            activeFrameNanos = frameTimeNanos
            val prodTs = source.slotProdTimestampNs(nextSlot)
            activeProdTsNs = prodTs
            freshnessRing?.record(frameTimeNanos, prodTs, claimStartNs)
            dispatchAll(nextSlot, frameTimeNanos, prodTs)
            scheduleFrame()
            return
        }

        // No new slot -> 0 GPU/RenderNode invalidations across all N children
        val policy = idlePolicy
        if (policy is WeftIdlePolicy.AutoPark && policy.wakeChannel != null) {
            if (++consecutiveIdleFrames >= policy.idleFrames) {
                releaseActiveSlot()
                parked = true
                WeftTelemetry.recordIdlePark()
                policy.wakeChannel.armWakeCallback(wakeRunnable)
                // Dekker re-check closes the publish-vs-park race window
                val lateSlot = source.claimNext(SLOT_NONE)
                if (lateSlot >= 0) {
                    policy.wakeChannel.disarmWakeCallback(wakeRunnable)
                    parked = false
                    activeSlot = lateSlot
                    activeFrameNanos = weftNanoTime()
                    activeProdTsNs = source.slotProdTimestampNs(lateSlot)
                    dispatchAll(lateSlot, activeFrameNanos, activeProdTsNs)
                    scheduleFrame()
                }
                return
            }
        }
        scheduleFrame()
    }

    private val wakeRunnable = WeftWakeCallback {
        if (subscriberCount > 0 && enabled && !callbackScheduled) {
            consecutiveIdleFrames = 0
            parked = false
            claimAndDispatchImmediate(weftNanoTime())
            scheduleFrame()
        }
    }

    private fun claimAndDispatchImmediate(nowNanos: Long) {
        val nextSlot = source.claimNext(activeSlot)
        if (nextSlot == SLOT_CLOSED) {
            activeSlot = SLOT_NONE
            channelClosed = true
            return
        }
        if (nextSlot >= 0) {
            activeSlot = nextSlot
            activeFrameNanos = nowNanos
            activeProdTsNs = source.slotProdTimestampNs(nextSlot)
            dispatchAll(nextSlot, activeFrameNanos, activeProdTsNs)
        }
    }

    private fun dispatchAll(slot: Int, frameNanos: Long, prodTsNs: Long) {
        WeftTelemetry.recordFrameDrawn()
        val floats = source.floatView(slot)
        val ints = source.intView(slot)
        var cur = head
        while (cur != null) {
            val next = cur.nextSub // Cache next before callback
            if (cur.isSubscriberEnabled) {
                cur.onHubSlot(slot, floats, ints, frameNanos, prodTsNs)
            }
            cur = next
        }
    }

    private fun scheduleFrame() {
        if (!callbackScheduled && subscriberCount > 0 && enabled && !channelClosed) {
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
        parked = false
    }

    private fun releaseActiveSlot() {
        val slot = activeSlot
        if (slot >= 0) {
            activeSlot = SLOT_NONE
            source.releaseSlot(slot)
        }
    }

    internal fun isParked(): Boolean = parked
    internal fun subscriberCountInternal(): Int = subscriberCount
}

/**
 * Remember a [WeftFrameHub] bound to [reader]: one Choreographer callback and
 * one hazard pin shared by every `Modifier.weftLayer(hub)` sibling in this
 * composition.
 */
@Composable
public fun rememberWeftFrameHub(
    reader: WeftSlotReader,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
): WeftFrameHub {
    val hub = androidx.compose.runtime.remember(reader) {
        WeftFrameHub(
            source = WeftSlotReaderSource(reader),
            scheduler = defaultWeftFrameScheduler(),
            enabled = enabled,
            idlePolicy = idlePolicy,
            freshnessRing = freshnessRing,
        )
    }
    androidx.compose.runtime.SideEffect {
        hub.setEnabled(enabled)
    }
    return hub
}

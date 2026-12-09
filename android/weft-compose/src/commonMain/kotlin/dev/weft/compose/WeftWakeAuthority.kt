package dev.weft.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.weft.telemetry.WeftTelemetry
import dev.weft.weftNanoTime

/**
 * Multiplatform activity lease for UI animations and visual effects.
 *
 * A node holds an active lease ONLY while visible/attached AND actively animating
 * (`isPlaying`, `isCrossfading`, active drag/fling). When [activeCount] == 0,
 * [WeftWakeAuthority] unregisters from [WeftFrameScheduler] completely — literal 0 Hz idle.
 */
@Stable
public class WeftWakeLease internal constructor(
    private val authority: WeftWakeAuthority,
    public val tag: String,
    internal var onFrame: (frameTimeNanos: Long) -> Unit,
) {
    internal var prevLease: WeftWakeLease? = null
    internal var nextLease: WeftWakeLease? = null
    public var isActive: Boolean = false
        private set

    public fun setActive(active: Boolean) {
        if (isActive == active) return
        isActive = active
        if (active) {
            authority.acquire(this)
        } else {
            authority.release(this)
        }
    }

    public fun release() {
        setActive(false)
    }
}

/**
 * Centralized KMP VSYNC wake/park authority backed by [WeftFrameScheduler].
 * Uses an intrusive doubly-linked list for 0-allocation frame dispatch.
 */
@Stable
public class WeftWakeAuthority internal constructor(
    private val scheduler: WeftFrameScheduler,
) : WeftFrameCallback {

    private var head: WeftWakeLease? = null
    public var activeCount: Int = 0
        private set
    private var frameScheduled: Boolean = false

    public fun createLease(
        tag: String,
        onFrame: (frameTimeNanos: Long) -> Unit,
    ): WeftWakeLease = WeftWakeLease(this, tag, onFrame)

    internal fun acquire(lease: WeftWakeLease) {
        lease.prevLease = null
        lease.nextLease = head
        head?.prevLease = lease
        head = lease
        activeCount++
        WeftTelemetry.recordWakeLeaseDelta(1)
        if (!frameScheduled) {
            frameScheduled = true
            scheduler.postFrameCallback(this)
        }
    }

    internal fun release(lease: WeftWakeLease) {
        val prev = lease.prevLease
        val next = lease.nextLease
        if (prev != null) prev.nextLease = next else head = next
        if (next != null) next.prevLease = prev
        lease.prevLease = null
        lease.nextLease = null
        if (activeCount > 0) {
            activeCount--
            WeftTelemetry.recordWakeLeaseDelta(-1)
        }
        if (activeCount == 0) {
            if (frameScheduled) {
                frameScheduled = false
                scheduler.removeFrameCallback(this)
            }
            WeftTelemetry.recordIdlePark()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (activeCount == 0) return

        WeftTelemetry.recordFrameDrawn()
        var cursor = head
        while (cursor != null) {
            val next = cursor.nextLease
            cursor.onFrame(frameTimeNanos)
            cursor = next
        }

        if (activeCount > 0 && !frameScheduled) {
            frameScheduled = true
            scheduler.postFrameCallback(this)
        }
    }

    /**
     * Diagnostic snapshot of all currently active [WeftWakeLease] tags.
     * Intended for idle-park assertions and tripwire logging — not called on the 120 Hz hot path.
     */
    public fun activeLeaseSnapshot(): String {
        val currentHead = head ?: return "[]"
        val sb = StringBuilder("[")
        var cursor: WeftWakeLease? = currentHead
        var first = true
        while (cursor != null) {
            if (!first) sb.append(", ")
            sb.append(cursor.tag)
            first = false
            cursor = cursor.nextLease
        }
        sb.append("]")
        return sb.toString()
    }

    public companion object {
        /** Process-wide KMP wake authority bound to the platform frame scheduler. */
        public val Global: WeftWakeAuthority by lazy {
            WeftWakeAuthority(defaultWeftFrameScheduler())
        }
    }
}

/**
 * Acquires a [WeftWakeLease] while [active] is true and parks completely at 0 Hz when false.
 */
@Composable
public fun rememberWeftWakeLease(
    tag: String,
    active: Boolean,
    onFrame: (frameTimeNanos: Long) -> Unit,
): WeftWakeLease {
    val latestOnFrame = rememberUpdatedState(onFrame)
    val lease = remember(tag) {
        WeftWakeAuthority.Global.createLease(tag) { ts -> latestOnFrame.value(ts) }
    }
    lease.setActive(active)
    DisposableEffect(lease) {
        onDispose { lease.release() }
    }
    return lease
}

/**
 * Returns a draw/layer-phase-only [WeftAnimatedPhaseSource] that parks at 0 Hz when [active]
 * is false and never triggers Compose recompositions.
 */
@Composable
public fun rememberWeftPhaseSource(
    tag: String,
    active: Boolean,
    durationMs: Int,
    reverse: Boolean = true,
    initialPhase: Float = 0f,
): WeftAnimatedPhaseSource {
    val source = remember(tag, durationMs, reverse) {
        WeftAnimatedPhaseSource(
            tag = tag,
            durationMs = durationMs,
            reverse = reverse,
            initialPhase = initialPhase,
        )
    }
    source.setActiveState(active)
    return source
}

/**
 * Zero-recomposition, idle-parked normalized animation phase (`0f..1f`).
 *
 * @deprecated Reading `State<Float>` in composition subscribes RecomposeScopes to 120 Hz ticks.
 * Use [rememberWeftPhaseSource] with `Modifier.weftPhaseCanvas` or `Modifier.weftPhaseLayer`.
 */
@Deprecated(
    message = "Use rememberWeftPhaseSource + Modifier.weftPhaseCanvas / Modifier.weftPhaseLayer instead.",
    level = DeprecationLevel.ERROR,
)
@Composable
public fun rememberWeftAnimatedPhase(
    tag: String,
    active: Boolean,
    durationMs: Int,
    reverse: Boolean = true,
    initialPhase: Float = 0f,
): FloatState {
    val safeDurationNs = (durationMs.coerceAtLeast(1).toLong()) * 1_000_000L
    val state: MutableFloatState = remember(tag) { mutableFloatStateOf(initialPhase.coerceIn(0f, 1f)) }
    val timing = remember(tag) { LongArray(2) } // [0]=startNanos, [1]=lastActiveFlag(0/1)

    if (!active) {
        timing[1] = 0L
    }

    rememberWeftWakeLease(tag = tag, active = active) { frameNanos ->
        val nowNs = if (frameNanos > 0L) frameNanos else weftNanoTime()
        if (timing[1] == 0L) {
            timing[0] = nowNs
            timing[1] = 1L
        }
        val elapsedNs = (nowNs - timing[0]).coerceAtLeast(0L)
        val rawCycle = (elapsedNs % safeDurationNs).toFloat() / safeDurationNs.toFloat()
        val phase =
            if (!reverse) {
                rawCycle
            } else {
                val periodIndex = (elapsedNs / safeDurationNs) and 1L
                if (periodIndex == 0L) rawCycle else 1f - rawCycle
            }
        state.floatValue = phase
    }

    return state
}

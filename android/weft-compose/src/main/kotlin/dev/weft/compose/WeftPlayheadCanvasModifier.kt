// WeftPlayheadCanvasModifier.kt — Modifier.weftPlayheadCanvas + unboxed SAM drawers (Workstream 4)
//
// WHY EXISTS (StreamifyWeft spec §4.2): bridges a ~20 Hz media playhead channel into
// 120 Hz Compose DrawScope graphics via WeftPlayheadExtrapolator, with:
//   - redraws at 120 Hz while `isPlaying == true` (up to maxExtrapolationMs),
//   - 0 GPU draws when paused or during buffering stalls,
//   - AutoPark idle quiescence (0 Choreographer wakeups/sec while paused) with an
//     immediate (<= 1 VSYNC) wake on the channel's publishSeek().
//
// Catch #2 (autoboxing): WeftPlayheadDrawer compiles to `(DrawScope, long, long,
// boolean) -> void` — ZERO Long/Boolean boxing at 120 Hz.

package dev.weft.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import dev.weft.FreshnessRing
import dev.weft.WeftSlotReader
import dev.weft.playhead.WeftPlayheadChannel
import dev.weft.playhead.WeftPlayheadConfig
import dev.weft.playhead.WeftPlayheadExtrapolator

/**
 * Unboxed SAM drawer for [Modifier.weftPlayheadCanvas].
 * Compiles to `(DrawScope, long, long, boolean) -> void` with ZERO `Long` /
 * `Boolean` autoboxing.
 */
public fun interface WeftPlayheadDrawer {
    /** Runs in the Compose [DrawScope] phase at 120 Hz while playing (0 draws when paused). */
    public fun DrawScope.draw(positionMs: Long, durationMs: Long, isPlaying: Boolean)
}

/**
 * Extended zero-alloc SAM drawer exposing sub-millisecond [WeftPlayheadExtrapolator.positionExactMs],
 * [WeftPlayheadExtrapolator.progress], and [WeftPlayheadExtrapolator.speed] via the
 * node-owned extrapolator.
 */
public fun interface WeftPlayheadExactDrawer {
    /** Runs in the Compose [DrawScope] phase at 120 Hz while playing (0 draws when paused). */
    public fun DrawScope.draw(playhead: WeftPlayheadExtrapolator)
}

/**
 * 20 Hz -> 120 Hz extrapolated playhead [DrawScope] modifier.
 *
 * - Redraws at 120 Hz while `isPlaying == true` (up to [config]'s `maxExtrapolationMs`).
 * - Emits 0 GPU draws when `isPlaying == false` or during buffering stalls.
 *
 * @param reader playhead-channel reader claimed once per Choreographer frame
 * @param config extrapolation preset ([WeftPlayheadConfig.Sweep] / [.Steady] / [.Direct])
 * @param idlePolicy `Continuous` by default for raw readers; the [channel] overload
 * below defaults to `AutoPark` using the channel's zero-alloc wake hook.
 */
public fun Modifier.weftPlayheadCanvas(
    reader: WeftSlotReader,
    config: WeftPlayheadConfig = WeftPlayheadConfig.Sweep,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    onDraw: WeftPlayheadDrawer,
): Modifier = this then WeftPlayheadCanvasElement(
    sourceKey = reader,
    sourceFactory = { WeftSlotReaderSource(reader) },
    config = config,
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    primitiveDrawer = onDraw,
    exactDrawer = null,
)

/** Exact sub-millisecond overload (recommended for SoundCloudWaveform & high-DPI scrubbers). */
public fun Modifier.weftPlayheadCanvasExact(
    reader: WeftSlotReader,
    config: WeftPlayheadConfig = WeftPlayheadConfig.Steady,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    onDraw: WeftPlayheadExactDrawer,
): Modifier = this then WeftPlayheadCanvasElement(
    sourceKey = reader,
    sourceFactory = { WeftSlotReaderSource(reader) },
    config = config,
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    primitiveDrawer = null,
    exactDrawer = onDraw,
)

/**
 * Convenience Composable helper managing reader lifecycle + AutoPark automatically for a
 * [WeftPlayheadChannel]: one remembered reader, released on dispose, and
 * `WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = channel)` — both instant
 * paused-scrub wake AND zero idle VSYNC drain (the channel's `publishSeek` wakes the
 * parked node within <= 1 VSYNC via its pre-allocated Dekker-safe Runnable).
 */
@Composable
public fun Modifier.weftPlayheadCanvas(
    channel: WeftPlayheadChannel,
    config: WeftPlayheadConfig = WeftPlayheadConfig.Sweep,
    enabled: Boolean = true,
    freshnessRing: FreshnessRing? = null,
    onDraw: WeftPlayheadDrawer,
): Modifier {
    val reader = remember(channel) { channel.createReader() }
    DisposableEffect(reader) {
        onDispose {
            // Channel readers are hazard-pinned; release the pin when the call site leaves.
            if (reader is AutoCloseable) reader.close()
        }
    }
    return this.weftPlayheadCanvas(
        reader = reader,
        config = config,
        enabled = enabled,
        idlePolicy = WeftIdlePolicy.AutoPark(idleFrames = 12, wakeChannel = channel),
        freshnessRing = freshnessRing,
        onDraw = onDraw,
    )
}

private data class WeftPlayheadCanvasElement(
    val sourceKey: Any,
    val sourceFactory: () -> WeftSlotSource,
    val config: WeftPlayheadConfig,
    val enabled: Boolean,
    val idlePolicy: WeftIdlePolicy,
    val freshnessRing: FreshnessRing?,
    val primitiveDrawer: WeftPlayheadDrawer?,
    val exactDrawer: WeftPlayheadExactDrawer?,
) : ModifierNodeElement<WeftPlayheadCanvasNode>() {

    override fun create(): WeftPlayheadCanvasNode = WeftPlayheadCanvasNode(
        source = sourceFactory(),
        sourceKey = sourceKey,
        config = config,
        enabled = enabled,
        idlePolicy = idlePolicy,
        freshnessRing = freshnessRing,
        primitiveDrawer = primitiveDrawer,
        exactDrawer = exactDrawer,
    )

    override fun update(node: WeftPlayheadCanvasNode) {
        node.update(
            newSourceKey = sourceKey,
            newSourceFactory = sourceFactory,
            newConfig = config,
            newEnabled = enabled,
            newIdlePolicy = idlePolicy,
            newFreshnessRing = freshnessRing,
            newPrimitiveDrawer = primitiveDrawer,
            newExactDrawer = exactDrawer,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftPlayheadCanvas"
        properties["enabled"] = enabled
        properties["maxExtrapolationMs"] = config.maxExtrapolationMs
        properties["catchUpMs"] = config.catchUpMs
    }
}

/**
 * Playhead specialization over [BaseWeftDrawNode]: new slots feed the node-owned
 * [WeftPlayheadExtrapolator] (which returns whether the draw must refresh), and
 * intermediate frames extrapolate the playhead at 120 Hz while playing.
 */
internal class WeftPlayheadCanvasNode(
    source: WeftSlotSource,
    sourceKey: Any,
    config: WeftPlayheadConfig,
    enabled: Boolean,
    idlePolicy: WeftIdlePolicy,
    freshnessRing: FreshnessRing?,
    private var primitiveDrawer: WeftPlayheadDrawer?,
    private var exactDrawer: WeftPlayheadExactDrawer?,
    scheduler: WeftFrameScheduler = WeftFrameScheduler.AndroidChoreographer,
) : BaseWeftDrawNode(source, sourceKey, enabled, idlePolicy, freshnessRing, scheduler) {

    internal val extrapolator = WeftPlayheadExtrapolator(config)

    fun update(
        newSourceKey: Any,
        newSourceFactory: () -> WeftSlotSource,
        newConfig: WeftPlayheadConfig,
        newEnabled: Boolean,
        newIdlePolicy: WeftIdlePolicy,
        newFreshnessRing: FreshnessRing?,
        newPrimitiveDrawer: WeftPlayheadDrawer?,
        newExactDrawer: WeftPlayheadExactDrawer?,
    ) {
        val drawerChanged = (newPrimitiveDrawer !== primitiveDrawer || newExactDrawer !== exactDrawer)
        val configChanged = newConfig != extrapolator.config
        primitiveDrawer = newPrimitiveDrawer
        exactDrawer = newExactDrawer
        if (configChanged) extrapolator.config = newConfig
        updateBaseConfig(
            newSourceKey = newSourceKey,
            newSourceFactory = newSourceFactory,
            newEnabled = newEnabled,
            newIdlePolicy = newIdlePolicy,
            newFreshnessRing = newFreshnessRing,
            forceRedrawIfActive = drawerChanged || configChanged,
        )
    }

    override fun onSlotClaimed(slot: Int, frameTimeNanos: Long, prodTsNs: Long): Boolean {
        return extrapolator.ingestSlot(source.byteView(slot), prodTsNs, frameTimeNanos)
    }

    override fun onIntermediateFrame(frameTimeNanos: Long): Boolean {
        return extrapolator.stepIntermediateFrame(frameTimeNanos)
    }

    override fun onResetState() {
        extrapolator.reset()
    }

    override fun ContentDrawScope.draw() {
        val exact = exactDrawer
        if (exact != null) {
            with(exact) { draw(extrapolator) }
            return
        }
        val prim = primitiveDrawer
        if (prim != null) {
            with(prim) {
                draw(extrapolator.positionMs, extrapolator.durationMs, extrapolator.isPlaying)
            }
        }
    }
}

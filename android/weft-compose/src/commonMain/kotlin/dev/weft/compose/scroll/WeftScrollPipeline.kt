package dev.weft.compose.scroll

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import dev.weft.WeftConfig
import dev.weft.compose.WeftSnapshotGuard
import kotlin.concurrent.Volatile
import kotlin.math.abs

/**
 * Coarse kinematic scroll tier derived without Compose Snapshot invalidations.
 */
public enum class WeftScrollTier {
    Idle,
    Slow,
    FastFling,
}

/**
 * Zero-recomposition kinematic scroll bus.
 *
 * Writers update [velocityPxPerSec] from [Modifier.weftTrackScroll] only while
 * `isScrollInProgress == true`; downstream draw/layer nodes read [readTier]
 * strictly during draw phase (0 recompositions).
 */
@Stable
public class WeftScrollVelocityBus(
    private val fastFlingThresholdPxPerSec: Float = 1800f,
    private val slowResumeThresholdPxPerSec: Float = 1200f,
) {
    @Volatile
    private var velocityPxPerSec: Float = 0f

    @Volatile
    private var tier: WeftScrollTier = WeftScrollTier.Idle

    public fun updateVelocity(pxPerSec: Float, scrolling: Boolean) {
        if (!scrolling) {
            velocityPxPerSec = 0f
            tier = WeftScrollTier.Idle
            return
        }
        val mag = abs(pxPerSec)
        velocityPxPerSec = mag
        tier = when {
            mag >= fastFlingThresholdPxPerSec -> WeftScrollTier.FastFling
            tier == WeftScrollTier.FastFling && mag >= slowResumeThresholdPxPerSec -> WeftScrollTier.FastFling
            else -> WeftScrollTier.Slow
        }
    }

    /**
     * Reads current [WeftScrollTier] strictly outside Compose composition.
     */
    public fun readTier(): WeftScrollTier {
        WeftSnapshotGuard.assertNotInComposition()
        return tier
    }

    public fun readVelocityPxPerSec(): Float {
        WeftSnapshotGuard.assertNotInComposition()
        return velocityPxPerSec
    }
}

@Composable
public fun rememberWeftScrollVelocityBus(): WeftScrollVelocityBus =
    remember { WeftScrollVelocityBus() }

/**
 * Tracks [lazyListState] scroll velocity into [bus] only while `isScrollInProgress` is true,
 * auto-parking completely when settled. Zero composition reads.
 */
public fun Modifier.weftTrackScroll(
    bus: WeftScrollVelocityBus,
    lazyListState: LazyListState,
): Modifier = composed {
    LaunchedEffect(lazyListState.isScrollInProgress) {
        if (!lazyListState.isScrollInProgress) {
            bus.updateVelocity(0f, scrolling = false)
            return@LaunchedEffect
        }
        var lastIndex = lazyListState.firstVisibleItemIndex
        var lastOffset = lazyListState.firstVisibleItemScrollOffset
        var lastNs = 0L
        while (lazyListState.isScrollInProgress) {
            withFrameNanos { nowNs ->
                val idx = lazyListState.firstVisibleItemIndex
                val off = lazyListState.firstVisibleItemScrollOffset
                if (lastNs != 0L && nowNs > lastNs) {
                    val dtSec = (nowNs - lastNs) / 1_000_000_000f
                    val deltaPx = ((idx - lastIndex) * 400f) + (off - lastOffset)
                    bus.updateVelocity(deltaPx / dtSec.coerceAtLeast(0.001f), scrolling = true)
                } else {
                    bus.updateVelocity(0f, scrolling = true)
                }
                lastIndex = idx
                lastOffset = off
                lastNs = nowNs
            }
        }
        bus.updateVelocity(0f, scrolling = false)
    }
    this
}

/**
 * Draw-phase LOD shedding modifier. Skips decorative [drawOverlay] work during
 * [WeftScrollTier.FastFling] without recomposing or creating per-card offscreen FBOs.
 */
public fun Modifier.weftScrollShed(
    bus: WeftScrollVelocityBus,
    drawOverlay: ContentDrawScope.() -> Unit,
): Modifier = this.then(WeftScrollShedElement(bus, drawOverlay))

private data class WeftScrollShedElement(
    val bus: WeftScrollVelocityBus,
    val drawOverlay: ContentDrawScope.() -> Unit,
) : ModifierNodeElement<WeftScrollShedNode>() {
    override fun create(): WeftScrollShedNode = WeftScrollShedNode(bus, drawOverlay)
    override fun update(node: WeftScrollShedNode) {
        node.bus = bus
        node.drawOverlay = drawOverlay
    }
}

internal class WeftScrollShedNode(
    var bus: WeftScrollVelocityBus,
    var drawOverlay: ContentDrawScope.() -> Unit,
) : Modifier.Node(), DrawModifierNode {
    override fun ContentDrawScope.draw() {
        drawContent()
        if (!WeftConfig.enableScrollPipeline || bus.readTier() != WeftScrollTier.FastFling) {
            drawOverlay()
        }
    }
}

/**
 * Computes lookahead item range `[startInclusive, endExclusive)` for scroll-ahead
 * prefetching into `WeftTexturePool`.
 */
public object WeftLazyPrefetchHost {
    public fun lookaheadRange(
        lastVisibleIndex: Int,
        totalCount: Int,
        aheadCount: Int = 8,
    ): IntRange {
        if (totalCount <= 0 || lastVisibleIndex < 0) return IntRange.EMPTY
        val start = (lastVisibleIndex + 1).coerceAtMost(totalCount)
        val endExclusive = (start + aheadCount).coerceAtMost(totalCount)
        return if (start < endExclusive) start until endExclusive else IntRange.EMPTY
    }
}

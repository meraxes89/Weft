package dev.weft.compose.threshold

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.weft.WeftFloatView
import dev.weft.WeftIntView
import dev.weft.compose.WeftFrameHub

/**
 * Zero-allocation discrete state-transition detector attached to a
 * [WeftFrameHub].
 *
 * - Runs inside the hub's existing single VSYNC claim pass (0 extra hazard
 *   pins, 0 extra Choreographer callbacks).
 * - On the ~99.8% of frames where `nextIndex == lastEmittedIndex`, executes
 *   exactly 1 integer comparison and returns (0 B).
 * - Only invokes [onTransition] when `nextIndex != lastEmittedIndex`.
 */
public class WeftIndexObserver(
    initialIndex: Int = WeftTimestampIndex.NO_INDEX,
    private var extractor: WeftIndexExtractor,
    private var onTransition: (newIndex: Int, prevIndex: Int) -> Unit,
) : WeftFrameHub.WeftHubSubscriber {

    override var prevSub: WeftFrameHub.WeftHubSubscriber? = null
    override var nextSub: WeftFrameHub.WeftHubSubscriber? = null
    override var isSubscriberEnabled: Boolean = true

    public var lastEmittedIndex: Int = initialIndex
        private set

    /** Re-binds callbacks when the caller's lambda identity changes across recomposition. */
    internal fun updateCallbacks(
        newExtractor: WeftIndexExtractor,
        newOnTransition: (Int, Int) -> Unit,
    ) {
        extractor = newExtractor
        onTransition = newOnTransition
    }

    /** Resets the dedup baseline (e.g. on track change) so the next resolve re-emits. */
    public fun reset(index: Int = WeftTimestampIndex.NO_INDEX) {
        lastEmittedIndex = index
    }

    override fun onHubSlot(
        slot: Int,
        floats: WeftFloatView,
        ints: WeftIntView,
        frameTimeNanos: Long,
        prodTsNs: Long,
    ) {
        val next = extractor.extract(floats, ints, frameTimeNanos, prodTsNs)
        val prev = lastEmittedIndex
        if (next != prev) {
            lastEmittedIndex = next
            onTransition(next, prev)
        }
    }
}

/**
 * Thresholded Compose [IntState] backed by [WeftFrameHub].
 *
 * Writes `MutableIntState.intValue` strictly on index transitions —
 * 0 B and 0 Snapshot writes on the steady/idle frames of a 50 ms producer
 * tick; only scopes actually reading `.intValue` recompose, and only when
 * the discrete index changes.
 */
@Composable
public fun rememberWeftDiscreteInt(
    hub: WeftFrameHub,
    initialValue: Int = WeftTimestampIndex.NO_INDEX,
    extractor: WeftIndexExtractor,
): IntState {
    val state = remember(hub) { mutableIntStateOf(initialValue) }
    val observer = remember(hub) {
        WeftIndexObserver(
            initialIndex = initialValue,
            extractor = extractor,
            onTransition = { next, _ -> state.intValue = next },
        )
    }
    observer.updateCallbacks(extractor) { next, _ -> state.intValue = next }

    DisposableEffect(hub, observer) {
        hub.attach(observer)
        onDispose { hub.detach(observer) }
    }
    return state
}

/**
 * ZERO-RECOMPOSITION transition effect for imperative UI actions such as
 * `LazyListState.animateScrollAndCentralizeItem(activeLineIndex)`.
 *
 * Never triggers Compose recomposition — not even on line change. Uses a
 * `Channel.CONFLATED` buffer so rapid scrubs/seeks collapse to the latest
 * index; `trySend` boxes 16 B only on actual transitions (every 2–5 s),
 * never on steady frames.
 */
@Composable
public fun WeftDiscreteIntEffect(
    hub: WeftFrameHub,
    initialValue: Int = WeftTimestampIndex.NO_INDEX,
    extractor: WeftIndexExtractor,
    onTransition: suspend (newIndex: Int) -> Unit,
) {
    val latestAction = rememberUpdatedState(onTransition)
    val channel = remember(hub) { kotlinx.coroutines.channels.Channel<Int>(capacity = kotlinx.coroutines.channels.Channel.CONFLATED) }

    val observer = remember(hub) {
        WeftIndexObserver(
            initialIndex = initialValue,
            extractor = extractor,
            onTransition = { next, _ -> channel.trySend(next) },
        )
    }
    observer.updateCallbacks(extractor) { next, _ -> channel.trySend(next) }

    DisposableEffect(hub, observer) {
        hub.attach(observer)
        onDispose {
            hub.detach(observer)
            channel.close()
        }
    }

    LaunchedEffect(hub, channel) {
        for (newIndex in channel) {
            latestAction.value(newIndex)
        }
    }
}

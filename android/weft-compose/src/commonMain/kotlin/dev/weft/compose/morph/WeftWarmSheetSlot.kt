package dev.weft.compose.morph

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.layout
import dev.weft.WeftConfig
import dev.weft.boot.WeftBootGate
import dev.weft.boot.WeftBootStage

/**
 * Indicates whether collectors and background leases inside a [WeftWarmSheetSlot]
 * should be active (`true` when expanding/expanded, `false` when parked collapsed).
 */
public val LocalWeftCollectorActive: ProvidableCompositionLocal<Boolean> =
    compositionLocalOf { true }

/**
 * Tracks whether a warm sheet slot has crossed its post-boot hydration threshold.
 * Pure state holder with zero allocations on frame ticks.
 */
@Stable
public class WeftWarmSheetState internal constructor() {
    public var hasMountedOnce: Boolean by mutableStateOf(false)
        internal set

    public fun shouldMount(
        isExpandedOrDragging: Boolean,
        bootStage: WeftBootStage = WeftBootGate.currentStage,
    ): Boolean {
        if (isExpandedOrDragging || bootStage == WeftBootStage.Warmed) {
            hasMountedOnce = true
        }
        return hasMountedOnce
    }
}

@Composable
public fun rememberWeftWarmSheetState(): WeftWarmSheetState =
    remember { WeftWarmSheetState() }

/**
 * Keeps a heavy sheet subtree (e.g., NowPlaying) unmounted during Frame 0 cold start,
 * mounts it once after [WeftBootStage.Warmed] (or on first expand), and parks it with
 * [LocalWeftCollectorActive] = `false` + skipped placement/draw when collapsed.
 *
 * Eliminates both the Frame-0 cold-start tax and the settle-frame cold composition /
 * FBO allocation spike (`4950 ms` GPU bucket) without running collectors while collapsed.
 */
@Composable
public fun WeftWarmSheetSlot(
    isVisible: Boolean,
    modifier: Modifier = Modifier,
    bootStage: WeftBootStage = WeftBootGate.currentStage,
    state: WeftWarmSheetState = rememberWeftWarmSheetState(),
    content: @Composable () -> Unit,
) {
    if (!WeftConfig.enableWarmSheetSlot) {
        if (isVisible) {
            Box(modifier = modifier) {
                content()
            }
        }
        return
    }

    if (!state.shouldMount(isExpandedOrDragging = isVisible, bootStage = bootStage)) {
        return
    }

    CompositionLocalProvider(LocalWeftCollectorActive provides isVisible) {
        Box(
            modifier = modifier
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) {
                        if (isVisible) {
                            placeable.placeRelative(0, 0)
                        }
                    }
                }
                .drawWithContent {
                    if (isVisible) {
                        drawContent()
                    }
                }
                .focusProperties {
                    canFocus = isVisible
                },
        ) {
            content()
        }
    }
}

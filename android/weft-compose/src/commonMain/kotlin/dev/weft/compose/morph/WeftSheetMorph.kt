package dev.weft.compose.morph

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import dev.weft.WeftSlotChannel
import dev.weft.WeftSlotReader
import dev.weft.compose.WeftWakeAuthority
import dev.weft.compose.WeftWakeLease
import dev.weft.compose.weftLayer

/**
 * Discrete sheet lifecycle phase. Only phase transitions (at most 2 per gesture)
 * notify Compose composition; continuous 120 Hz morphing runs in [Modifier.weftLayer].
 */
public enum class WeftSheetPhase {
    Collapsed,
    Morphing,
    Expanded,
}

/**
 * Zero-collector sheet morph controller.
 *
 * Keeps heavy `Expanded` subtrees completely unmounted while [phase] is [Collapsed],
 * drives the ~200 ms expand/collapse morph via a single [GraphicsLayer] snapshot proxy
 * on [WeftSlotChannel], and releases the snapshot immediately on collapse settle.
 */
@Stable
public class WeftSheetMorphController internal constructor(
    public val slotReader: WeftSlotReader,
    private val wakeAuthority: WeftWakeAuthority = WeftWakeAuthority.Global,
) {
    public constructor(
        slotChannel: WeftSlotChannel,
        wakeAuthority: WeftWakeAuthority = WeftWakeAuthority.Global,
    ) : this(slotReader = slotChannel.createReader(), wakeAuthority = wakeAuthority)
    public var phase: WeftSheetPhase by mutableStateOf(WeftSheetPhase.Collapsed)
        private set

    public var collapsedSnapshot: GraphicsLayer? = null
        private set

    public var expandedSnapshot: GraphicsLayer? = null
        private set

    private var manualLease: WeftWakeLease? = null

    public fun beginExpand(miniPlayerLayer: GraphicsLayer?) {
        collapsedSnapshot = miniPlayerLayer
        phase = WeftSheetPhase.Morphing
        acquireMorphLease()
    }

    /**
     * Captures the 1-frame hardware snapshot BEFORE flipping [phase] to [WeftSheetPhase.Morphing]
     * so [Expanded] content is guaranteed recorded prior to unmounting.
     */
    public fun beginCollapse(captureExpandedLayer: () -> GraphicsLayer?) {
        expandedSnapshot = captureExpandedLayer()
        phase = WeftSheetPhase.Morphing
        acquireMorphLease()
    }

    public fun onSpringSettled(expanded: Boolean) {
        manualLease?.release()
        phase = if (expanded) WeftSheetPhase.Expanded else WeftSheetPhase.Collapsed
        if (!expanded) {
            expandedSnapshot = null
        }
    }

    private fun acquireMorphLease() {
        val lease = manualLease ?: wakeAuthority.createLease("WeftSheetMorph") { _ -> }.also {
            manualLease = it
        }
        lease.setActive(true)
    }
}

/**
 * Lightweight morph proxy overlay rendered only during [WeftSheetPhase.Morphing].
 * Reads `[progress, velocityY, dragX, dragY]` from [controller.slotChannel] in layer phase
 * with zero StateFlow collectors and zero layout passes.
 */
@Composable
public fun WeftSheetMorphOverlay(
    controller: WeftSheetMorphController,
    scrimColor: Color = Color.Black,
    modifier: Modifier = Modifier,
    heroContent: @Composable BoxScope.() -> Unit = {},
) {
    if (controller.phase != WeftSheetPhase.Morphing) return
    val reader = controller.slotReader
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(scrimColor.copy(alpha = 0.35f))
            .weftLayer(reader) {
                val progress = if (floats.capacity() > 0) floats.get(0).coerceIn(0f, 1f) else 0f
                val dragX = if (floats.capacity() > 2) floats.get(2) else 0f
                val dragY = if (floats.capacity() > 3) floats.get(3) else 0f
                alpha = progress.coerceIn(0.05f, 1f)
                translationX = dragX
                translationY = dragY
                val scale = 0.92f + (0.08f * progress)
                scaleX = scale
                scaleY = scale
                clip = true
            }
            .drawWithContent {
                controller.expandedSnapshot?.let { drawLayer(it) }
                    ?: controller.collapsedSnapshot?.let { drawLayer(it) }
                drawContent()
            },
        content = heroContent,
    )
}

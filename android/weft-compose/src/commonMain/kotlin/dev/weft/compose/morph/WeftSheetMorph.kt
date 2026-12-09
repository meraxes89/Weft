package dev.weft.compose.morph

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.weft.WeftConfig
import dev.weft.WeftSlotChannel
import dev.weft.WeftSlotReader
import dev.weft.compose.WeftWakeAuthority
import dev.weft.compose.WeftWakeLease
import dev.weft.compose.weftLayer
import kotlin.math.roundToInt

/**
 * Discrete 5-state sheet morph lifecycle.
 *
 * Only state transitions notify Compose composition; continuous 120 Hz geometry
 * runs in [Modifier.weftLayer] and draw phase.
 */
public enum class WeftMorphState {
    Collapsed,
    Expanding,
    ExpandedShell,
    Hydrated,
    Collapsing,
}

/**
 * Primitive 16-float anchor table for zero-allocation sheet & hero-artwork morphing.
 * Layout: `[0..3]=collapsedSheet`, `[4..7]=collapsedArt`, `[8..11]=expandedSheet`,
 * `[12..15]=expandedArt` (`left, top, right, bottom` in px).
 */
@Stable
public class WeftMorphAnchors {
    @PublishedApi
    internal val rects: FloatArray = FloatArray(16)

    public fun setCollapsedSheet(l: Float, t: Float, r: Float, b: Float) {
        rects[0] = l; rects[1] = t; rects[2] = r; rects[3] = b
    }

    public fun setCollapsedArt(l: Float, t: Float, r: Float, b: Float) {
        rects[4] = l; rects[5] = t; rects[6] = r; rects[7] = b
    }

    public fun setExpandedSheet(l: Float, t: Float, r: Float, b: Float) {
        rects[8] = l; rects[9] = t; rects[10] = r; rects[11] = b
    }

    public fun setExpandedArt(l: Float, t: Float, r: Float, b: Float) {
        rects[12] = l; rects[13] = t; rects[14] = r; rects[15] = b
    }

    internal fun lerpRect(collapsedOffset: Int, expandedOffset: Int, t: Float, out: FloatArray) {
        val clamped = t.coerceIn(0f, 1f)
        val inv = 1f - clamped
        out[0] = rects[collapsedOffset] * inv + rects[expandedOffset] * clamped
        out[1] = rects[collapsedOffset + 1] * inv + rects[expandedOffset + 1] * clamped
        out[2] = rects[collapsedOffset + 2] * inv + rects[expandedOffset + 2] * clamped
        out[3] = rects[collapsedOffset + 3] * inv + rects[expandedOffset + 3] * clamped
    }
}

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

    public var morphState: WeftMorphState by mutableStateOf(WeftMorphState.Collapsed)
        private set

    public var collapsedSnapshot: GraphicsLayer? = null
        private set

    public var expandedSnapshot: GraphicsLayer? = null
        private set

    private var manualLease: WeftWakeLease? = null

    public fun beginExpand(miniPlayerLayer: GraphicsLayer?) {
        collapsedSnapshot = miniPlayerLayer
        phase = WeftSheetPhase.Morphing
        morphState = WeftMorphState.Expanding
        acquireMorphLease()
    }

    /**
     * Captures the 1-frame hardware snapshot BEFORE flipping [phase] to [WeftSheetPhase.Morphing]
     * so [Expanded] content is guaranteed recorded prior to unmounting.
     */
    public fun beginCollapse(captureExpandedLayer: () -> GraphicsLayer?) {
        expandedSnapshot = captureExpandedLayer()
        phase = WeftSheetPhase.Morphing
        morphState = WeftMorphState.Collapsing
        acquireMorphLease()
    }

    public fun onSpringSettled(expanded: Boolean) {
        manualLease?.release()
        phase = if (expanded) WeftSheetPhase.Expanded else WeftSheetPhase.Collapsed
        morphState = if (expanded) WeftMorphState.ExpandedShell else WeftMorphState.Collapsed
        if (!expanded) {
            expandedSnapshot = null
            collapsedSnapshot = null
        }
    }

    /**
     * Promotes [WeftMorphState.ExpandedShell] to [WeftMorphState.Hydrated] after settle Frame 0.
     */
    public fun onHydrated() {
        if (morphState == WeftMorphState.ExpandedShell) {
            morphState = WeftMorphState.Hydrated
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

/**
 * 5-state sheet morph host (`Collapsed -> Expanding -> ExpandedShell -> Hydrated -> Collapsing`).
 *
 * Keeps [expandedShellContent] and [expandedDeferredContent] completely unmounted during
 * morphing, animating only a 4-primitive hardware proxy driven by [controller.slotReader].
 * Respects [WeftConfig.enableSheetMorphProxy].
 */
@Composable
public fun WeftSheetMorphHost(
    controller: WeftSheetMorphController,
    anchors: WeftMorphAnchors,
    heroArtwork: () -> ImageBitmap?,
    paletteColors: LongArray,
    modifier: Modifier = Modifier,
    collapsedContent: @Composable (Modifier) -> Unit,
    expandedShellContent: @Composable () -> Unit,
    expandedDeferredContent: @Composable () -> Unit,
) {
    if (!WeftConfig.enableSheetMorphProxy) {
        Box(modifier = modifier.fillMaxSize()) {
            collapsedContent(Modifier)
            if (controller.morphState == WeftMorphState.ExpandedShell ||
                controller.morphState == WeftMorphState.Hydrated ||
                controller.phase == WeftSheetPhase.Expanded
            ) {
                expandedShellContent()
                expandedDeferredContent()
            }
        }
        return
    }

    LaunchedEffect(controller.morphState) {
        if (controller.morphState == WeftMorphState.ExpandedShell) {
            // Defer heavy lyrics/badges hydration until after settle Frame 0 commits.
            withFrameNanos { }
            controller.onHydrated()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        when (controller.morphState) {
            WeftMorphState.Collapsed -> {
                collapsedContent(Modifier)
            }

            WeftMorphState.Expanding,
            WeftMorphState.Collapsing,
            -> {
                WeftMorphProxyScene(
                    controller = controller,
                    anchors = anchors,
                    heroArtwork = heroArtwork,
                    paletteColors = paletteColors,
                )
            }

            WeftMorphState.ExpandedShell -> {
                expandedShellContent()
            }

            WeftMorphState.Hydrated -> {
                expandedShellContent()
                expandedDeferredContent()
            }
        }
    }
}

@Composable
private fun WeftMorphProxyScene(
    controller: WeftSheetMorphController,
    anchors: WeftMorphAnchors,
    heroArtwork: () -> ImageBitmap?,
    paletteColors: LongArray,
) {
    val reader = controller.slotReader
    val topColor = if (paletteColors.isNotEmpty()) Color(paletteColors[0].toULong()) else Color(0xFF1A1A1A)
    val bottomColor = if (paletteColors.size > 1) Color(paletteColors[1].toULong()) else Color.Black
    val gradientBrush = remember(topColor, bottomColor) {
        Brush.verticalGradient(listOf(topColor, bottomColor))
    }
    val sheetRect = remember { FloatArray(4) }
    val artRect = remember { FloatArray(4) }

    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .weftLayer(reader) {
                val progress = if (floats.capacity() > 0) floats.get(0).coerceIn(0f, 1f) else 0f
                val dragX = if (floats.capacity() > 2) floats.get(2) else 0f
                translationX = dragX
                alpha = if (progress <= 0.001f) 0f else 1f
            },
    ) {
        val slot = reader.claimNext(-1)
        val progress = if (slot >= 0) {
            try {
                val floats = reader.floatView(slot)
                if (floats.capacity() > 0) floats.get(0).coerceIn(0f, 1f) else 0f
            } finally {
                reader.releaseSlot(slot)
            }
        } else {
            0f
        }

        // 1. Background scrim
        drawRect(color = Color.Black.copy(alpha = 0.55f * progress))

        // 2. Interpolated sheet surface with palette gradient
        anchors.lerpRect(0, 8, progress, sheetRect)
        val sw = (sheetRect[2] - sheetRect[0]).coerceAtLeast(1f)
        val sh = (sheetRect[3] - sheetRect[1]).coerceAtLeast(1f)
        val cornerPx = 28f * (1f - progress)
        drawRoundRect(
            brush = gradientBrush,
            topLeft = Offset(sheetRect[0], sheetRect[1]),
            size = Size(sw, sh),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
        )

        // 3. Cross-faded snapshot layer
        val snapshot = if (controller.morphState == WeftMorphState.Collapsing) {
            controller.expandedSnapshot
        } else {
            controller.collapsedSnapshot
        }
        if (snapshot != null) {
            drawLayer(snapshot)
        }

        // 4. Shared hero artwork interpolated from collapsedArt -> expandedArt
        val art = heroArtwork()
        if (art != null) {
            anchors.lerpRect(4, 12, progress, artRect)
            val aw = (artRect[2] - artRect[0]).roundToInt().coerceAtLeast(1)
            val ah = (artRect[3] - artRect[1]).roundToInt().coerceAtLeast(1)
            drawImage(
                image = art,
                dstOffset = IntOffset(artRect[0].roundToInt(), artRect[1].roundToInt()),
                dstSize = IntSize(aw, ah),
            )
        }
    }
}

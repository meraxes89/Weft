package dev.weft.compose.plane

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntSize
import dev.weft.WeftConfig
import dev.weft.compose.backdrop.WeftBackdropConfig
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/**
 * Multi-rate spatial x temporal render plane coordinator.
 *
 * Splits heavy playback screens into:
 * - Plane 0 (`AmbientPlane`): 0.25x quantized offscreen layer paced at 24-30 Hz.
 * - Plane 1 (`StaticChromePlane`): 1.0x 0 Hz event-driven cached `GraphicsLayer`.
 * - Plane 2 (`MotionPlane`): 1.0x 120 Hz direct-canvas draw pass (no offscreen FBO).
 */
@Stable
public class WeftRenderPlaneState(
    public val minAmbientIntervalNs: Long = 33_333_333L,
) {
    private val timeOrigin = TimeSource.Monotonic.markNow()
    private var lastAmbientCaptureNs: Long = Long.MIN_VALUE
    private var ambientDirty: Boolean = true

    public fun markAmbientDirty() {
        ambientDirty = true
    }

    public fun shouldCaptureAmbient(): Boolean =
        shouldCaptureAmbient(timeOrigin.elapsedNow().inWholeNanoseconds)

    public fun shouldCaptureAmbient(nowNs: Long): Boolean {
        if (ambientDirty) {
            ambientDirty = false
            lastAmbientCaptureNs = nowNs
            return true
        }
        val elapsed = nowNs - lastAmbientCaptureNs
        if (elapsed >= minAmbientIntervalNs) {
            lastAmbientCaptureNs = nowNs
            return true
        }
        return false
    }

    public companion object {
        private val ambientBackdropConfig = WeftBackdropConfig()

        /**
         * Computes 32 px-aligned 0.25x offscreen dimensions for [viewportWidth] x [viewportHeight].
         */
        public fun quantizedAmbientSize(viewportWidth: Int, viewportHeight: Int): IntSize {
            if (viewportWidth <= 0 || viewportHeight <= 0) return IntSize(32, 32)
            val w = ambientBackdropConfig.quantizedDimensionPx(viewportWidth)
            val h = ambientBackdropConfig.quantizedDimensionPx(viewportHeight)
            return IntSize(w, h)
        }
    }
}

/**
 * 3-plane render host for active playback surfaces.
 *
 * When [WeftConfig.multiRatePlaybackPlanes] is `false`, renders all three planes directly
 * without offscreen caching or rate decoupling (useful for A/B bisection).
 */
@Composable
public fun WeftRenderPlaneHost(
    ambientKey: Any?,
    chromeKey: Any?,
    modifier: Modifier = Modifier,
    state: WeftRenderPlaneState = remember { WeftRenderPlaneState() },
    ambientDraw: DrawScope.() -> Unit,
    staticChromeContent: @Composable BoxScope.() -> Unit,
    motionContent: @Composable BoxScope.() -> Unit,
) {
    if (!WeftConfig.multiRatePlaybackPlanes) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .drawWithCache {
                    onDrawBehind { ambientDraw() }
                },
        ) {
            staticChromeContent()
            motionContent()
        }
        return
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Plane 0: 0.25x quantized 24-30 Hz AmbientPlane
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val qSize = WeftRenderPlaneState.quantizedAmbientSize(
                        size.width.roundToInt(),
                        size.height.roundToInt(),
                    )
                    val scaleXUp = if (qSize.width > 0) size.width / qSize.width.toFloat() else 1f
                    val scaleYUp = if (qSize.height > 0) size.height / qSize.height.toFloat() else 1f
                    state.markAmbientDirty()
                    val ambientLayer = obtainGraphicsLayer()
                    onDrawBehind {
                        // Record at 0.25x quantized resolution inside the offscreen layer.
                        if (state.shouldCaptureAmbient()) {
                            ambientLayer.record(size = qSize) {
                                scale(
                                    scaleX = qSize.width.toFloat() / size.width.coerceAtLeast(1f),
                                    scaleY = qSize.height.toFloat() / size.height.coerceAtLeast(1f),
                                    pivot = androidx.compose.ui.geometry.Offset.Zero,
                                ) {
                                    ambientDraw()
                                }
                            }
                        }
                        scale(
                            scaleX = scaleXUp,
                            scaleY = scaleYUp,
                            pivot = androidx.compose.ui.geometry.Offset.Zero,
                        ) {
                            drawLayer(ambientLayer)
                        }
                    }
                },
        )

        // Plane 1: 1.0x 0 Hz event-driven cached StaticChromePlane
        androidx.compose.runtime.key(chromeKey) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        compositingStrategy = CompositingStrategy.Offscreen
                    },
                content = staticChromeContent,
            )
        }

        // Plane 2: 1.0x 120 Hz direct-canvas MotionPlane (no offscreen FBO)
        Box(
            modifier = Modifier.fillMaxSize(),
            content = motionContent,
        )
    }
}

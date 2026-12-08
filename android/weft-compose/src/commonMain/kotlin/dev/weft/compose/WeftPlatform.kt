package dev.weft.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import dev.weft.WeftSlotChannel
import dev.weft.playhead.WeftPlayheadChannel

internal fun interface WeftFrameCallback {
    fun doFrame(frameTimeNanos: Long)
}

internal interface WeftFrameScheduler {
    fun postFrameCallback(callback: WeftFrameCallback)
    fun removeFrameCallback(callback: WeftFrameCallback)
}

internal expect fun defaultWeftFrameScheduler(): WeftFrameScheduler

internal expect fun supportsHardwareBlur(): Boolean

internal expect class WeftConsumerRegistry() {
    fun retain(key: Any): Boolean
    fun release(key: Any)
}

/**
 * Remembers a [WeftSlotChannel] scoped to this Composable's lifecycle, closing
 * it automatically when leaving composition (works across all 5 KMP targets).
 */
@Composable
public fun rememberWeftSlotChannel(
    slotBytes: Int,
    maxReaders: Int = 4,
): WeftSlotChannel {
    val channel = remember(slotBytes, maxReaders) {
        WeftSlotChannel(slotBytes = slotBytes, maxReaders = maxReaders)
    }
    DisposableEffect(channel) {
        onDispose { channel.close() }
    }
    return channel
}

/**
 * Remembers a [WeftPlayheadChannel] scoped to this Composable's lifecycle, closing
 * it automatically when leaving composition (works across all 5 KMP targets).
 */
@Composable
public fun rememberWeftPlayheadChannel(
    maxReaders: Int = 4,
): WeftPlayheadChannel {
    val channel = remember(maxReaders) {
        WeftPlayheadChannel(maxReaders = maxReaders)
    }
    DisposableEffect(channel) {
        onDispose { channel.close() }
    }
    return channel
}

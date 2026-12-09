package dev.weft.compose.texture

import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Fling-aware KMP texture pool that clamps decoded album art to [maxSlotDimensionPx]
 * (`360x360` RGBA8888 = 518 KB vs 4.66 MB at 1080x1080), caches up to [maxBytes] (24 MB),
 * and defers GPU texture promotion during fast flings.
 */
@Stable
public class WeftTexturePool(
    public val maxBytes: Long = 24L * 1024L * 1024L,
    public val maxSlotDimensionPx: Int = 360,
    public val freezeFlingVelocityPxPerSec: Float = 2500f,
    public val resumeFlingVelocityPxPerSec: Float = 1200f,
) {
    private data class CacheEntry(
        val bitmap: ImageBitmap,
        val byteCount: Long,
    )

    private val mutex = Mutex()
    private val lru = LinkedHashMap<String, CacheEntry>(32)
    public var currentBytes: Long = 0L
        private set

    public var isFlingGated: Boolean = false
        private set

    public fun setFlingGate(isFastFling: Boolean) {
        isFlingGated = isFastFling
    }

    public fun updateScrollVelocity(velocityPxPerSec: Float) {
        val speed = abs(velocityPxPerSec)
        if (!isFlingGated && speed > freezeFlingVelocityPxPerSec) {
            isFlingGated = true
        } else if (isFlingGated && speed < resumeFlingVelocityPxPerSec) {
            isFlingGated = false
        }
    }

    /** Clamps target dimensions to `<= maxSlotDimensionPx` while preserving aspect ratio. */
    public fun clampDimensions(targetWidthPx: Int, targetHeightPx: Int): Pair<Int, Int> {
        val w = targetWidthPx.coerceAtLeast(1)
        val h = targetHeightPx.coerceAtLeast(1)
        val maxDim = maxOf(w, h)
        if (maxDim <= maxSlotDimensionPx) return w to h
        val scale = maxSlotDimensionPx.toFloat() / maxDim.toFloat()
        return (w * scale).roundToInt().coerceAtLeast(1) to (h * scale).roundToInt().coerceAtLeast(1)
    }

    public suspend fun getCached(key: String): ImageBitmap? = mutex.withLock {
        val hit = lru.remove(key) ?: return@withLock null
        lru[key] = hit
        hit.bitmap
    }

    public suspend fun acquireExact(
        key: String,
        targetWidthPx: Int,
        targetHeightPx: Int,
        decoder: suspend (reqW: Int, reqH: Int) -> ImageBitmap?,
    ): ImageBitmap? {
        getCached(key)?.let { return it }
        if (isFlingGated) return null

        val (reqW, reqH) = clampDimensions(targetWidthPx, targetHeightPx)
        val decoded = decoder(reqW, reqH) ?: return null
        val entryBytes = decoded.width.toLong() * decoded.height.toLong() * 4L

        mutex.withLock {
            lru.remove(key)?.let { old -> currentBytes -= old.byteCount }
            lru[key] = CacheEntry(decoded, entryBytes)
            currentBytes += entryBytes
            evictIfNeededLocked()
        }
        return decoded
    }

    public suspend fun clear() {
        mutex.withLock {
            lru.clear()
            currentBytes = 0L
        }
    }

    private fun evictIfNeededLocked() {
        val iter = lru.entries.iterator()
        while (currentBytes > maxBytes && iter.hasNext()) {
            val eldest = iter.next()
            currentBytes -= eldest.value.byteCount
            iter.remove()
        }
    }
}

/**
 * Decodes encoded image bytes into an [ImageBitmap] clamped to `[targetWidthPx, targetHeightPx]`.
 * On Android API 28+, uses `ImageDecoder.ALLOCATOR_HARDWARE` directly into an `AHardwareBuffer`
 * off the RenderThread (0 `glTexSubImage2D` upload stall).
 */
public expect suspend fun decodeHardwareBitmap(
    bytes: ByteArray,
    targetWidthPx: Int,
    targetHeightPx: Int,
): ImageBitmap?

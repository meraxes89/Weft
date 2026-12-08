// WeftBitmapTexture.kt — Zero-copy ping-pong DirectByteBuffer -> Bitmap -> BitmapShader bridge
//
// WHY EXISTS (StreamifyWeft spec §3, AOSP Catch #2/#3): A single shared Bitmap races the
// UI thread against HWUI's asynchronous RenderThread (torn frames, copy-on-write stalls)
// and BitmapShader caches its native SkShader*/mGenerationId, silently freezing on frame 0.
// Pre-allocating a dual Bitmap + BitmapShader pair and flipping `front = front xor 1` after
// every upload guarantees the RenderThread only ever samples a fully-written front buffer.
//
// HOT-PATH RULES (AGENTS.md): uploadIfNew()/uploadSlot() perform ZERO heap allocation.
// Window positioning mutates the caller-owned ByteBuffer's position/limit and restores them
// (never `slice()`, which allocates a new DirectByteBuffer wrapper per frame).

package dev.weft.compose.texture

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Shader
import android.os.Build
import dev.weft.WeftSlotReader
import java.nio.ByteBuffer

/** Creation-time color interpretation of a [WeftBitmapTexture]. */
public enum class WeftTextureColorMode {
    /**
     * Raw non-color data (FFT bins, LUTs). The bitmap is allocated in
     * [ColorSpace.Named.LINEAR_SRGB] so AGSL `setInputBuffer` bindings bypass sRGB gamma
     * curves and alpha premultiplication entirely (no `0.5 -> 0.214` gamma distortion).
     */
    DATA_RAW,

    /**
     * Standard display color pixels. The bitmap is allocated in sRGB and must be bound via
     * `setInputShader` for color-managed sampling.
     */
    COLOR_SRGB,
}

/**
 * Zero-copy, ping-ponged DirectByteBuffer -> Bitmap -> BitmapShader bridge.
 *
 * Pre-allocates 2 Bitmaps and 2 BitmapShaders at init (e.g. 8 KB total for a
 * `1024x1 ARGB_8888` FFT row):
 * - Eliminates UI-thread vs RenderThread pixel-buffer races and Skia copy-on-write stalls.
 * - Forces BitmapShader native SkImage refresh via a static identity [Matrix]
 *   (0 B allocated), preventing stale `SkShader*` / generation-ID caching on API 33-36.
 * - Supports both standalone pull ([uploadIfNew]) and coordinated hub push ([uploadSlot]).
 *
 * Slot safety: the reader-held slot is released via [releaseActiveSlot] on [close] or when
 * a different [WeftSlotReader] is passed to [uploadIfNew]. Never retain [ByteBuffer] views
 * across [WeftSlotReader.releaseSlot].
 *
 * Pixel layout (little-endian ARM64, `ARGB_8888`): bytes `[R, G, B, A]` per pixel, i.e.
 * packed `Int` `0xAABBGGRR` — NOT Android `Color.argb` (`0xAARRGGBB`). See
 * `WeftSlotReader.byteView` for the full producer packing contract.
 */
public class WeftBitmapTexture(
    public val width: Int,
    public val height: Int,
    public val config: Bitmap.Config = Bitmap.Config.ARGB_8888,
    public val colorMode: WeftTextureColorMode = WeftTextureColorMode.DATA_RAW,
    tileX: Shader.TileMode = Shader.TileMode.CLAMP,
    tileY: Shader.TileMode = Shader.TileMode.CLAMP,
) : AutoCloseable {

    init {
        require(width > 0 && height > 0) { "Texture dimensions must be positive: ${width}x${height}" }
    }

    public val bytesPerPixel: Int = when (config) {
        Bitmap.Config.ALPHA_8 -> 1
        Bitmap.Config.RGB_565 -> 2
        Bitmap.Config.ARGB_8888 -> 4
        else -> throw IllegalArgumentException("Unsupported WeftBitmapTexture config: $config")
    }

    public val expectedByteCount: Int = width * height * bytesPerPixel

    private val bitmaps: Array<Bitmap> = Array(2) { createBackingBitmap(width, height, config, colorMode) }
    private val shaders: Array<BitmapShader> = Array(2) { i ->
        BitmapShader(bitmaps[i], tileX, tileY)
    }

    private var frontIndex: Int = 0
    private var activeSlot: Int = -1
    private var lastReader: WeftSlotReader? = null
    private var lastUploadedEpoch: Long = -1L
    private var closed: Boolean = false

    /** Monotonic upload counter; advances ONLY when new pixel data was copied into the GPU texture. */
    public var frameStamp: Long = 0L
        private set

    /** Currently active front Bitmap (safe for RenderThread / Canvas sampling). */
    public val bitmap: Bitmap
        get() = bitmaps[frontIndex]

    /** Currently active front BitmapShader (pass to `RuntimeShader.setInputBuffer` / `setInputShader`). */
    public val bitmapShader: BitmapShader
        get() = shaders[frontIndex]

    /**
     * Standalone pull mode: claims the next slot from [reader] and uploads directly from its
     * pre-mapped direct [ByteBuffer] into the back Bitmap, swapping front/back atomically.
     *
     * @param byteOffset byte offset inside the slot buffer where the pixel row starts
     * (e.g. `32` when scalar metrics share the slot ahead of the pixel payload).
     *
     * Returns `true` if a new slot was claimed and uploaded, `false` if no new slot was
     * available (0 copies, 0 GPU uploads, [frameStamp] unchanged).
     */
    public fun uploadIfNew(
        reader: WeftSlotReader,
        byteOffset: Int = 0,
    ): Boolean {
        check(!closed) { "WeftBitmapTexture is closed" }
        if (lastReader != null && lastReader !== reader) {
            releaseActiveSlot()
        }
        lastReader = reader

        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot < 0) return false
        activeSlot = nextSlot

        val buf = reader.byteView(nextSlot)
        uploadDirectBuffer(buf, byteOffset)
        return true
    }

    /**
     * Coordinated push mode: uploads from a slot already claimed by a frame hub or a shader
     * draw node, gated by monotonic [epoch] so duplicate calls on the same frame no-op.
     *
     * @param epoch monotonic frame discriminator (e.g. `slotProdTimestampNs`); equal
     * consecutive epochs are deduplicated (0 copies, [frameStamp] unchanged).
     */
    public fun uploadSlot(
        epoch: Long,
        buf: ByteBuffer,
        byteOffset: Int = 0,
    ): Boolean {
        check(!closed) { "WeftBitmapTexture is closed" }
        if (epoch == lastUploadedEpoch) return false
        lastUploadedEpoch = epoch
        uploadDirectBuffer(buf, byteOffset)
        return true
    }

    private fun uploadDirectBuffer(buf: ByteBuffer, byteOffset: Int) {
        val end = byteOffset + expectedByteCount
        require(byteOffset >= 0 && end <= buf.capacity()) {
            "Slot buffer capacity (${buf.capacity()} B) < required range [$byteOffset, $end)"
        }

        val backIndex = frontIndex xor 1
        val targetBitmap = bitmaps[backIndex]

        // Zero-alloc window positioning (NEVER call buf.slice() — that allocates).
        val prevLimit = buf.limit()
        val prevPos = buf.position()
        try {
            buf.limit(end)
            buf.position(byteOffset)
            targetBitmap.copyPixelsFromBuffer(buf)
        } finally {
            buf.limit(prevLimit)
            buf.position(prevPos)
        }

        // Force BitmapShader to discard its cached SkShader* and pick up the bumped
        // SkPixelRef generationID (AOSP Catch #2 — stale SkShader binding freeze).
        shaders[backIndex].setLocalMatrix(IDENTITY_MATRIX)
        frontIndex = backIndex
        frameStamp++
    }

    /** Releases the reader-held slot back to the channel (paired with the last successful claim). */
    public fun releaseActiveSlot() {
        val slot = activeSlot
        val reader = lastReader
        if (slot >= 0 && reader != null) {
            activeSlot = -1
            reader.releaseSlot(slot)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseActiveSlot()
        lastReader = null
        bitmaps[0].recycle()
        bitmaps[1].recycle()
    }

    private companion object {
        val IDENTITY_MATRIX: Matrix = Matrix()

        /**
         * `DATA_RAW` + `ARGB_8888` allocates a LINEAR_SRGB bitmap (API 26+) so Skia skips
         * both the sRGB gamma curve and alpha premultiplication for raw data bindings
         * (AOSP Catch #3). API 24-25 has no LINEAR_SRGB overload and falls back to the
         * sRGB bitmap (bind via setInputShader only).
         */
        fun createBackingBitmap(
            width: Int,
            height: Int,
            config: Bitmap.Config,
            colorMode: WeftTextureColorMode,
        ): Bitmap {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                config == Bitmap.Config.ARGB_8888 &&
                colorMode == WeftTextureColorMode.DATA_RAW
            ) {
                return Bitmap.createBitmap(
                    /* display = */ null,
                    width,
                    height,
                    config,
                    /* hasAlpha = */ true,
                    ColorSpace.get(ColorSpace.Named.LINEAR_SRGB),
                )
            }
            return Bitmap.createBitmap(width, height, config)
        }
    }
}

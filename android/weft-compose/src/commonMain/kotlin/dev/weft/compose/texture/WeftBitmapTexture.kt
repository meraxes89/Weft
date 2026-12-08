package dev.weft.compose.texture

import dev.weft.WeftByteView
import dev.weft.WeftSlotReader

/** Portable pixel format for [WeftBitmapTexture]. */
public enum class WeftTextureFormat {
    ARGB_8888,
    ALPHA_8,
    RGB_565,
}

/** Portable shader tile mode for [WeftBitmapTexture]. */
public enum class WeftTextureTileMode {
    CLAMP,
    REPEAT,
    MIRROR,
}

/** Creation-time color interpretation of a [WeftBitmapTexture]. */
public enum class WeftTextureColorMode {
    /**
     * Raw non-color data (FFT bins, LUTs). Uses LINEAR_SRGB / unpremultiplied data
     * bindings so sRGB gamma curves and alpha premultiplication are bypassed.
     */
    DATA_RAW,

    /**
     * Standard display color pixels (sRGB).
     */
    COLOR_SRGB,
}

/**
 * Zero-copy, ping-ponged buffer -> GPU texture/shader bridge.
 *
 * - Android: dual pre-allocated `Bitmap` + `BitmapShader` (`LINEAR_SRGB` + `setInputBuffer`).
 * - Skiko (Desktop/iOS/WasmJS): dual pre-allocated Skia `Bitmap` + `Shader` (`makeShader`).
 */
public expect class WeftBitmapTexture(
    width: Int,
    height: Int,
    format: WeftTextureFormat = WeftTextureFormat.ARGB_8888,
    colorMode: WeftTextureColorMode = WeftTextureColorMode.DATA_RAW,
    tileX: WeftTextureTileMode = WeftTextureTileMode.CLAMP,
    tileY: WeftTextureTileMode = WeftTextureTileMode.CLAMP,
) : AutoCloseable {
    public val width: Int
    public val height: Int
    public val colorMode: WeftTextureColorMode
    public val bytesPerPixel: Int
    public val expectedByteCount: Int
    public var frameStamp: Long
        private set

    public fun uploadIfNew(reader: WeftSlotReader, byteOffset: Int = 0): Boolean
    public fun uploadSlot(epoch: Long, buf: WeftByteView, byteOffset: Int = 0): Boolean
    public fun releaseActiveSlot()
    override fun close()
}

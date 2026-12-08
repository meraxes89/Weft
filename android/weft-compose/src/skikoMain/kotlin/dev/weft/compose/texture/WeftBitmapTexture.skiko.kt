package dev.weft.compose.texture

import dev.weft.WeftByteView
import dev.weft.WeftSlotReader
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorInfo
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Shader

public actual class WeftBitmapTexture actual constructor(
    public actual val width: Int,
    public actual val height: Int,
    format: WeftTextureFormat,
    public actual val colorMode: WeftTextureColorMode,
    tileX: WeftTextureTileMode,
    tileY: WeftTextureTileMode,
) : AutoCloseable {

    init {
        require(width > 0 && height > 0) { "Texture dimensions must be positive: ${width}x${height}" }
    }

    public actual val bytesPerPixel: Int = when (format) {
        WeftTextureFormat.ALPHA_8 -> 1
        WeftTextureFormat.RGB_565 -> 2
        WeftTextureFormat.ARGB_8888 -> 4
    }

    public actual val expectedByteCount: Int = width * height * bytesPerPixel

    private val colorType = when (format) {
        WeftTextureFormat.ALPHA_8 -> ColorType.ALPHA_8
        WeftTextureFormat.RGB_565 -> ColorType.RGB_565
        WeftTextureFormat.ARGB_8888 -> ColorType.RGBA_8888
    }
    private val alphaType = if (colorMode == WeftTextureColorMode.DATA_RAW) {
        ColorAlphaType.UNPREMUL
    } else {
        ColorAlphaType.PREMUL
    }
    private val skiaColorSpace = if (colorMode == WeftTextureColorMode.DATA_RAW) {
        ColorSpace.sRGBLinear
    } else {
        ColorSpace.sRGB
    }
    private val colorInfo = ColorInfo(colorType, alphaType, skiaColorSpace)
    private val imageInfo = ImageInfo(colorInfo, width, height)
    private val skiaTileX = toSkiaTileMode(tileX)
    private val skiaTileY = toSkiaTileMode(tileY)

    private val stagingBytes = ByteArray(expectedByteCount)
    private val bitmaps = Array(2) { Bitmap().apply { allocPixels(imageInfo) } }
    private val shaders = arrayOfNulls<Shader>(2)

    private var frontIndex: Int = 0
    private var activeSlot: Int = -1
    private var lastReader: WeftSlotReader? = null
    private var lastUploadedEpoch: Long = -1L
    private var closed: Boolean = false

    public actual var frameStamp: Long = 0L
        private set

    internal val skiaShader: Shader
        get() = shaders[frontIndex] ?: run {
            val img = Image.makeFromBitmap(bitmaps[frontIndex])
            img.makeShader(skiaTileX, skiaTileY).also { shaders[frontIndex] = it }
        }

    public actual fun uploadIfNew(reader: WeftSlotReader, byteOffset: Int): Boolean {
        check(!closed) { "WeftBitmapTexture is closed" }
        if (lastReader != null && lastReader !== reader) {
            releaseActiveSlot()
        }
        lastReader = reader

        val nextSlot = reader.claimNext(activeSlot)
        if (nextSlot < 0) return false
        activeSlot = nextSlot

        uploadView(reader.byteView(nextSlot), byteOffset)
        return true
    }

    public actual fun uploadSlot(epoch: Long, buf: WeftByteView, byteOffset: Int): Boolean {
        check(!closed) { "WeftBitmapTexture is closed" }
        if (epoch == lastUploadedEpoch) return false
        lastUploadedEpoch = epoch
        uploadView(buf, byteOffset)
        return true
    }

    private fun uploadView(buf: WeftByteView, byteOffset: Int) {
        val end = byteOffset + expectedByteCount
        require(byteOffset >= 0 && end <= buf.capacity()) {
            "Slot buffer capacity (${buf.capacity()} B) < required range [$byteOffset, $end)"
        }
        for (i in 0 until expectedByteCount) {
            stagingBytes[i] = buf.get(byteOffset + i)
        }
        val backIndex = frontIndex xor 1
        bitmaps[backIndex].installPixels(imageInfo, stagingBytes, width * bytesPerPixel)
        val img = Image.makeFromBitmap(bitmaps[backIndex])
        shaders[backIndex] = img.makeShader(skiaTileX, skiaTileY)
        frontIndex = backIndex
        frameStamp++
    }

    public actual fun releaseActiveSlot() {
        val slot = activeSlot
        val reader = lastReader
        if (slot >= 0 && reader != null) {
            activeSlot = -1
            reader.releaseSlot(slot)
        }
    }

    actual override fun close() {
        if (closed) return
        closed = true
        releaseActiveSlot()
        lastReader = null
        bitmaps[0].close()
        bitmaps[1].close()
    }

    private companion object {
        fun toSkiaTileMode(mode: WeftTextureTileMode): FilterTileMode = when (mode) {
            WeftTextureTileMode.REPEAT -> FilterTileMode.REPEAT
            WeftTextureTileMode.MIRROR -> FilterTileMode.MIRROR
            WeftTextureTileMode.CLAMP -> FilterTileMode.CLAMP
        }
    }
}

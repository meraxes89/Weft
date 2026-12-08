package dev.weft.compose.texture

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Shader
import android.os.Build
import dev.weft.WeftByteView
import dev.weft.WeftSlotReader

public actual class WeftBitmapTexture actual constructor(
    public actual val width: Int,
    public actual val height: Int,
    format: WeftTextureFormat,
    public actual val colorMode: WeftTextureColorMode,
    tileX: WeftTextureTileMode,
    tileY: WeftTextureTileMode,
) : AutoCloseable {

    public constructor(
        width: Int,
        height: Int,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888,
        colorMode: WeftTextureColorMode = WeftTextureColorMode.DATA_RAW,
        tileX: Shader.TileMode = Shader.TileMode.CLAMP,
        tileY: Shader.TileMode = Shader.TileMode.CLAMP,
    ) : this(
        width = width,
        height = height,
        format = when (config) {
            Bitmap.Config.ALPHA_8 -> WeftTextureFormat.ALPHA_8
            Bitmap.Config.RGB_565 -> WeftTextureFormat.RGB_565
            Bitmap.Config.ARGB_8888 -> WeftTextureFormat.ARGB_8888
            else -> throw IllegalArgumentException("Unsupported WeftBitmapTexture config: $config")
        },
        colorMode = colorMode,
        tileX = when (tileX) {
            Shader.TileMode.REPEAT -> WeftTextureTileMode.REPEAT
            Shader.TileMode.MIRROR -> WeftTextureTileMode.MIRROR
            else -> WeftTextureTileMode.CLAMP
        },
        tileY = when (tileY) {
            Shader.TileMode.REPEAT -> WeftTextureTileMode.REPEAT
            Shader.TileMode.MIRROR -> WeftTextureTileMode.MIRROR
            else -> WeftTextureTileMode.CLAMP
        },
    )

    public val config: Bitmap.Config = when (format) {
        WeftTextureFormat.ALPHA_8 -> Bitmap.Config.ALPHA_8
        WeftTextureFormat.RGB_565 -> Bitmap.Config.RGB_565
        WeftTextureFormat.ARGB_8888 -> Bitmap.Config.ARGB_8888
    }

    init {
        require(width > 0 && height > 0) { "Texture dimensions must be positive: ${width}x${height}" }
    }

    public actual val bytesPerPixel: Int = when (format) {
        WeftTextureFormat.ALPHA_8 -> 1
        WeftTextureFormat.RGB_565 -> 2
        WeftTextureFormat.ARGB_8888 -> 4
    }

    public actual val expectedByteCount: Int = width * height * bytesPerPixel

    private val bitmaps: Array<Bitmap> = Array(2) { createBackingBitmap(width, height, config, colorMode) }
    private val shaders: Array<BitmapShader> = Array(2) { i ->
        BitmapShader(bitmaps[i], toAndroidTileMode(tileX), toAndroidTileMode(tileY))
    }

    private var frontIndex: Int = 0
    private var activeSlot: Int = -1
    private var lastReader: WeftSlotReader? = null
    private var lastUploadedEpoch: Long = -1L
    private var closed: Boolean = false

    public actual var frameStamp: Long = 0L
        private set

    public val bitmap: Bitmap
        get() = bitmaps[frontIndex]

    public val bitmapShader: BitmapShader
        get() = shaders[frontIndex]

    public actual fun uploadIfNew(
        reader: WeftSlotReader,
        byteOffset: Int,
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

    public actual fun uploadSlot(
        epoch: Long,
        buf: WeftByteView,
        byteOffset: Int,
    ): Boolean {
        check(!closed) { "WeftBitmapTexture is closed" }
        if (epoch == lastUploadedEpoch) return false
        lastUploadedEpoch = epoch
        uploadDirectBuffer(buf, byteOffset)
        return true
    }

    private fun uploadDirectBuffer(buf: WeftByteView, byteOffset: Int) {
        val end = byteOffset + expectedByteCount
        require(byteOffset >= 0 && end <= buf.capacity()) {
            "Slot buffer capacity (${buf.capacity()} B) < required range [$byteOffset, $end)"
        }

        val backIndex = frontIndex xor 1
        val targetBitmap = bitmaps[backIndex]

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

        shaders[backIndex].setLocalMatrix(IDENTITY_MATRIX)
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
        bitmaps[0].recycle()
        bitmaps[1].recycle()
    }

    private companion object {
        val IDENTITY_MATRIX: Matrix = Matrix()

        fun toAndroidTileMode(mode: WeftTextureTileMode): Shader.TileMode = when (mode) {
            WeftTextureTileMode.REPEAT -> Shader.TileMode.REPEAT
            WeftTextureTileMode.MIRROR -> Shader.TileMode.MIRROR
            WeftTextureTileMode.CLAMP -> Shader.TileMode.CLAMP
        }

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

package dev.weft.compose.texture

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.nio.ByteBuffer

public actual suspend fun decodeHardwareBitmap(
    bytes: ByteArray,
    targetWidthPx: Int,
    targetHeightPx: Int,
): ImageBitmap? {
    if (bytes.isEmpty()) return null
    val reqW = targetWidthPx.coerceAtLeast(1)
    val reqH = targetHeightPx.coerceAtLeast(1)

    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            val srcW = info.size.width.coerceAtLeast(1)
            val srcH = info.size.height.coerceAtLeast(1)
            val scale = minOf(reqW.toFloat() / srcW.toFloat(), reqH.toFloat() / srcH.toFloat(), 1f)
            decoder.setTargetSize(
                (srcW * scale).toInt().coerceAtLeast(1),
                (srcH * scale).toInt().coerceAtLeast(1),
            )
        }.asImageBitmap()
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while ((bounds.outWidth / sample) > reqW * 2 && (bounds.outHeight / sample) > reqH * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }
}

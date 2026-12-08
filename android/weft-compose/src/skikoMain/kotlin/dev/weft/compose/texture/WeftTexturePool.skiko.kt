package dev.weft.compose.texture

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode

public actual suspend fun decodeHardwareBitmap(
    bytes: ByteArray,
    targetWidthPx: Int,
    targetHeightPx: Int,
): ImageBitmap? {
    if (bytes.isEmpty()) return null
    val reqW = targetWidthPx.coerceAtLeast(1)
    val reqH = targetHeightPx.coerceAtLeast(1)
    val decoded = Image.makeFromEncoded(bytes)
    if (decoded.width <= reqW && decoded.height <= reqH) {
        return decoded.toComposeImageBitmap()
    }
    val scale = minOf(reqW.toFloat() / decoded.width.toFloat(), reqH.toFloat() / decoded.height.toFloat(), 1f)
    val outW = (decoded.width * scale).toInt().coerceAtLeast(1)
    val outH = (decoded.height * scale).toInt().coerceAtLeast(1)
    val bitmap = Bitmap()
    bitmap.allocN32Pixels(outW, outH)
    val canvas = Canvas(bitmap)
    canvas.drawImageRect(
        decoded,
        Rect.makeWH(decoded.width.toFloat(), decoded.height.toFloat()),
        Rect.makeWH(outW.toFloat(), outH.toFloat()),
        SamplingMode.MITCHELL,
        null,
        true,
    )
    return Image.makeFromBitmap(bitmap).toComposeImageBitmap()
}

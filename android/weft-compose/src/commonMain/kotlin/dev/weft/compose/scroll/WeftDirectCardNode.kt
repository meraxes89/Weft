package dev.weft.compose.scroll

import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/**
 * Bounded cache for pre-laid-out [TextLayoutResult] instances so scrolling shelf cards
 * never trigger HarfBuzz/Minikin text shaping on the UI thread during flings.
 */
@Stable
public class WeftTextPrewarmCache(
    private val maxEntries: Int = 256,
) {
    private val cache = LinkedHashMap<Long, TextLayoutResult>(64, 0.75f)

    public val size: Int
        get() = cache.size

    public fun getOrMeasure(
        text: String,
        style: TextStyle,
        textMeasurer: TextMeasurer,
        maxWidthPx: Int,
        maxLines: Int = 1,
    ): TextLayoutResult? {
        if (text.isEmpty() || maxWidthPx <= 0) return null
        val key = computeKey(text, style, maxWidthPx, maxLines)
        cache[key]?.let { existing ->
            // Refresh LRU order
            cache.remove(key)
            cache[key] = existing
            return existing
        }
        val measured = textMeasurer.measure(
            text = AnnotatedString(text),
            style = style,
            overflow = TextOverflow.Ellipsis,
            maxLines = maxLines,
            constraints = Constraints(maxWidth = maxWidthPx),
        )
        if (cache.size >= maxEntries) {
            val eldestKey = cache.entries.firstOrNull()?.key
            if (eldestKey != null) {
                cache.remove(eldestKey)
            }
        }
        cache[key] = measured
        return measured
    }

    public fun clear() {
        cache.clear()
    }

    private fun computeKey(
        text: String,
        style: TextStyle,
        maxWidthPx: Int,
        maxLines: Int,
    ): Long {
        var h = text.hashCode().toLong()
        h = 31L * h + style.fontSize.value.toBits().toLong()
        h = 31L * h + (style.fontWeight?.weight ?: 400)
        h = 31L * h + maxWidthPx
        h = 31L * h + maxLines
        return h
    }
}

/**
 * Single-node [DrawModifierNode] card renderer that replaces nested `Surface`/`Card`/`Box`/`Text`
 * hierarchies with 1 draw pass: rounded placeholder/surface, optional scrim, and pre-measured
 * [TextLayoutResult]s. Zero text shaping and zero extra LayoutNode allocations during scroll.
 */
public fun Modifier.weftDirectCard(
    titleLayout: TextLayoutResult? = null,
    subtitleLayout: TextLayoutResult? = null,
    cornerRadiusPx: Float = 0f,
    backgroundColor: Color = Color.Transparent,
    scrimBrush: Brush? = null,
    textStartPaddingPx: Float = 0f,
    textBottomPaddingPx: Float = 0f,
    titleSubtitleGapPx: Float = 4f,
): Modifier = this.then(
    WeftDirectCardElement(
        titleLayout = titleLayout,
        subtitleLayout = subtitleLayout,
        cornerRadiusPx = cornerRadiusPx,
        backgroundColor = backgroundColor,
        scrimBrush = scrimBrush,
        textStartPaddingPx = textStartPaddingPx,
        textBottomPaddingPx = textBottomPaddingPx,
        titleSubtitleGapPx = titleSubtitleGapPx,
    ),
)

private data class WeftDirectCardElement(
    val titleLayout: TextLayoutResult?,
    val subtitleLayout: TextLayoutResult?,
    val cornerRadiusPx: Float,
    val backgroundColor: Color,
    val scrimBrush: Brush?,
    val textStartPaddingPx: Float,
    val textBottomPaddingPx: Float,
    val titleSubtitleGapPx: Float,
) : ModifierNodeElement<WeftDirectCardNode>() {
    override fun create(): WeftDirectCardNode = WeftDirectCardNode(
        titleLayout = titleLayout,
        subtitleLayout = subtitleLayout,
        cornerRadiusPx = cornerRadiusPx,
        backgroundColor = backgroundColor,
        scrimBrush = scrimBrush,
        textStartPaddingPx = textStartPaddingPx,
        textBottomPaddingPx = textBottomPaddingPx,
        titleSubtitleGapPx = titleSubtitleGapPx,
    )

    override fun update(node: WeftDirectCardNode) {
        node.titleLayout = titleLayout
        node.subtitleLayout = subtitleLayout
        node.cornerRadiusPx = cornerRadiusPx
        node.backgroundColor = backgroundColor
        node.scrimBrush = scrimBrush
        node.textStartPaddingPx = textStartPaddingPx
        node.textBottomPaddingPx = textBottomPaddingPx
        node.titleSubtitleGapPx = titleSubtitleGapPx
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftDirectCard"
        properties["cornerRadiusPx"] = cornerRadiusPx
        properties["hasTitle"] = titleLayout != null
        properties["hasSubtitle"] = subtitleLayout != null
    }
}

internal class WeftDirectCardNode(
    var titleLayout: TextLayoutResult?,
    var subtitleLayout: TextLayoutResult?,
    var cornerRadiusPx: Float,
    var backgroundColor: Color,
    var scrimBrush: Brush?,
    var textStartPaddingPx: Float,
    var textBottomPaddingPx: Float,
    var titleSubtitleGapPx: Float,
) : Modifier.Node(), DrawModifierNode {

    override fun ContentDrawScope.draw() {
        if (backgroundColor != Color.Transparent) {
            if (cornerRadiusPx > 0f) {
                drawRoundRect(
                    color = backgroundColor,
                    cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
                )
            } else {
                drawRect(color = backgroundColor)
            }
        }

        drawContent()

        if (scrimBrush != null) {
            if (cornerRadiusPx > 0f) {
                drawRoundRect(
                    brush = scrimBrush!!,
                    cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
                )
            } else {
                drawRect(brush = scrimBrush!!)
            }
        }

        val title = titleLayout
        val subtitle = subtitleLayout
        if (title == null && subtitle == null) return

        val subH = subtitle?.size?.height?.toFloat() ?: 0f
        val titleH = title?.size?.height?.toFloat() ?: 0f
        val gap = if (title != null && subtitle != null) titleSubtitleGapPx else 0f
        val blockBottom = (size.height - textBottomPaddingPx).coerceAtLeast(0f)
        val titleTop = (blockBottom - subH - gap - titleH).coerceAtLeast(0f)

        clipRect(right = size.width, bottom = size.height) {
            if (title != null) {
                drawText(
                    textLayoutResult = title,
                    topLeft = Offset(textStartPaddingPx, titleTop),
                )
            }
            if (subtitle != null) {
                val subTop = (blockBottom - subH).coerceAtLeast(0f)
                drawText(
                    textLayoutResult = subtitle,
                    topLeft = Offset(textStartPaddingPx, subTop),
                )
            }
        }
    }
}

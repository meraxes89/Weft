package dev.weft.compose

import androidx.compose.ui.Modifier
import dev.weft.FreshnessRing
import dev.weft.WeftByteView
import dev.weft.WeftFloatView
import dev.weft.WeftIntView

internal class WeftHeddleSlotSource(
    private val heddle: WeftHeddle,
) : WeftSlotSource {

    private var lastSeq: Int = -1

    override fun claimNext(prevSlot: Int): Int {
        val weft = heddle.weft
        weft.claim()
        val seq = weft.rSeq()
        return if (seq != lastSeq) {
            lastSeq = seq
            0
        } else {
            SLOT_NONE
        }
    }

    override fun releaseSlot(slot: Int) {}

    override fun slotProdTimestampNs(slot: Int): Long = 0L

    override fun floatView(slot: Int): WeftFloatView = heddle.weft.rLiveBuf().asFloatBuffer()

    override fun intView(slot: Int): WeftIntView = heddle.weft.rLiveBuf().asIntBuffer()

    override fun byteView(slot: Int): WeftByteView = heddle.weft.rLiveBuf()
}

/** Single-reader [WeftHeddle] convenience overload (Android-only). */
public fun Modifier.weftLayer(
    heddle: WeftHeddle,
    enabled: Boolean = true,
    idlePolicy: WeftIdlePolicy = WeftIdlePolicy.Continuous,
    freshnessRing: FreshnessRing? = null,
    block: WeftLayerScope.() -> Unit,
): Modifier = this then WeftLayerElement(
    sourceKey = heddle,
    sourceFactory = { WeftHeddleSlotSource(heddle) },
    enabled = enabled,
    idlePolicy = idlePolicy,
    freshnessRing = freshnessRing,
    block = block,
)

package dev.weft.compose

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateLayer
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.node.requireLayoutDirection
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import dev.weft.WeftFloatView
import dev.weft.WeftIntView

internal data class WeftHubLayerElement(
    private val hub: WeftFrameHub,
    private val enabled: Boolean,
    private val block: WeftLayerScope.() -> Unit,
) : ModifierNodeElement<WeftHubLayerNode>() {

    override fun create(): WeftHubLayerNode =
        WeftHubLayerNode(hub, enabled, block)

    override fun update(node: WeftHubLayerNode) {
        node.updateConfig(enabled, block)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "weftLayer"
        properties["hub"] = hub
        properties["enabled"] = enabled
    }
}

/**
 * Hub-backed [LayoutModifierNode]: no Choreographer and no claim of its own.
 * The hub's single VSYNC claim fans out through [WeftFrameHub]'s intrusive
 * subscriber list into [onHubSlot], which applies the block to the node-owned
 * explicit [GraphicsLayer] and calls `invalidateLayer()` — 0 recompositions,
 * 0 measures, 0 layouts, 0 B/frame per sibling.
 */
internal class WeftHubLayerNode(
    private val hub: WeftFrameHub,
    private var enabled: Boolean,
    private var block: WeftLayerScope.() -> Unit,
) : Modifier.Node(), LayoutModifierNode, WeftFrameHub.WeftHubSubscriber {

    override val shouldAutoInvalidate: Boolean = false

    override var prevSub: WeftFrameHub.WeftHubSubscriber? = null
    override var nextSub: WeftFrameHub.WeftHubSubscriber? = null

    override val isSubscriberEnabled: Boolean
        get() = enabled && isAttached

    private val scope = WeftLayerScopeImpl()
    private var ownedLayer: GraphicsLayer? = null

    internal var activeSlot: Int = SLOT_NONE
        private set
    private var lastAppliedSlot: Int = SLOT_NONE

    override fun onAttach() {
        ownedLayer = requireGraphicsContext().createGraphicsLayer().also {
            scope.bindLayer(it)
        }
        hub.attach(this)
    }

    override fun onDetach() {
        hub.detach(this)
        ownedLayer?.let {
            scope.bindLayer(null)
            requireGraphicsContext().releaseGraphicsLayer(it)
        }
        ownedLayer = null
        activeSlot = SLOT_NONE
        lastAppliedSlot = SLOT_NONE
    }

    fun updateConfig(newEnabled: Boolean, newBlock: WeftLayerScope.() -> Unit) {
        val blockChanged = newBlock !== block
        enabled = newEnabled
        block = newBlock
        if (blockChanged && activeSlot >= 0 && isAttached) {
            // Re-apply once if the caller lambda captured changed layout constants
            applySlot(activeSlot, 0L, 0L)
            invalidateLayer()
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        scope.updateLayoutGeometry(
            width = placeable.width,
            height = placeable.height,
            density = requireDensity(),
            dir = requireLayoutDirection(),
        )
        if (activeSlot >= 0) {
            applySlot(activeSlot, 0L, 0L)
        }
        val layer = ownedLayer
        return layout(placeable.width, placeable.height) {
            if (layer != null) {
                placeable.placeWithLayer(0, 0, layer = layer)
            } else {
                placeable.place(0, 0)
            }
        }
    }

    override fun onHubSlot(
        slot: Int,
        floats: WeftFloatView,
        ints: WeftIntView,
        frameTimeNanos: Long,
        prodTsNs: Long,
    ) {
        if (!isAttached || !enabled) return
        val isNewSlot = slot != lastAppliedSlot
        applySlot(slot, frameTimeNanos, prodTsNs)
        if (isNewSlot) {
            // Only a NEW slot invalidates: idle VSYNCs do 0 RenderNode work.
            invalidateLayer()
        }
    }

    private fun applySlot(slot: Int, frameTimeNanos: Long, prodTsNs: Long) {
        activeSlot = slot
        lastAppliedSlot = slot
        scope.prepareFrame(
            slot = slot,
            floatBuf = if (slot >= 0) hub.source.floatView(slot) else scope.floats,
            intBuf = if (slot >= 0) hub.source.intView(slot) else scope.ints,
            frameNanos = frameTimeNanos,
            prodTsNs = prodTsNs,
        )
        scope.block()
    }
}

package uk.yurin.kons.window

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import uk.yurin.wlroots.SurfaceId

/**
 * Modifier element for one no-draw input-region rectangle of a native surface.
 *
 * Each rectangle is attached to an actual (invisible) layout node so Compose's
 * hit test sees exactly the surface's declared input region, including popup
 * and subsurface rectangles that extend outside the window's content geometry.
 * The node carries no routing policy and no native reference: the window
 * management layer attaches its own ancestor pointer policy over the
 * presented window and decides which client, if any, receives the event.
 */
internal class InputRegionModifier(
    private val surfaceId: SurfaceId,
    private val rect: IntRect,
) : ModifierNodeElement<InputRegionHitNode>() {
    override fun create(): InputRegionHitNode = InputRegionHitNode()

    override fun update(node: InputRegionHitNode) = Unit

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InputRegionModifier) return false
        return surfaceId == other.surfaceId && rect == other.rect
    }

    override fun hashCode(): Int = 31 * surfaceId.hashCode() + rect.hashCode()
}

/**
 * A pure hit-test target for one input-region rectangle.
 *
 * It never consumes, claims or cancels input, and it never reaches into native
 * state. Sharing sibling hits keeps overlapping rectangles hittable and lets
 * lower window siblings participate, while the window root stays in the hit
 * path so the surrounding window-management modifier observes the physical
 * event exactly once.
 */
internal class InputRegionHitNode : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) = Unit
    override fun onCancelPointerInput() = Unit
    override fun sharePointerInputWithSiblings(): Boolean = true
}

/**
 * A no-op pointer node whose only job is to make its layout node share hit
 * testing with lower siblings.
 *
 * `PointerInputModifierNode.sharePointerInputWithSiblings` only applies to the
 * LayoutNode that owns the node, so an input rectangle nested inside a window
 * cannot by itself stop a higher window sibling from swallowing hit testing.
 * Attaching this element to the Window/Scaffold root makes the overlapping
 * layout arbitration explicit: lower windows (and Compose UI under them) are
 * hit-tested too, and the surrounding policy modifier decides whether an event
 * belongs to Compose UI or to a native client. This node never claims or
 * consumes anything.
 */
internal class ShareSiblingHitsElement : ModifierNodeElement<ShareSiblingHitsNode>() {
    override fun create(): ShareSiblingHitsNode = ShareSiblingHitsNode()
    override fun update(node: ShareSiblingHitsNode) = Unit
    override fun equals(other: Any?): Boolean = other is ShareSiblingHitsElement
    override fun hashCode(): Int = 0x5a17e5
}

internal class ShareSiblingHitsNode : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) = Unit
    override fun onCancelPointerInput() = Unit
    override fun sharePointerInputWithSiblings(): Boolean = true
}

internal fun Modifier.sharePointerInputWithSiblings(): Modifier =
    then(ShareSiblingHitsElement())

/** Pointer node that consumes events inside its bounds without native routing. */
internal class BlockPointerInputElement : ModifierNodeElement<BlockPointerInputNode>() {
    override fun create(): BlockPointerInputNode = BlockPointerInputNode()
    override fun update(node: BlockPointerInputNode) = Unit
    override fun equals(other: Any?): Boolean = other is BlockPointerInputElement
    override fun hashCode(): Int = 0x10b0c4
}

internal class BlockPointerInputNode : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Main) return
        if (bounds.width <= 0 || bounds.height <= 0) return
        for (change in pointerEvent.changes) {
            val position = change.position
            if (position.x >= 0f && position.y >= 0f &&
                position.x < bounds.width.toFloat() && position.y < bounds.height.toFloat()
            ) {
                change.consume()
            }
        }
    }

    override fun onCancelPointerInput() = Unit
}

internal fun Modifier.blockPointerInput(): Modifier = then(BlockPointerInputElement())

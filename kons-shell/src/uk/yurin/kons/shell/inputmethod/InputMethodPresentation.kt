// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.inputmethod

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import uk.yurin.kons.inputmethod.InputTargetToken

/**
 * Identifies one translatable surface that can host an editable target.
 *
 * Native slot surfaces register with their `SlotId` directly; shell chrome
 * containers use these identities so the session recognizes the owner through
 * [InputMethodPresentation.activeOwner] exactly.
 */
internal sealed interface InputMethodOwner {
    /** A portal dialog surface; [identity] is the request identity string. */
    data class Portal(val identity: String) : InputMethodOwner

    /** The NotificationShade surface. */
    data object NotificationShade : InputMethodOwner

    /** A compact TopBar applet popover; [id] is the applet spec. */
    data class Applet(val id: Any) : InputMethodOwner
}

private const val PanelMaxWidthDp = 760f
private const val PanelMaxHeightDp = 312f
private const val PanelMinHeightDp = 248f
private const val PanelOutputReserveDp = 64f
private const val PanelBottomMarginDp = 12f
private const val PanelHorizontalMarginDp = 12f
private const val PanelMarginMinHeightDp = 380f
private const val PanelMarginMinWidthDp = 460f
private const val GapDp = 8f

/** One observation the host delivers; kept so owner changes recompute it. */
private class PresentationInputs(
    val outputs: List<Rect>,
    val pointer: Offset,
    val target: InputTargetToken?,
    val nativeOwner: Any?,
    val targetBounds: Rect?,
    val caret: Rect?,
    val panelRequested: Boolean,
    val dragging: Boolean,
    val density: Float,
)

/** The presentation state Compose readers subscribe to as one snapshot. */
private data class PresentationState(
    val output: Rect? = null,
    val panel: Rect? = null,
    val caret: Rect? = null,
    val targetBounds: Rect? = null,
    val activeOwner: Any? = null,
    val offsetDy: Float = 0f,
)

/**
 * Geometry and avoidance policy shared by the input method layer and every
 * surface that hosts an editable target. All rectangles are root logical
 * pixels; output rectangles already have the desktop origin subtracted.
 *
 * `Modifier.imePresentation(ownerId)` registers the surface's *baseline*
 * (untranslated) bounds and its aggregated focus. Only the owner that holds the
 * edit target translates: a placement offset computed from the caret *before*
 * avoidance, so the transform never accumulates. Drawing, hit testing and the
 * client caret share that same placement, which is also what keeps the backing
 * native window aligned; no workspace, layout kind or workarea changes.
 */
@Stable
internal class InputMethodPresentation : AutoCloseable {
    private class OwnerEntry(var bounds: Rect?, var hasFocus: Boolean)

    private val owners = LinkedHashMap<Any, OwnerEntry>()
    private var inputs: PresentationInputs? = null
    private var closed = false
    private var baselineCaret: Rect? = null
    private var baselineTargetBounds: Rect? = null
    private var sampledCaret: Rect? = null
    private var sampledOwner: Any? = null
    private var renderedOwner: Any? = null
    private var renderedDy = 0f

    private var state by mutableStateOf(PresentationState())

    /** Output that currently owns the panel, or null when there are no outputs. */
    val outputBounds: Rect? get() = state.output

    /** Panel rectangle in root pixels while the OSK should be visible. */
    val panelBounds: Rect? get() = state.panel

    /** Caret as rendered on screen, including the active owner offset. */
    val caret: Rect? get() = state.caret

    /** Owner hosting the edit target: the passed `SlotId` or an [InputMethodOwner]. */
    val activeOwner: Any? get() = state.activeOwner

    /** Vertical offset rendered for the active owner, in pixels. */
    val activeOffsetY: Float get() = state.offsetDy

    fun update(
        outputs: List<Rect>,
        pointer: Offset,
        target: InputTargetToken?,
        nativeOwner: Any?,
        targetBounds: Rect?,
        caret: Rect?,
        panelRequested: Boolean,
        dragging: Boolean,
        density: Float,
    ) {
        if (closed) return
        inputs = PresentationInputs(
            outputs = outputs.filter { it.isFinite && it.width > 0f && it.height > 0f },
            pointer = pointer,
            target = target,
            nativeOwner = nativeOwner,
            targetBounds = targetBounds?.takeIf(::valid),
            caret = caret?.takeIf(::valid),
            panelRequested = panelRequested,
            dragging = dragging,
            density = if (density.isFinite() && density > 0f) density else 1f,
        )
        recompute()
    }

    private fun valid(rect: Rect) = rect.left.isFinite() && rect.top.isFinite() &&
        rect.right.isFinite() && rect.bottom.isFinite() &&
        rect.width >= 0f && rect.height >= 0f

    private fun Rect.containsPoint(point: Offset) =
        point.x >= left && point.x < right && point.y >= top && point.y < bottom

    private fun px(dp: Float, density: Float) = dp * density

    /**
     * Recomputes the whole presentation from the last delivered inputs. Owner
     * callbacks use it instead of polling so focus, placement and animation
     * changes take effect even while the reported caret stays unchanged.
     */
    private fun recompute() {
        val input = inputs ?: return
        val density = input.density
        val owner = resolveOwner(input)
        // A caret sample is only re-based when the reported rect or the owning
        // identity actually changes: it was rendered under the offset the owner
        // last placed. Repeated updates and owner callbacks before the moved
        // caret arrives keep the stored baseline, so a desired-but-not-yet
        // rendered offset is never subtracted twice.
        if (input.caret != sampledCaret || owner != sampledOwner) {
            val rendered = if (owner != null && owner == renderedOwner) renderedDy else 0f
            baselineCaret = input.caret?.translate(0f, -rendered)
            sampledCaret = input.caret
            sampledOwner = owner
        }
        baselineTargetBounds = input.targetBounds?.let { bounds ->
            val rendered = if (owner != null && owner == renderedOwner) renderedDy else 0f
            bounds.translate(0f, -rendered)
        } ?: owner?.let { owners[it]?.bounds }

        // Output ownership follows the caret, then the real target's visible
        // bounds, then the pointer, and finally any valid output. Baselines
        // keep the choice stable while the owner is translated; when the
        // selected output disappears the same order picks a new one.
        val output = selectOutput(input)
        val panel = if (input.panelRequested && output != null) panelRect(output, density) else null

        var dy = 0f
        val caret = baselineCaret
        if (panel != null && caret != null && owner != null && !input.dragging) {
            val overlapsHorizontally = caret.right > panel.left && caret.left < panel.right
            if (overlapsHorizontally) {
                val gap = px(GapDp, density)
                val maxLift = (output!!.bottom - panel.top + gap).coerceAtLeast(panel.height + gap)
                dy = (panel.top - gap - caret.bottom)
                    .coerceAtMost(0f)
                    .coerceAtLeast(-maxLift)
            }
        }
        // What is drawn, hit-tested and reported as the caret on screen now.
        val visibleCaret = baselineCaret?.translate(0f, dy)
        val visibleTargetBounds = baselineTargetBounds?.translate(0f, dy)
        state = PresentationState(
            output = output,
            panel = panel,
            caret = visibleCaret,
            targetBounds = visibleTargetBounds,
            activeOwner = owner,
            offsetDy = dy,
        )
    }

    private fun resolveOwner(input: PresentationInputs): Any? {
        if (input.target == null) return null
        input.nativeOwner?.let { return it.takeIf(owners::containsKey) }
        return owners.entries.firstOrNull { it.value.hasFocus }?.key
    }

    private fun selectOutput(input: PresentationInputs): Rect? {
        val outputs = input.outputs
        if (outputs.isEmpty()) return null
        baselineCaret?.let { caret ->
            outputs.firstOrNull { it.containsPoint(Offset(caret.center.x, caret.center.y)) }
        }?.let { return it }
        baselineTargetBounds?.let { bounds ->
            var selected: Rect? = null
            var largestOverlap = 0f
            for (output in outputs) {
                val width = (minOf(bounds.right, output.right) - maxOf(bounds.left, output.left)).coerceAtLeast(0f)
                val height = (minOf(bounds.bottom, output.bottom) - maxOf(bounds.top, output.top)).coerceAtLeast(0f)
                val overlap = width * height
                if (overlap > largestOverlap) {
                    selected = output
                    largestOverlap = overlap
                }
            }
            selected
        }?.let { return it }
        outputs.firstOrNull { it.containsPoint(input.pointer) }?.let { return it }
        return outputs.first()
    }

    private fun panelRect(output: Rect, density: Float): Rect? {
        val horizontalMargin = if (output.width >= px(PanelMarginMinWidthDp, density)) {
            px(PanelHorizontalMarginDp, density)
        } else 0f
        val bottomMargin = if (output.height >= px(PanelMarginMinHeightDp, density)) {
            px(PanelBottomMarginDp, density)
        } else 0f
        val width = minOf((output.width - 2f * horizontalMargin).coerceAtLeast(0f), px(PanelMaxWidthDp, density))
        val desired = minOf(
            px(PanelMaxHeightDp, density),
            maxOf(px(PanelMinHeightDp, density), output.height * 0.30f),
        )
        val height = desired.coerceAtMost(
            maxOf(0f, output.height - bottomMargin - px(PanelOutputReserveDp, density)),
        )
        if (width <= 0f || height <= 0f) return null
        val left = output.left + (output.width - width) / 2f
        val bottom = output.bottom - bottomMargin
        return Rect(left, bottom - height, left + width, bottom)
    }

    /**
     * Bounds for the desktop candidate popup of [size] pixels, kept inside the
     * owning output with an [GapDp] margin, below the caret unless it no longer
     * fits and then above it. Falls back to the real target's visible bounds
     * when the client reports no valid caret.
     */
    fun candidateBounds(size: IntSize): Rect? =
        (state.caret ?: state.targetBounds)?.let { popupBounds(it, size) }

    fun popupBounds(anchor: Rect, size: IntSize): Rect? {
        val input = inputs ?: return null
        val output = state.output ?: return null
        if (size.width <= 0 || size.height <= 0) return null
        val gap = px(GapDp, input.density)
        val width = size.width.toFloat()
        val height = size.height.toFloat()
        val left = anchor.left.coerceIn(
            output.left + gap,
            (output.right - gap - width).coerceAtLeast(output.left + gap),
        )
        var top = anchor.bottom + gap
        if (top + height > output.bottom - gap) top = anchor.top - gap - height
        if (top < output.top + gap || top + height > output.bottom - gap) {
            top = top.coerceIn(
                output.top + gap,
                (output.bottom - gap - height).coerceAtLeast(output.top + gap),
            )
        }
        return Rect(left, top, left + width, top + height)
    }

    // --- Owner registration; driven only by the imePresentation node. ---

    private fun ownersChanged() {
        if (!closed) recompute()
    }

    internal fun ownerBoundsChanged(id: Any, bounds: Rect?) {
        val entry = owners[id] ?: return
        val normalized = bounds?.takeIf { valid(it) && it.width > 0f && it.height > 0f }
        if (entry.bounds == normalized) return
        entry.bounds = normalized
        ownersChanged()
    }

    internal fun ownerFocusChanged(id: Any, hasFocus: Boolean) {
        val entry = owners[id] ?: return
        if (entry.hasFocus == hasFocus) return
        entry.hasFocus = hasFocus
        ownersChanged()
    }

    internal fun ownerAttached(id: Any) {
        if (!closed && id !in owners) owners[id] = OwnerEntry(bounds = null, hasFocus = false)
    }

    internal fun ownerDetached(id: Any) {
        if (owners.remove(id) != null) {
            if (renderedOwner == id) {
                renderedOwner = null
                renderedDy = 0f
            }
            ownersChanged()
        }
    }

    /**
     * The root-space dy the owner node actually rendered. Reported every
     * placement so a caret sample is only ever corrected by a transform that
     * was on screen when the client produced it.
     */
    internal fun ownerPlaced(id: Any, rootDy: Float) {
        if (rootDy != 0f) {
            renderedOwner = id
            renderedDy = rootDy
        } else if (renderedOwner == id) {
            renderedOwner = null
            renderedDy = 0f
        }
    }

    /** Dy the registered owner must place, or 0 when it does not own the target. */
    internal fun offsetY(id: Any): Float = if (state.activeOwner == id) state.offsetDy else 0f

    override fun close() {
        if (closed) return
        closed = true
        owners.clear()
        inputs = null
        baselineCaret = null
        baselineTargetBounds = null
        sampledCaret = null
        sampledOwner = null
        renderedOwner = null
        renderedDy = 0f
        state = PresentationState()
    }
}

/**
 * Registers this surface as an [ownerId] host for editable targets and applies
 * the avoidance translation while that owner is active. The node observes the
 * first focus target below it (or descendant targets directly), so it must sit
 * outside `focusTarget`/`focusGroup`/`focusable` in the chain; it never adds a
 * focus target itself and cannot take, keep or redirect keyboard focus.
 */
@Composable
internal fun Modifier.imePresentation(ownerId: Any): Modifier {
    val presentation = LocalShellInputMethod.current.presentation
    return this then ImePresentationElement(ownerId, presentation)
}

internal fun Modifier.imePresentation(
    presentation: InputMethodPresentation,
    ownerId: Any,
): Modifier = this then ImePresentationElement(ownerId, presentation)

private data class ImePresentationElement(
    val ownerId: Any,
    val presentation: InputMethodPresentation,
) : ModifierNodeElement<ImePresentationNode>() {
    override fun create() = ImePresentationNode(ownerId, presentation)

    override fun update(node: ImePresentationNode) {
        if (node.ownerId != ownerId || node.presentation !== presentation) {
            node.detachOwner()
            node.ownerId = ownerId
            node.presentation = presentation
            node.attachOwner()
        }
    }
}

/**
 * One node per owner: reports the outer (baseline) coordinates and aggregated
 * focus, and places children by the current avoidance dy. Position callbacks
 * read this node's own coordinates, which `placeable.place` never moves, so a
 * translated surface keeps reporting its untransformed baseline.
 */
private class ImePresentationNode(
    var ownerId: Any,
    var presentation: InputMethodPresentation,
) : Modifier.Node(), LayoutModifierNode, GlobalPositionAwareModifierNode, FocusEventModifierNode {

    override fun onAttach() = attachOwner()

    fun attachOwner() {
        if (isAttached) presentation.ownerAttached(ownerId)
    }

    override fun onDetach() = detachOwner()

    fun detachOwner() {
        presentation.ownerDetached(ownerId)
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        presentation.ownerBoundsChanged(ownerId, coordinates.boundsInRoot())
    }

    override fun onFocusEvent(focusState: FocusState) {
        presentation.ownerFocusChanged(ownerId, focusState.hasFocus)
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            // Reading offsetY subscribes this placement to the presentation
            // snapshot, so offset changes re-place without a new measurement.
            val rootDy = presentation.offsetY(ownerId)
            // Placement offsets compose with ancestor layer transforms: inside
            // a scaled appearance layer, only localDy*scaleY reaches root. The
            // node's own coordinates carry exactly the ancestors' transform, so
            // divide by it to land the desired root-space displacement.
            val scaleY = coordinates?.let { coords ->
                coords.localToRoot(Offset(0f, 1f)).y - coords.localToRoot(Offset.Zero).y
            }?.takeIf { it.isFinite() && it != 0f } ?: 1f
            val localDy = (rootDy / scaleY).roundToInt()
            if (localDy == 0) placeable.place(0, 0) else placeable.place(0, localDy)
            presentation.ownerPlaced(ownerId, localDy * scaleY)
        }
    }
}

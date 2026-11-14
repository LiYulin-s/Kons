package uk.yurin.kons.window

import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.UnplacedAwareModifierNode
import androidx.compose.ui.unit.IntSize

/**
 * Effects boundary between the Compose placement node and the native window.
 *
 * [NativeWindow] implements this against the compositor runtime; tests supply
 * an in-memory sink because a [NativeWindow] requires a live wlroots toplevel.
 * The sink never grants placement: it only forwards sizes while the node holds
 * a current, positive, layout-confirmed presentation.
 */
internal interface WindowPlacementSink {
    /** Presentation currently attached to the window, if any. */
    val presentation: WindowPresentation?

    /** Records one measured size and queues its configure on this owner thread. */
    fun updatePresentation(
        presentation: WindowPresentation,
        size: IntSize,
        configuration: WindowConfiguration,
    )

    /** Clears placement, the pending configure and window input focus. */
    fun unplacePresentation(presentation: WindowPresentation)
}

/** Composed per presentation; the WM captures it when it creates the window slot. */
@Composable
internal fun windowInputModifier(
    window: NativeWindow,
    state: WindowState,
    onRequest: WindowRequestHandler?,
): Modifier {
    val runtime = window.runtime
    val focusRequester = remember(window) { FocusRequester() }
    val focusRecord = remember(window) { FocusRecord() }
    val presentation = remember(window) {
        WindowPresentation { suppressNativeSync ->
            runtime.requestComposeFocus(focusRequester, suppressNativeSync)
        }
    }
    DisposableEffect(window, presentation) {
        runtime.attachPresentation(window, presentation)
        onDispose { runtime.detachPresentation(window, presentation) }
    }
    SideEffect {
        val configurationChanged = presentation.configuration != state.configuration
        val samplingChanged = presentation.sampling != state.sampling
        presentation.handler = onRequest
        presentation.configuration = state.configuration
        presentation.sampling = state.sampling
        if (configurationChanged && window.isAlive && window.isMapped &&
            presentation.isPlaced && presentation.size.width > 0 && presentation.size.height > 0
        ) {
            window.updatePresentation(presentation, presentation.size, state.configuration)
        }
        if (samplingChanged) runtime.invalidate()
    }
    LaunchedEffect(window.isFocused, presentation) {
        if (window.isFocused && window.isMapped && presentation.isPlaced) {
            runtime.requestComposeFocus(focusRequester, false)
        }
    }
    return Modifier
        .windowPlacement(presentation, window)
        .focusRequester(focusRequester)
        .onFocusChanged { focus ->
            val hadFocus = focusRecord.hadFocus
            focusRecord.hadFocus = focus.hasFocus
            // Placement grants compositor focus; an inactive/unplaced window
            // must never pull native keyboard focus away from the active one.
            if (!window.isAlive || runtime.inPointerFocusTransition) return@onFocusChanged
            if (!window.isMapped || !presentation.isPlaced) return@onFocusChanged
            if (focus.isFocused && !window.isFocused) {
                runtime.input.focusWindow(window)
            } else if (!focus.hasFocus && hadFocus && window.isFocused) {
                runtime.input.focusWindow(null)
            }
        }
        .onKeyEvent { runtime.input.claimKeyboard(window, it) }
        .focusable()
        .pointerInput(window) {
            interceptOutOfBoundsChildEvents = true
            awaitPointerEventScope {
                while (true) {
                    // Shared siblings are flattened front-to-back; Final preserves that order
                    // after Compose controls have had their Initial/Main chance to consume.
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    for (change in event.changes) {
                        if (runtime.input.claimPointer(
                            window, change.position, change.id.value, change.isConsumed,
                            newlyPressed = change.pressed && !change.previousPressed,
                        )) change.consume()
                    }
                }
            }
        }
}

private class WindowPlacementElement(
    private val presentation: WindowPresentation,
    private val sink: WindowPlacementSink,
) : ModifierNodeElement<WindowPlacementNode>() {
    override fun create(): WindowPlacementNode = WindowPlacementNode(presentation, sink)

    override fun update(node: WindowPlacementNode) = node.configure(presentation, sink)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WindowPlacementElement) return false
        return presentation === other.presentation && sink === other.sink
    }

    override fun hashCode(): Int =
        31 * System.identityHashCode(presentation) + System.identityHashCode(sink)
}

private fun Modifier.windowPlacement(
    presentation: WindowPresentation,
    sink: WindowPlacementSink,
): Modifier = then(WindowPlacementElement(presentation, sink))

/**
 * Tracks one window's real Compose placement.
 *
 * [onPlaced] is the only placement grant, and only when both axes are
 * positive. [onGloballyPositioned] publishes coordinates/size and queues the
 * configure, but it is not a grant: it ignores callbacks until placement is
 * established and drops late callbacks from a replaced presentation.
 * [onUnplaced] and [onDetach] clear coordinates, the pending configure and
 * native focus. [configure] first unplaces the previous current presentation
 * before swapping references, so an element update cannot leave an old window
 * published.
 */
internal class WindowPlacementNode(
    private var presentation: WindowPresentation,
    private var sink: WindowPlacementSink,
) : Modifier.Node(),
    LayoutAwareModifierNode,
    GlobalPositionAwareModifierNode,
    UnplacedAwareModifierNode {

    internal fun configure(presentation: WindowPresentation, sink: WindowPlacementSink) {
        if (this.presentation === presentation && this.sink === sink) return
        // The old references may still be the attached/placed instance; clear
        // it first. If a newer presentation already replaced it, the sink
        // identity guard in unplace() leaves that newer instance untouched.
        unplace()
        this.presentation = presentation
        this.sink = sink
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        if (!isAttached) return
        if (sink.presentation !== presentation) return
        val size = coordinates.size
        if (size.width <= 0 || size.height <= 0) {
            unplace()
            return
        }
        // Placement is granted here only; coordinates, size and the
        // configure boundary are published by onGloballyPositioned.
        presentation.isPlaced = true
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!isAttached) return
        if (!presentation.isPlaced) return
        if (sink.presentation !== presentation) return
        val size = coordinates.size
        if (size.width <= 0 || size.height <= 0) {
            unplace()
            return
        }
        presentation.coordinates = coordinates
        presentation.size = size
        sink.updatePresentation(presentation, size, presentation.configuration)
    }

    override fun onUnplaced() {
        unplace()
    }

    override fun onDetach() {
        unplace()
        super.onDetach()
    }

    private fun unplace() {
        if (sink.presentation !== presentation) return
        sink.unplacePresentation(presentation)
    }
}

private class FocusRecord {
    var hadFocus = false
}

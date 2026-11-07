package uk.yurin.kons.shell

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CancellationException

/**
 * Press-drag-click on one target without restarting the pointer handler.
 *
 * A press fires [onPress] immediately; movement beyond touch slop turns the
 * gesture into a drag; releasing without a drag emits [onClick]. Every callback
 * is wrapped in `rememberUpdatedState`, so capture-heavy handlers cannot go
 * stale while [pointerInput] stays keyed on `Unit`.
 */
@Composable
internal fun Modifier.onPressDragOrClick(
    onPress: (Offset) -> Unit = {},
    onDragStart: (Offset) -> Unit = {},
    onDrag: (position: Offset, delta: Offset) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
    onDragCancel: () -> Unit = {},
    onClick: () -> Unit,
): Modifier {
    val press = rememberUpdatedState(onPress)
    val dragStart = rememberUpdatedState(onDragStart)
    val drag = rememberUpdatedState(onDrag)
    val dragEnd = rememberUpdatedState(onDragEnd)
    val dragCancel = rememberUpdatedState(onDragCancel)
    val click = rememberUpdatedState(onClick)
    val coordinates = remember { GestureCoordinates() }
    return this.onGloballyPositioned { coordinates.value = it }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val startRoot = coordinates.toRoot(down.position) ?: return@awaitEachGesture
            var previousRoot = startRoot
            press.value(down.position)
            var dragging = false
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null) {
                        if (dragging) dragCancel.value()
                        break
                    }
                    // Compose represents pointer cancellation as a consumed up.
                    if (!change.pressed && change.isConsumed) {
                        if (dragging) dragCancel.value()
                        break
                    }
                    val root = coordinates.toRoot(change.position)
                    if (root == null) {
                        if (dragging) dragCancel.value()
                        break
                    }
                    if (!change.pressed) {
                        change.consume()
                        if (dragging) {
                            val delta = root - previousRoot
                            if (delta != Offset.Zero) drag.value(change.position, delta)
                            dragEnd.value()
                        } else click.value()
                        break
                    }
                    if (!dragging && (root - startRoot).getDistance() > viewConfiguration.touchSlop) {
                        dragging = true
                        previousRoot = root
                        dragStart.value(change.position)
                    } else if (dragging) {
                        val delta = root - previousRoot
                        previousRoot = root
                        if (delta != Offset.Zero) drag.value(change.position, delta)
                    }
                    if (dragging) change.consume()
                }
            } catch (cancelled: CancellationException) {
                if (dragging) dragCancel.value()
                throw cancelled
            }
        }
    }
}

private class GestureCoordinates {
    var value: LayoutCoordinates? = null

    // Compose's window is the scene/root, not the moving WM window.
    fun toRoot(local: Offset): Offset? =
        value?.takeIf { it.isAttached }?.localToWindow(local)
}

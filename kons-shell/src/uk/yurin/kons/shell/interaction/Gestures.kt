package uk.yurin.kons.shell.interaction

import androidx.compose.foundation.Indication
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.CancellationException
import uk.yurin.kons.window.DragPhase

/**
 * One step of a slot drag from its handle: [delta] since the last step in
 * scene pixels and the pointer position in root coordinates.
 */
internal typealias SlotHandleDrag = (phase: DragPhase, delta: Offset, rootPosition: Offset) -> Unit

/** Adapts each content's own drag target to the host's shared slot gesture. */
@Composable
internal fun Modifier.slotDragHandle(
    onFocus: () -> Unit,
    onMove: SlotHandleDrag,
    onClickLabel: String? = null,
    onClick: (() -> Unit)? = null,
): Modifier {
    val area = remember { CoordinatesHolder() }
    fun root(position: Offset) =
        area.coordinates?.takeIf { it.isAttached }?.localToRoot(position) ?: Offset.Unspecified
    return this
        .onGloballyPositioned { area.coordinates = it }
        .onPressDragOrClick(
            onClickLabel = onClickLabel,
            onPress = { onFocus() },
            onDragStart = { position -> onMove(DragPhase.Start, Offset.Zero, root(position)) },
            onDrag = { position, delta -> onMove(DragPhase.Update, delta, root(position)) },
            onDragEnd = { onMove(DragPhase.End, Offset.Zero, Offset.Unspecified) },
            onDragCancel = { onMove(DragPhase.Cancel, Offset.Zero, Offset.Unspecified) },
            onClick = onClick,
        )
}

private class CoordinatesHolder {
    var coordinates: LayoutCoordinates? = null
}

/**
 * Press-drag-click on one target without restarting the pointer handler.
 *
 * A press fires [onPress] immediately; movement beyond touch slop turns the
 * gesture into a drag; releasing without a drag emits [onClick]. Every callback
 * is wrapped in `rememberUpdatedState`, so capture-heavy handlers cannot go
 * stale while [pointerInput] stays keyed on `Unit`.
 *
 * A non-null [onClick] also makes the target one accessible button: a focus
 * target with merged semantics and Enter/Space activation. A null [onClick]
 * marks a drag-only surface and adds no activation semantics.
 */
@Composable
internal fun Modifier.onPressDragOrClick(
    enabled: Boolean = true,
    onClickLabel: String? = null,
    interactionSource: MutableInteractionSource? = null,
    indication: Indication? = null,
    focusable: Boolean = true,
    onPress: (Offset) -> Unit = {},
    onDragStart: (Offset) -> Unit = {},
    onDrag: (position: Offset, delta: Offset) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
    onDragCancel: () -> Unit = {},
    onClick: (() -> Unit)? = null,
): Modifier {
    val latestEnabled by rememberUpdatedState(enabled)
    val latestFocusable by rememberUpdatedState(focusable)
    val latestInteractionSource by rememberUpdatedState(interactionSource)
    val press = rememberUpdatedState(onPress)
    val dragStart = rememberUpdatedState(onDragStart)
    val drag = rememberUpdatedState(onDrag)
    val dragEnd = rememberUpdatedState(onDragEnd)
    val dragCancel = rememberUpdatedState(onDragCancel)
    val click = rememberUpdatedState(onClick)
    val coordinates = remember { GestureCoordinates() }
    val activePress = remember { ActivePressHolder() }
    var selfFocused by remember { mutableStateOf(false) }
    var pressedKey by remember { mutableStateOf<Key?>(null) }

    DisposableEffect(interactionSource) {
        onDispose { activePress.cancel(interactionSource) }
    }
    LaunchedEffect(enabled, interactionSource) {
        if (!enabled) activePress.cancel(interactionSource)
    }

    val activation = if (onClick != null) {
        Modifier
            .then(
                if (interactionSource != null) {
                    Modifier.hoverable(interactionSource, enabled = enabled)
                } else {
                    Modifier
                },
            )
            .then(
                if (interactionSource != null && indication != null) {
                    Modifier.indication(interactionSource, indication)
                } else {
                    Modifier
                },
            )
            .onFocusChanged { selfFocused = it.isFocused }
            .then(
                if (focusable) {
                    Modifier
                        .focusProperties { canFocus = latestEnabled && latestFocusable }
                        .focusable(enabled = true, interactionSource = interactionSource)
                } else {
                    Modifier
                },
            )
            .onKeyEvent { event ->
                if (!latestFocusable || !latestEnabled || !selfFocused) return@onKeyEvent false
                val key = event.key
                if (key != Key.Enter && key != Key.NumPadEnter && key != Key.Spacebar) {
                    return@onKeyEvent false
                }
                when (event.type) {
                    KeyEventType.KeyDown -> {
                        if (pressedKey == null) pressedKey = key
                        true
                    }
                    KeyEventType.KeyUp -> {
                        val pressed = pressedKey
                        pressedKey = null
                        if (pressed == key) {
                            click.value?.invoke()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick(label = onClickLabel) {
                    if (!latestEnabled) return@onClick false
                    click.value?.invoke()
                    true
                }
            }
    } else {
        Modifier
    }

    return this
        .onGloballyPositioned { coordinates.value = it }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!latestEnabled) return@awaitEachGesture
                val startRoot = coordinates.toRoot(down.position) ?: return@awaitEachGesture
                var previousRoot = startRoot
                activePress.start(latestInteractionSource, down.position)
                press.value(down.position)
                var dragging = false
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null) {
                            activePress.cancel(latestInteractionSource)
                            if (dragging) dragCancel.value()
                            break
                        }
                        // Compose represents pointer cancellation as a consumed up.
                        if (!change.pressed && change.isConsumed) {
                            activePress.cancel(latestInteractionSource)
                            if (dragging) dragCancel.value()
                            break
                        }
                        val root = coordinates.toRoot(change.position)
                        if (root == null) {
                            activePress.cancel(latestInteractionSource)
                            if (dragging) dragCancel.value()
                            break
                        }
                        if (!change.pressed) {
                            change.consume()
                            if (dragging) {
                                val delta = root - previousRoot
                                if (delta != Offset.Zero) drag.value(change.position, delta)
                                dragEnd.value()
                            } else {
                                activePress.release(latestInteractionSource)
                                if (latestEnabled && click.value != null) {
                                    click.value?.invoke()
                                }
                            }
                            break
                        }
                        if (!dragging && (root - startRoot).getDistance() > viewConfiguration.touchSlop) {
                            dragging = true
                            activePress.cancel(latestInteractionSource)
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
                    activePress.cancel(latestInteractionSource)
                    if (dragging) dragCancel.value()
                    throw cancelled
                }
            }
        }
        .then(activation)
}

/**
 * Removes a subtree from input while it is disabled, without unmounting it.
 *
 * Matches the animated controls in the shell: focus cannot enter or stay, key
 * and pointer input are consumed, and the semantics tree hides the actions.
 * [preservePointerInput] exists for surfaces that must finish an in-flight
 * drag while the panel moves out of view; it still hides focus and semantics.
 */
@Composable
internal fun Modifier.shellInputGate(
    enabled: Boolean,
    preservePointerInput: Boolean = false,
): Modifier {
    val latestEnabled by rememberUpdatedState(enabled)
    val latestPreservePointerInput by rememberUpdatedState(preservePointerInput)
    val focusManager = LocalFocusManager.current
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) {
        if (!enabled && hasFocus) focusManager.clearFocus(force = true)
    }
    return this
        .onFocusChanged { hasFocus = it.hasFocus }
        .focusProperties {
            onEnter = { if (!latestEnabled) cancelFocusChange() }
        }
        .focusGroup()
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (!latestEnabled && !latestPreservePointerInput) {
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        }
        .onPreviewKeyEvent { !latestEnabled }
        .then(if (enabled) Modifier else Modifier.clearAndSetSemantics {})
}

private class GestureCoordinates {
    var value: LayoutCoordinates? = null

    // Compose's window is the scene/root, not the moving WM window.
    fun toRoot(local: Offset): Offset? =
        value?.takeIf { it.isAttached }?.localToWindow(local)
}

private class ActivePressHolder {
    var current: PressInteraction.Press? = null

    fun start(source: MutableInteractionSource?, position: Offset) {
        cancel(source)
        if (source == null) return
        val press = PressInteraction.Press(position)
        current = press
        source.tryEmit(press)
    }

    fun release(source: MutableInteractionSource?) {
        val press = current ?: return
        current = null
        source?.tryEmit(PressInteraction.Release(press))
    }

    fun cancel(source: MutableInteractionSource?) {
        val press = current ?: return
        current = null
        source?.tryEmit(PressInteraction.Cancel(press))
    }
}

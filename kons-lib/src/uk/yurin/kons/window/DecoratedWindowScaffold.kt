package uk.yurin.kons.window

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import uk.yurin.wlroots.ToplevelResizeEdge

private val TitleBarHeight = 32.dp
private val ResizeGutter = 6.dp

private enum class ScaffoldSlot { TopBar, Body, Chrome }

/**
 * A pure-UI, Material-Scaffold-style container for one window.
 *
 * This composable knows nothing about native windows, ids, registry state or
 * decoration negotiation; the caller decides whether to use it at all and
 * supplies the title bar and request callback. It measures [topBar] above the
 * body and reports the reserved padding through [content]:
 *
 * - top: the measured top bar height plus the 6dp gutter,
 * - sides and bottom: the 6dp gutter.
 *
 * The body is measured against the full container, not against the padded
 * bounds. The caller applies the provided [PaddingValues] to its own window
 * presentation, exactly like a Material Scaffold body applies its insets.
 *
 * There is deliberately no implicit Surface and no clip: client popups and
 * subsurfaces may draw outside the padding rectangle. The root still shares
 * pointer hit-testing with siblings so client input-region holes can pass
 * through to lower windows or host controls, and the 6dp gutter is drawn as a
 * 1dp border.
 *
 * When [onRequest] is present, dragging the top bar emits [WindowRequest.Move]
 * and dragging the gutter emits [WindowRequest.Resize], both in desktop
 * logical (scene) coordinates. Without a handler the chrome only blocks
 * pointer input so lower windows cannot be clicked through the chrome.
 */
@Composable
fun DecoratedWindowScaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit = {},
    onRequest: WindowRequestHandler? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val borderColor = MaterialTheme.colorScheme.outline
    SubcomposeLayout(
        modifier = modifier
            .sharePointerInputWithSiblings()
            .drawWithContent {
                drawContent()
                drawResizeBorder(borderColor)
            },
    ) { constraints ->
        val gutter = ResizeGutter.roundToPx()
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val boundedWidth = width != Constraints.Infinity
        val innerWidth = if (boundedWidth) {
            (width - 2 * gutter).coerceAtLeast(0)
        } else {
            width
        }

        val topBarConstraints = if (boundedWidth) {
            Constraints(
                minWidth = innerWidth,
                maxWidth = innerWidth,
                minHeight = 0,
                maxHeight = height,
            )
        } else {
            Constraints(minWidth = 0, maxWidth = width, minHeight = 0, maxHeight = height)
        }
        val topBarPlaceables = subcompose(ScaffoldSlot.TopBar) {
            TopBarDragSurface(handler = onRequest) { topBar() }
        }.map { it.measure(topBarConstraints) }
        val topBarHeight = topBarPlaceables.maxOfOrNull { it.height } ?: 0

        val contentPadding = PaddingValues(
            start = ResizeGutter,
            top = (topBarHeight + gutter).toDp(),
            end = ResizeGutter,
            bottom = ResizeGutter,
        )
        val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val bodyPlaceables = subcompose(ScaffoldSlot.Body) {
            content(contentPadding)
        }.map { it.measure(looseConstraints) }

        // The gutter is chrome: it either resizes (handler present) or simply
        // occludes pointer input intended for windows below.
        val chromePlaceables = subcompose(ScaffoldSlot.Chrome) {
            Box(Modifier.fillMaxSize()) {
                if (onRequest != null) {
                    ResizeHandles(onRequest)
                } else {
                    GutterBlockers()
                }
            }
        }.map { it.measure(looseConstraints) }

        layout(width, height) {
            topBarPlaceables.forEach { it.place(gutter, gutter) }
            bodyPlaceables.forEach { it.place(0, 0) }
            chromePlaceables.forEach { it.place(0, 0) }
        }
    }
}

/**
 * Default server-side title bar: title, an optional maximize button and a
 * close button. Pure UI: the callbacks are supplied by the caller, which owns
 * the native close/configuration protocol decisions.
 */
@Composable
fun WindowTitleBar(
    title: String,
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
    onMaximize: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(TitleBarHeight)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier
                .weight(1f)
                .padding(start = 10.dp, end = 4.dp),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onMaximize != null) {
            // The button only emits the caller's intent; it never changes
            // window state or layout itself.
            TitleBarButton(label = "Maximize window", symbol = "□", onClick = onMaximize)
        }
        TitleBarButton(label = "Close window", symbol = "✕", onClick = onClose)
    }
}

@Composable
private fun TitleBarButton(
    label: String,
    symbol: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(TitleBarHeight)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = symbol, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * Makes the whole top bar draggable while keeping its own controls clickable:
 * title-bar buttons are children of this surface, so they receive Main-pass
 * presses first. The outer blocker consumes hover/scroll/rejected presses so
 * they do not reach windows below the chrome.
 */
@Composable
private fun TopBarDragSurface(
    handler: WindowRequestHandler?,
    content: @Composable () -> Unit,
) {
    if (handler == null) {
        Box(modifier = Modifier.fillMaxWidth().blockPointerInput()) { content() }
        return
    }
    val latestHandler = rememberUpdatedState(handler)
    val coordinates = remember { PointerCoordinates() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            // Outer block is dispatched after the inner drag node in the Main
            // pass, so a drag still starts, while hover/scroll/rejected presses
            // are consumed by the chrome instead of reaching a lower window.
            .blockPointerInput()
            .onGloballyPositioned { coordinates.value = it }
            .pointerInput(Unit) {
                awaitEachGesture {
                    dragSequence(
                        latestHandler = { latestHandler.value },
                        makeRequest = { phase, delta -> WindowRequest.Move(phase, delta) },
                        coordinates = coordinates,
                    )
                }
            },
    ) {
        content()
    }
}

@Composable
private fun BoxScope.GutterBlockers() {
    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(ResizeGutter).blockPointerInput())
    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(ResizeGutter).blockPointerInput())
    Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(ResizeGutter).blockPointerInput())
    Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(ResizeGutter).blockPointerInput())
}

@Composable
private fun BoxScope.ResizeHandles(handler: WindowRequestHandler) {
    // Edges first, corners last: Compose hit-tests later siblings first, so
    // the 6x6 corners take precedence over the two edge strips they overlap.
    ResizeHandle(handler, ToplevelResizeEdge.Top, Modifier.align(Alignment.TopCenter).fillMaxWidth().height(ResizeGutter))
    ResizeHandle(handler, ToplevelResizeEdge.Bottom, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(ResizeGutter))
    ResizeHandle(handler, ToplevelResizeEdge.Left, Modifier.align(Alignment.CenterStart).fillMaxHeight().width(ResizeGutter))
    ResizeHandle(handler, ToplevelResizeEdge.Right, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(ResizeGutter))
    ResizeHandle(handler, ToplevelResizeEdge.TopLeft, Modifier.align(Alignment.TopStart).size(ResizeGutter))
    ResizeHandle(handler, ToplevelResizeEdge.TopRight, Modifier.align(Alignment.TopEnd).size(ResizeGutter))
    ResizeHandle(handler, ToplevelResizeEdge.BottomLeft, Modifier.align(Alignment.BottomStart).size(ResizeGutter))
    ResizeHandle(handler, ToplevelResizeEdge.BottomRight, Modifier.align(Alignment.BottomEnd).size(ResizeGutter))
}

@Composable
private fun ResizeHandle(
    handler: WindowRequestHandler,
    edge: ToplevelResizeEdge,
    modifier: Modifier,
) {
    val latestHandler = rememberUpdatedState(handler)
    val coordinates = remember { PointerCoordinates() }
    Box(
        modifier = modifier
            .onGloballyPositioned { coordinates.value = it }
            .blockPointerInput()
            .pointerInput(edge) {
                awaitEachGesture {
                    dragSequence(
                        latestHandler = { latestHandler.value },
                        makeRequest = { phase, delta -> WindowRequest.Resize(phase, edge, delta) },
                        coordinates = coordinates,
                    )
                }
            },
    )
}

private class PointerCoordinates {
    var value: LayoutCoordinates? = null

    fun toWindow(position: Offset): Offset {
        val coordinates = value
        if (coordinates == null || !coordinates.isAttached) return position
        return coordinates.localToWindow(position)
    }
}

/**
 * Drag sequence shared by move and resize. Start is sent with a zero delta;
 * later updates carry desktop logical deltas derived from window-space pointer
 * positions. End and Cancel carry zero. Only Start's acceptance decides
 * whether the interaction runs; Update/End/Cancel results are ignored.
 */
private suspend fun AwaitPointerEventScope.dragSequence(
    latestHandler: () -> WindowRequestHandler,
    makeRequest: (DragPhase, Offset) -> WindowRequest,
    coordinates: PointerCoordinates,
) {
    val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Main)
    // Capture the pointer's scene position before Start: a handler that
    // starts moving the window must not shift the baseline for the first
    // update delta.
    var previous = coordinates.toWindow(down.position)
    val accepted = latestHandler()(makeRequest(DragPhase.Start, Offset.Zero))
    // Chrome occludes lower windows even when the caller rejects the move:
    // consume the physical sequence, but emit no further requests.
    down.consume()
    try {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null) {
                if (accepted) latestHandler()(makeRequest(DragPhase.Cancel, Offset.Zero))
                return
            }
            val current = coordinates.toWindow(change.position)
            val delta = current - previous
            previous = current
            if (accepted && delta != Offset.Zero) {
                latestHandler()(makeRequest(DragPhase.Update, delta))
            }
            change.consume()
            if (!change.pressed) {
                if (accepted) latestHandler()(makeRequest(DragPhase.End, Offset.Zero))
                return
            }
        }
    } catch (cancelled: CancellationException) {
        if (accepted) latestHandler()(makeRequest(DragPhase.Cancel, Offset.Zero))
        throw cancelled
    }
}

private fun DrawScope.drawResizeBorder(color: Color) {
    val gutter = ResizeGutter.toPx()
    val thickness = 1.dp.toPx()
    val innerLeft = gutter - thickness
    val innerTop = gutter - thickness
    val innerWidth = size.width - 2f * innerLeft
    val innerHeight = size.height - 2f * innerTop
    if (innerWidth <= 0f || innerHeight <= 0f) return
    drawRect(color, Offset(innerLeft, innerTop), Size(innerWidth, thickness))
    drawRect(color, Offset(innerLeft, innerTop + innerHeight - thickness), Size(innerWidth, thickness))
    drawRect(color, Offset(innerLeft, innerTop), Size(thickness, innerHeight))
    drawRect(color, Offset(innerLeft + innerWidth - thickness, innerTop), Size(thickness, innerHeight))
}

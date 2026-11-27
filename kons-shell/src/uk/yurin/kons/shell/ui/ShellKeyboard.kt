package uk.yurin.kons.shell.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusGroup
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Draws a Material 3 Expressive focus state layer (12% content overlay) and a 2dp secondary
 * outline clipped to [shape] on custom focusables such as drag-or-click surfaces or plain containers.
 */
@Composable
internal fun Modifier.shellFocusHighlight(
    shape: Shape = MaterialTheme.shapes.medium,
    includeDescendants: Boolean = false,
): Modifier {
    var focused by remember { mutableStateOf(false) }
    val stateColor = LocalContentColor.current.copy(alpha = 0.12f)
    val ringColor = MaterialTheme.colorScheme.secondary
    return this
        .onFocusChanged { state ->
            focused = if (includeDescendants) state.hasFocus else state.isFocused
        }
        .drawWithContent {
            drawContent()
            if (focused) {
                val outline = shape.createOutline(size, layoutDirection, this)
                drawOutline(outline = outline, color = stateColor)
                drawOutline(
                    outline = outline,
                    color = ringColor,
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
        }
}

/**
 * Traps Tab/Shift+Tab focus traversal inside an active overlay surface (drawer, modal, popover)
 * without preventing internal child traversal.
 */
@Composable
internal fun Modifier.shellFocusTrap(enabled: Boolean = true): Modifier {
    val latestEnabled by rememberUpdatedState(enabled)
    return this
        .focusProperties {
            onExit = {
                if (latestEnabled) cancelFocusChange()
            }
        }
        .focusGroup()
}

/**
 * Enables keyboard scrolling (`PageUp`, `PageDown`, `Home`, `End`, and optionally `Up`/`Down`)
 * on any vertically scrollable container.
 */
internal fun Modifier.keyboardScrollable(
    scrollState: ScrollState,
    scope: CoroutineScope,
    arrowStepPx: Float = 96f,
    pageFraction: Float = 0.85f,
    handleArrows: Boolean = false,
): Modifier = onKeyEvent { event ->
    if (event.type != KeyEventType.KeyDown || scrollState.maxValue <= 0) return@onKeyEvent false
    val pageStep = (scrollState.viewportSize * pageFraction).coerceAtLeast(160f)
    val target = when (event.key) {
        Key.PageDown -> (scrollState.value + pageStep.toInt()).coerceAtMost(scrollState.maxValue)
        Key.PageUp -> (scrollState.value - pageStep.toInt()).coerceAtLeast(0)
        Key.MoveHome -> 0
        Key.MoveEnd -> scrollState.maxValue
        Key.DirectionDown -> if (handleArrows) {
            (scrollState.value + arrowStepPx.toInt()).coerceAtMost(scrollState.maxValue)
        } else {
            return@onKeyEvent false
        }
        Key.DirectionUp -> if (handleArrows) {
            (scrollState.value - arrowStepPx.toInt()).coerceAtLeast(0)
        } else {
            return@onKeyEvent false
        }
        else -> return@onKeyEvent false
    }
    scope.launch { scrollState.animateScrollTo(target) }
    true
}

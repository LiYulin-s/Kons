// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.osk

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.floor
import kotlin.math.roundToInt
import uk.yurin.kons.inputmethod.keyboard.KeyAction
import uk.yurin.kons.inputmethod.keyboard.KeyActionSource
import uk.yurin.kons.inputmethod.keyboard.KeyDef
import uk.yurin.kons.inputmethod.ui.ImeGesture
import uk.yurin.kons.inputmethod.ui.ImeIcon
import uk.yurin.kons.inputmethod.ui.ImePopupShape
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.imeBlockPassthrough
import uk.yurin.kons.inputmethod.ui.imeHitRegion
import uk.yurin.kons.inputmethod.ui.imeIcon
import uk.yurin.kons.inputmethod.ui.imeNoFocus

internal sealed interface OskPopup {
    val anchor: Rect
    var bounds: Rect?

    /** Preview bubble shown while the key is held; highlights when swipe-down alt activates. */
    class Preview(override val anchor: Rect, text: String, altActive: Boolean = false) : OskPopup {
        var text by mutableStateOf(text)
        var altActive by mutableStateOf(altActive)
        override var bounds: Rect? by mutableStateOf(null)
    }

    /** Long-press alternate-character strip; [focused] follows the held finger. */
    class Keyboard(
        override val anchor: Rect,
        val values: List<String>,
        val labels: List<String>,
        val cols: Int,
        val rows: Int,
        focused: Int,
        val origin: ImeGesture?,
    ) : OskPopup {
        var focused by mutableIntStateOf(focused)
        var selectionDispatched = false
        override var bounds: Rect? by mutableStateOf(null)
    }

    /** Long-press menu; [focused] follows the held finger, release triggers it. */
    class Menu(
        override val anchor: Rect,
        val items: List<KeyDef.Popup.Menu.Item>,
        focused: Int,
        val origin: ImeGesture?,
    ) : OskPopup {
        var focused by mutableIntStateOf(focused)
        var selectionDispatched = false
        override var bounds: Rect? by mutableStateOf(null)
    }
}

@Composable
internal fun PopupPreview(controller: ImeUiController, popup: OskPopup.Preview, output: Rect) {
    val density = LocalDensity.current
    val minWidthPx = with(density) { 48.dp.toPx() }
    val width = maxOf(popup.anchor.width, minWidthPx).coerceAtMost(output.width)
    val height = with(density) { 54.dp.toPx() }.coerceAtMost(output.height)
    val gap = with(density) { 6.dp.toPx() }
    val left = (popup.anchor.center.x - width / 2f)
        .coerceIn(output.left, output.right - width)
    val top = (popup.anchor.top - height - gap)
        .coerceIn(output.top, output.bottom - height)
    val region = remember { Any() }
    Surface(
        color = if (popup.altActive) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        modifier = Modifier
            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .requiredSize(with(density) { width.toDp() }, with(density) { height.toDp() })
            .imeHitRegion(controller, region)
            .testTag(ImeTags.PopupPreview)
            .imeBlockPassthrough()
            .imeNoFocus(),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                popup.text,
                fontSize = 26.sp,
                fontWeight = FontWeight.Medium,
                color = if (popup.altActive) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
internal fun PopupKeyboard(
    controller: ImeUiController,
    popup: OskPopup.Keyboard,
    output: Rect,
    onAction: (KeyAction, KeyActionSource, ImeGesture?) -> Unit,
) {
    val density = LocalDensity.current
    val cellW = with(density) { 40.dp.toPx() }
    val cellH = with(density) { 46.dp.toPx() }
    val count = popup.values.size
    val width = (popup.cols * cellW).coerceAtMost(output.width)
    val height = (popup.rows * cellH).coerceAtMost(output.height)
    val left = (popup.anchor.center.x - width / 2f)
        .coerceIn(output.left, output.right - width)
    val top = (popup.anchor.top - height - with(density) { 6.dp.toPx() })
        .coerceIn(output.top, output.bottom - height)
    val region = remember { Any() }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = ImePopupShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        modifier = Modifier
            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .requiredSize(with(density) { width.toDp() }, with(density) { height.toDp() })
            .onGloballyPositioned { popup.bounds = it.boundsInRoot() }
            .imeHitRegion(controller, region)
            .testTag(ImeTags.Popup)
            .imeBlockPassthrough()
            .imeNoFocus(),
    ) {
        Column(Modifier.fillMaxSize().padding(3.dp)) {
            for (row in 0 until popup.rows) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    for (col in 0 until popup.cols) {
                        val index = row * popup.cols + col
                        if (index >= count) {
                            Spacer(Modifier.weight(1f))
                            continue
                        }
                        val focused = index == popup.focused
                        Box(
                            Modifier
                                .weight(1f)
                                .testTag(ImeTags.popupItem(index))
                                .fillMaxHeight()
                                .background(
                                    if (focused) MaterialTheme.colorScheme.secondaryContainer
                                    else Color.Transparent,
                                    RoundedCornerShape(8.dp),
                                )
                                .imeNoFocus()
                                .pointerInput(index) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = true)
                                        val gesture = popup.origin
                                        popup.focused = index
                                        var trigger = false
                                        while (true) {
                                            val change = awaitPointerEvent().changes
                                                .firstOrNull { it.id == down.id } ?: break
                                            if (change.isConsumed) break
                                            if (!change.pressed) {
                                                if (change.changedToUp() &&
                                                    change.position.x >= 0f &&
                                                    change.position.x <= size.width.toFloat() &&
                                                    change.position.y >= 0f &&
                                                    change.position.y <= size.height.toFloat()
                                                ) {
                                                    trigger = true
                                                }
                                                break
                                            }
                                            change.consume()
                                        }
                                        val value = popup.values.getOrNull(index)
                                        if (trigger && !popup.selectionDispatched && value != null && gesture != null &&
                                            controller.isCurrent(gesture)
                                        ) {
                                            popup.selectionDispatched = true
                                            onAction(KeyAction.FcitxKeyAction(value), KeyActionSource.Popup, gesture)
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                popup.labels.getOrElse(index) { popup.values[index] },
                                fontSize = 20.sp,
                                color = if (focused) MaterialTheme.colorScheme.onSecondaryContainer
                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PopupMenu(
    controller: ImeUiController,
    popup: OskPopup.Menu,
    output: Rect,
    onAction: (KeyAction, KeyActionSource, ImeGesture?) -> Unit,
) {
    val density = LocalDensity.current
    val itemH = with(density) { 40.dp.toPx() }
    val width = with(density) { 172.dp.toPx() }.coerceAtMost(output.width)
    val height = (itemH * popup.items.size).coerceAtMost(output.height)
    val left = (popup.anchor.center.x - width / 2f)
        .coerceIn(output.left, output.right - width)
    val top = (popup.anchor.top - height - with(density) { 6.dp.toPx() })
        .coerceIn(output.top, output.bottom - height)
    val region = remember { Any() }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = ImePopupShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        modifier = Modifier
            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .requiredSize(with(density) { width.toDp() }, with(density) { height.toDp() })
            .onGloballyPositioned { popup.bounds = it.boundsInRoot() }
            .imeHitRegion(controller, region)
            .testTag(ImeTags.PopupMenu)
            .imeBlockPassthrough()
            .imeNoFocus(),
    ) {
        Column(Modifier.fillMaxSize().padding(3.dp)) {
            popup.items.forEachIndexed { index, item ->
                val focused = index == popup.focused
                Row(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag(ImeTags.popupMenuItem(index))
                        .background(
                            if (focused) MaterialTheme.colorScheme.secondaryContainer
                            else Color.Transparent,
                            RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 12.dp)
                        .imeNoFocus()
                        .pointerInput(index) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = true)
                                val gesture = popup.origin
                                popup.focused = index
                                var trigger = false
                                while (true) {
                                    val change = awaitPointerEvent().changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    if (change.isConsumed) break
                                    if (!change.pressed) {
                                        if (change.changedToUp() &&
                                            change.position.x >= 0f &&
                                            change.position.x <= size.width.toFloat() &&
                                            change.position.y >= 0f &&
                                            change.position.y <= size.height.toFloat()
                                        ) {
                                            trigger = true
                                        }
                                        break
                                    }
                                    change.consume()
                                }
                                if (trigger && !popup.selectionDispatched && (gesture == null || controller.isCurrent(gesture))) {
                                    popup.selectionDispatched = true
                                    onAction(item.action, KeyActionSource.Popup, gesture)
                                }
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val icon = imeIcon(item.icon)
                    if (icon != null) {
                        ImeIcon(
                            icon,
                            item.label,
                            Modifier.size(18.dp),
                            tint = if (focused) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            "U+",
                            fontSize = 14.sp,
                            color = if (focused) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        item.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (focused) MaterialTheme.colorScheme.onSecondaryContainer
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

/** Held-finger popup focus tracking: [point] is in root coordinates. */
internal fun updatePopupFocus(popup: OskPopup, point: Offset) {
    val bounds = popup.bounds ?: return
    when (popup) {
        is OskPopup.Keyboard -> {
            val cellW = bounds.width / popup.cols
            val cellH = bounds.height / popup.rows
            val col = floor((point.x - bounds.left) / cellW).toInt()
            val row = floor((point.y - bounds.top) / cellH).toInt()
            // Upstream dismisses the strip when the finger leaves a ±2-cell margin.
            if (col < -2 || col > popup.cols + 1 || row < -2 || row > popup.rows + 1) {
                popup.focused = -1
            } else {
                val index = row.coerceIn(0, popup.rows - 1) * popup.cols +
                    col.coerceIn(0, popup.cols - 1)
                if (index < popup.values.size) popup.focused = index
            }
        }
        is OskPopup.Menu -> {
            val itemH = bounds.height / popup.items.size.coerceAtLeast(1)
            val index = floor((point.y - bounds.top) / itemH).toInt()
            popup.focused = if (point.y < bounds.top - 2 * itemH ||
                point.y > bounds.bottom + 2 * itemH ||
                point.x < bounds.left - bounds.width ||
                point.x > bounds.right + bounds.width
            ) -1
            else index.coerceIn(-1, popup.items.size - 1)
        }
        else -> {}
    }
}

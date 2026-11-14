package uk.yurin.kons.shell.portal.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.min
import kotlin.math.roundToInt
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.portal.screenshot.PortalColor
import uk.yurin.kons.portal.screenshot.PortalFrozenFrame
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalPickColor(
    prompt: PortalPrompt.PickColor,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onApprove: () -> Unit,
    onConfirm: (IntOffset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val frame = prompt.frame
    val initial = frame?.logicalBounds?.let { IntOffset(it.left + it.width / 2, it.top + it.height / 2) } ?: IntOffset.Zero
    var point by remember(prompt.identity.handle, frame) { mutableStateOf(initial) }
    var x by remember(prompt.identity.handle, frame) { mutableStateOf(initial.x.toString()) }
    var y by remember(prompt.identity.handle, frame) { mutableStateOf(initial.y.toString()) }
    val validPoint = frame?.logicalBounds?.let { bounds ->
        val px = x.toIntOrNull()
        val py = y.toIntOrNull()
        if (px != null && py != null && px >= bounds.left && px < bounds.right && py >= bounds.top && py < bounds.bottom) IntOffset(px, py) else null
    }
    val color = remember(frame, point) { frame?.sample(point) }
    val colorText = color?.label()
    val focus = remember(prompt.identity.handle, frame) {
        listOf("cancel", "approve", "confirm", "preview", "x", "y").associateWith { FocusRequester() }
    }
    var focusedControl by remember(prompt.identity.handle, frame) { mutableStateOf("cancel") }
    val controls = if (frame == null) listOf("cancel", "approve")
        else listOf("preview", "x", "y", "cancel") + if (validPoint != null) listOf("confirm") else emptyList()
    val effectiveFocus = focusedControl.takeIf { it in controls } ?: "cancel"
    LaunchedEffect(controls, focusedControl) {
        if (focusedControl !in controls) {
            focusedControl = "cancel"
            if (state.ownsKeyboardFocus) focus.getValue("cancel").requestFocus()
        }
    }
    fun control(id: String): Modifier = Modifier.focusRequester(focus.getValue(id))
        .onFocusChanged { if (it.isFocused) focusedControl = id }
    fun select(next: IntOffset) {
        point = next
        x = next.x.toString()
        y = next.y.toString()
    }
    fun confirm(next: IntOffset? = validPoint) {
        val selected = next ?: return
        // Sampling stays tied to the retained CPU frame, even when the pointer covers an overlay.
        frame?.sample(selected) ?: return
        select(selected)
        onConfirm(selected)
    }
    fun move(dx: Int, dy: Int) {
        val bounds = frame?.logicalBounds ?: return
        val current = validPoint ?: point
        select(IntOffset((current.x.toLong() + dx).coerceIn(bounds.left.toLong(), bounds.right.toLong() - 1).toInt(),
            (current.y.toLong() + dy).coerceIn(bounds.top.toLong(), bounds.bottom.toLong() - 1).toInt()))
    }

    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = true,
        outputBounds = outputBounds,
        paneTitle = "$appName · 拾色授权",
        focusRequester = focus.getValue(effectiveFocus),
        onCancel = onCancel,
        onTab = { backwards ->
            val index = controls.indexOf(effectiveFocus)
            val next = controls[(index + if (backwards) controls.size - 1 else 1) % controls.size]
            focusedControl = next
            focus.getValue(next).requestFocus()
        },
        header = { PortalApplicationHeader(appName, appIcon, iconLoader, "拾色授权") },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onCancel, modifier = control("cancel").testTag("portal-pick-color-cancel")) { Text("取消") }
                if (frame == null) {
                    Button(onClick = onApprove, modifier = control("approve").testTag("portal-pick-color-approve")) { Text("允许") }
                } else {
                    Button(onClick = { confirm() }, enabled = validPoint != null,
                        modifier = control("confirm").testTag("portal-pick-color-confirm")) { Text("选取颜色") }
                }
            }
        },
        preferredHeight = if (frame == null) null else 640.dp,
        modifier = modifier,
    ) {
        if (frame == null) {
            Text("允许应用从屏幕选取一个像素的颜色？", style = MaterialTheme.typography.titleMedium)
            Text("允许后将冻结当前桌面供你选色；仅返回你明确选取的颜色。", modifier = Modifier.testTag("portal-pick-color-authorization"))
        } else {
            Text("从冻结的桌面预览中选取颜色", style = MaterialTheme.typography.titleMedium)
            Text("点击像素直接选取；也可聚焦预览后使用方向键，或输入全局逻辑坐标，再按“选取颜色”。", style = MaterialTheme.typography.bodySmall)
            PortalFrozenPreview(
                frame = frame,
                modifier = control("preview").fillMaxWidth().height(280.dp).testTag("portal-pick-color-preview")
                    .semantics {
                        contentDescription = "冻结桌面拾色器；方向键移动一个逻辑像素，确认按钮选取"
                        stateDescription = "${point.x}, ${point.y} · $colorText"
                    }
                    .onPreviewKeyEvent { event ->
                        val delta = when (event.key) {
                            Key.DirectionLeft -> IntOffset(-1, 0)
                            Key.DirectionRight -> IntOffset(1, 0)
                            Key.DirectionUp -> IntOffset(0, -1)
                            Key.DirectionDown -> IntOffset(0, 1)
                            else -> null
                        }
                        if (delta == null) false else {
                            if (event.type == KeyEventType.KeyDown) move(delta.x, delta.y)
                            true
                        }
                    }.focusable(),
                interaction = { mapping ->
                    Modifier.pointerInput(frame, mapping) {
                        awaitPointerEventScope {
                            var pressed: PointerId? = null
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pressed } ?: event.changes.firstOrNull() ?: continue
                                val next = mapping.logicalPoint(change.position)
                                if (event.type == PointerEventType.Move || event.type == PointerEventType.Enter) {
                                    if (next != null) select(next)
                                    if (pressed != null) change.consume()
                                } else if (event.type == PointerEventType.Press &&
                                    (change.type != PointerType.Mouse || event.buttons.isPrimaryPressed) && next != null
                                ) {
                                    pressed = change.id
                                    select(next)
                                    focus.getValue("preview").requestFocus()
                                    change.consume()
                                } else if (event.type == PointerEventType.Release && pressed == change.id &&
                                    (change.type != PointerType.Mouse || !event.buttons.isPrimaryPressed)
                                ) {
                                    pressed = null
                                    if (next != null && !change.isConsumed) confirm(next)
                                    change.consume()
                                }
                            }
                        }
                    }
                },
                overlay = { mapping -> drawPortalColorCursor(frame, mapping, point) },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PortalCoordinateField(x, "X", { value ->
                    x = value
                    val px = value.toIntOrNull()
                    val py = y.toIntOrNull()
                    if (px != null && py != null && px >= frame.logicalBounds.left && px < frame.logicalBounds.right &&
                        py >= frame.logicalBounds.top && py < frame.logicalBounds.bottom) point = IntOffset(px, py)
                }, control("x").testTag("portal-pick-color-x"))
                PortalCoordinateField(y, "Y", { value ->
                    y = value
                    val px = x.toIntOrNull()
                    val py = value.toIntOrNull()
                    if (px != null && py != null && px >= frame.logicalBounds.left && px < frame.logicalBounds.right &&
                        py >= frame.logicalBounds.top && py < frame.logicalBounds.bottom) point = IntOffset(px, py)
                }, control("y").testTag("portal-pick-color-y"))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (color != null) Box(Modifier.size(32.dp).background(Color(color.red.toFloat(), color.green.toFloat(), color.blue.toFloat())))
                Text(colorText.orEmpty(), modifier = Modifier.testTag("portal-pick-color-value"))
            }
            if (validPoint == null) Text("坐标必须位于冻结桌面范围内", color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("portal-pick-color-invalid"))
        }
    }
}

private fun PortalColor.label(): String {
    val r = (red * 255).roundToInt()
    val g = (green * 255).roundToInt()
    val b = (blue * 255).roundToInt()
    return "sRGB $r, $g, $b · #${((r shl 16) or (g shl 8) or b).toString(16).padStart(6, '0').uppercase()}"
}

/** Kept inside the image; moving onto this box still samples the original frozen desktop beneath it. */
internal fun portalMagnifierBounds(mapping: PortalPreviewMapping, point: IntOffset, extent: Float, gap: Float): Rect {
    val image = mapping.imageRect
    val size = min(extent, min(image.width, image.height)).coerceAtLeast(0f)
    val cursor = mapping.previewPoint(point)
    val left = (if (cursor.x + gap + size <= image.right) cursor.x + gap else cursor.x - gap - size)
        .coerceIn(image.left, image.right - size)
    val top = (if (cursor.y + gap + size <= image.bottom) cursor.y + gap else cursor.y - gap - size)
        .coerceIn(image.top, image.bottom - size)
    return Rect(left, top, left + size, top + size)
}

private fun DrawScope.drawPortalColorCursor(frame: PortalFrozenFrame, mapping: PortalPreviewMapping, point: IntOffset) {
    val image = mapping.imageRect
    val cursor = mapping.previewPoint(point)
    clipRect(image.left, image.top, image.right, image.bottom) {
        val radius = 9.dp.toPx()
        drawLine(Color.Black, Offset(cursor.x - radius, cursor.y), Offset(cursor.x + radius, cursor.y), 3.dp.toPx())
        drawLine(Color.Black, Offset(cursor.x, cursor.y - radius), Offset(cursor.x, cursor.y + radius), 3.dp.toPx())
        drawLine(Color.White, Offset(cursor.x - radius, cursor.y), Offset(cursor.x + radius, cursor.y), 1.dp.toPx())
        drawLine(Color.White, Offset(cursor.x, cursor.y - radius), Offset(cursor.x, cursor.y + radius), 1.dp.toPx())
        val magnifier = portalMagnifierBounds(mapping, point, 112.dp.toPx(), 18.dp.toPx())
        val pixelX = ((point.x.toLong() - frame.logicalBounds.left) * frame.size.width / frame.logicalBounds.width).toInt()
        val pixelY = ((point.y.toLong() - frame.logicalBounds.top) * frame.size.height / frame.logicalBounds.height).toInt()
        val patchSide = min(11, min(frame.size.width, frame.size.height))
        val sourceX = (pixelX - patchSide / 2).coerceIn(0, frame.size.width - patchSide)
        val sourceY = (pixelY - patchSide / 2).coerceIn(0, frame.size.height - patchSide)
        drawImage(
            frame.bitmap,
            srcOffset = frame.pixelOffset + IntOffset(sourceX, sourceY), srcSize = IntSize(patchSide, patchSide),
            dstOffset = IntOffset(magnifier.left.roundToInt(), magnifier.top.roundToInt()),
            dstSize = IntSize(magnifier.width.roundToInt(), magnifier.height.roundToInt()),
            filterQuality = FilterQuality.None,
        )
        drawRect(Color.Black, magnifier.topLeft, magnifier.size, style = Stroke(4.dp.toPx()))
        drawRect(Color.White, magnifier.topLeft, magnifier.size, style = Stroke(1.dp.toPx()))
        val cellWidth = magnifier.width / patchSide
        val cellHeight = magnifier.height / patchSide
        val cell = Offset(magnifier.left + (pixelX - sourceX) * cellWidth, magnifier.top + (pixelY - sourceY) * cellHeight)
        drawRect(Color.Black, cell, androidx.compose.ui.geometry.Size(cellWidth, cellHeight), style = Stroke(3.dp.toPx()))
        drawRect(Color.White, cell, androidx.compose.ui.geometry.Size(cellWidth, cellHeight), style = Stroke(1.dp.toPx()))
    }
}

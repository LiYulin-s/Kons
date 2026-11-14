package uk.yurin.kons.shell.portal.screenshot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot
import uk.yurin.kons.portal.screenshot.PortalFrozenFrame
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.screenshot.ScreenshotTarget
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface

/**
 * Aspect-fit mapping shared by frozen portal previews and input. The viewport is in local pixels;
 * [logicalBounds] is in global desktop coordinates. Letterboxes are never selectable pixels.
 * Regions use rounded, clamped edges and exclusive right/bottom; points use floor and are half-open.
 */
class PortalPreviewMapping(
    val logicalBounds: IntRect,
    val imageSize: IntSize,
    val viewportSize: Size,
) {
    val imageRect: Rect

    init {
        require(logicalBounds.width > 0 && logicalBounds.height > 0)
        require(imageSize.width > 0 && imageSize.height > 0)
        val scale = min(viewportSize.width / imageSize.width, viewportSize.height / imageSize.height).coerceAtLeast(0f)
        val width = imageSize.width * scale
        val height = imageSize.height * scale
        val left = (viewportSize.width - width) / 2f
        val top = (viewportSize.height - height) / 2f
        imageRect = Rect(left, top, left + width, top + height)
    }

    fun logicalPoint(position: Offset, clampToImage: Boolean = false): IntOffset? {
        if (imageRect.width <= 0f || imageRect.height <= 0f || !position.x.isFinite() || !position.y.isFinite()) return null
        if (!clampToImage && !imageRect.contains(position)) return null
        val x = floor((position.x - imageRect.left).toDouble() * logicalBounds.width / imageRect.width).toInt()
        val y = floor((position.y - imageRect.top).toDouble() * logicalBounds.height / imageRect.height).toInt()
        return IntOffset(
            logicalBounds.left + x.coerceIn(0, logicalBounds.width - 1),
            logicalBounds.top + y.coerceIn(0, logicalBounds.height - 1),
        )
    }

    fun logicalRegion(start: Offset, end: Offset): IntRect? {
        if (logicalPoint(start) == null || !end.x.isFinite() || !end.y.isFinite()) return null
        fun edge(position: Offset) = IntOffset(
            logicalBounds.left + ((position.x - imageRect.left).toDouble() * logicalBounds.width / imageRect.width)
                .roundToInt().coerceIn(0, logicalBounds.width),
            logicalBounds.top + ((position.y - imageRect.top).toDouble() * logicalBounds.height / imageRect.height)
                .roundToInt().coerceIn(0, logicalBounds.height),
        )
        val first = edge(start)
        val last = edge(end)
        return IntRect(min(first.x, last.x), min(first.y, last.y), max(first.x, last.x), max(first.y, last.y))
            .takeIf { it.width > 0 && it.height > 0 }
    }

    fun previewPoint(point: IntOffset): Offset = Offset(
        imageRect.left + (point.x.toDouble() - logicalBounds.left + 0.5).toFloat() * imageRect.width / logicalBounds.width,
        imageRect.top + (point.y.toDouble() - logicalBounds.top + 0.5).toFloat() * imageRect.height / logicalBounds.height,
    )

    fun previewRegion(bounds: IntRect): Rect = Rect(
        imageRect.left + (bounds.left.toDouble() - logicalBounds.left).toFloat() * imageRect.width / logicalBounds.width,
        imageRect.top + (bounds.top.toDouble() - logicalBounds.top).toFloat() * imageRect.height / logicalBounds.height,
        imageRect.left + (bounds.right.toDouble() - logicalBounds.left).toFloat() * imageRect.width / logicalBounds.width,
        imageRect.top + (bounds.bottom.toDouble() - logicalBounds.top).toFloat() * imageRect.height / logicalBounds.height,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalScreenshot(
    prompt: PortalPrompt.Screenshot,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: (CaptureSelection) -> Unit,
    modifier: Modifier = Modifier,
) {
    val model = prompt.model
    val snapshot by model.state.collectAsState()
    val sourceRows = remember(snapshot.inventory.sources, snapshot.target, model.activeWindow) {
        snapshot.inventory.sources.withIndex().filter { (_, source) ->
            when (snapshot.target) {
                ScreenshotTarget.Screen -> source.source is CaptureSource.Monitor
                ScreenshotTarget.Window -> source.source is CaptureSource.Window
                ScreenshotTarget.ActiveWindow -> (source.source as? CaptureSource.Window)?.window?.let { it == model.activeWindow } == true
                ScreenshotTarget.Area -> false
            }
        }
    }
    var regionDraft by remember(prompt.identity.handle) { mutableStateOf(PortalRegionDraft()) }
    LaunchedEffect(snapshot.target, snapshot.selection, snapshot.inventory.desktopBounds) {
        if (snapshot.target == ScreenshotTarget.Area) {
            regionDraft = (snapshot.selection as? CaptureSelection.Area)?.bounds?.let { PortalRegionDraft.from(it) }
                ?: PortalRegionDraft(x = snapshot.inventory.desktopBounds.left.toString(), y = snapshot.inventory.desktopBounds.top.toString())
        }
    }
    val draftRegion = regionDraft.bounds(snapshot.inventory.desktopBounds)
    val canConfirm = snapshot.canConfirm && (snapshot.target != ScreenshotTarget.Area ||
        draftRegion != null && snapshot.selection == CaptureSelection.Area(draftRegion))
    val targetIds = remember(model.selectableTargets) {
        if (model.selectableTargets.size > 1) model.selectableTargets.map { "target:${it.name}" } else emptyList()
    }
    val selectableSourceIds = remember(sourceRows, snapshot.target, model.parameters.interactive) {
        sourceRows.filter { (_, source) -> source.size.width > 0 && source.size.height > 0 &&
            (snapshot.target == ScreenshotTarget.Window || snapshot.target == ScreenshotTarget.Screen && model.parameters.interactive)
        }.map { "source:${it.index}" }
    }
    val desktopAvailable = snapshot.inventory.desktopBounds.width > 0 && snapshot.inventory.desktopBounds.height > 0 &&
        snapshot.inventory.sources.any { it.source is CaptureSource.Monitor && it.size.width > 0 && it.size.height > 0 }
    val controls = targetIds + when (snapshot.target) {
        ScreenshotTarget.Screen -> (if (desktopAvailable) listOf("desktop") else emptyList()) + selectableSourceIds
        ScreenshotTarget.Window -> selectableSourceIds
        ScreenshotTarget.Area -> listOf("x", "y", "width", "height", "apply").filter { it != "apply" || draftRegion != null }
        ScreenshotTarget.ActiveWindow -> emptyList()
    } + listOf("cancel") + if (canConfirm) listOf("confirm") else emptyList()
    val focus = remember { mutableMapOf<String, FocusRequester>() }
    controls.forEach { id -> focus.getOrPut(id) { FocusRequester() } }
    focus.getOrPut("confirm") { FocusRequester() }
    focus.getOrPut("apply") { FocusRequester() }
    focus.getOrPut("desktop") { FocusRequester() }
    var focusedControl by remember(prompt.identity.handle) { mutableStateOf("cancel") }
    val effectiveFocus = focusedControl.takeIf { it in controls } ?: "cancel"
    LaunchedEffect(controls, focusedControl) {
        if (focusedControl !in controls) {
            focusedControl = "cancel"
            if (state.ownsKeyboardFocus) focus.getValue("cancel").requestFocus()
        }
    }
    fun control(id: String): Modifier = Modifier.focusRequester(focus.getValue(id))
        .onFocusChanged { if (it.isFocused) focusedControl = id }
    fun confirm() {
        val selected = model.selected() ?: return
        if (snapshot.target == ScreenshotTarget.Area && selected != draftRegion?.let { CaptureSelection.Area(it) }) return
        onConfirm(selected)
    }
    fun selectRegion(bounds: IntRect) {
        regionDraft = PortalRegionDraft.from(bounds)
        model.select(CaptureSelection.Area(bounds))
    }

    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = true,
        outputBounds = outputBounds,
        paneTitle = "$appName · 截图授权",
        focusRequester = focus.getValue(effectiveFocus),
        onCancel = onCancel,
        onTab = { backwards ->
            val index = controls.indexOf(effectiveFocus)
            val next = controls[(index + if (backwards) controls.size - 1 else 1) % controls.size]
            focusedControl = next
            focus.getValue(next).requestFocus()
        },
        header = { PortalApplicationHeader(appName, appIcon, iconLoader, "截图授权") },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onCancel, modifier = control("cancel").testTag("portal-screenshot-cancel")) { Text("取消") }
                Button(onClick = ::confirm, enabled = canConfirm, modifier = control("confirm").testTag("portal-screenshot-confirm")) {
                    Text("允许截图")
                }
            }
        },
        preferredHeight = 680.dp,
        modifier = modifier,
    ) {
        Text("允许应用获取以下内容的截图？", style = MaterialTheme.typography.titleMedium)
        if (model.selectableTargets.size > 1) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (target in model.selectableTargets) {
                    Row(
                        control("target:${target.name}")
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (snapshot.target == target) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer)
                            .testTag("portal-screenshot-target-${target.name}")
                            .selectable(snapshot.target == target, role = Role.RadioButton, onClick = { model.chooseTarget(target) })
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RadioButton(snapshot.target == target, onClick = null)
                        Text(target.label())
                    }
                }
            }
        } else {
            Text(snapshot.target.label(), style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.testTag("portal-screenshot-target-${snapshot.target.name}"))
        }
        if (snapshot.target == ScreenshotTarget.ActiveWindow) {
            Text("固定为请求时的活动窗口：${sourceRows.firstOrNull()?.value?.title ?: "窗口已不可用"}",
                modifier = Modifier.testTag("portal-screenshot-active-window"))
        }
        snapshot.preview?.let { frame ->
            var dragStart by remember(frame, snapshot.target) { mutableStateOf<Offset?>(null) }
            var dragEnd by remember(frame, snapshot.target) { mutableStateOf<Offset?>(null) }
            val selectedRegion = (snapshot.selection as? CaptureSelection.Area)?.bounds
            val highlight = MaterialTheme.colorScheme.primary
            PortalFrozenPreview(
                frame = frame,
                modifier = Modifier.fillMaxWidth().height(248.dp).testTag("portal-screenshot-preview")
                    .semantics { contentDescription = if (snapshot.target == ScreenshotTarget.Area) "冻结桌面预览；拖动选择截图区域，或输入坐标" else "冻结截图预览" },
                interaction = { mapping ->
                    if (snapshot.target != ScreenshotTarget.Area) Modifier else Modifier.pointerInput(frame, mapping) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            if (mapping.logicalPoint(down.position) == null ||
                                down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                            down.consume()
                            dragStart = down.position
                            dragEnd = down.position
                            try {
                                while (true) {
                                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    if (change.isConsumed) break
                                    dragEnd = change.position
                                    change.consume()
                                    if (!change.pressed) {
                                        mapping.logicalRegion(down.position, change.position)?.let(::selectRegion)
                                        break
                                    }
                                }
                            } finally {
                                dragStart = null
                                dragEnd = null
                            }
                        }
                    }
                },
                overlay = { mapping ->
                    val region = dragStart?.let { start -> dragEnd?.let { mapping.logicalRegion(start, it) } } ?: selectedRegion
                    if (region != null) {
                        val rect = mapping.previewRegion(region)
                        clipRect(mapping.imageRect.left, mapping.imageRect.top, mapping.imageRect.right, mapping.imageRect.bottom) {
                            drawRect(Color.Black.copy(alpha = 0.4f), mapping.imageRect.topLeft,
                                Size((rect.left - mapping.imageRect.left).coerceAtLeast(0f), mapping.imageRect.height))
                            drawRect(Color.Black.copy(alpha = 0.4f), Offset(rect.right, mapping.imageRect.top),
                                Size((mapping.imageRect.right - rect.right).coerceAtLeast(0f), mapping.imageRect.height))
                            drawRect(Color.Black.copy(alpha = 0.4f), Offset(rect.left, mapping.imageRect.top),
                                Size(rect.width, (rect.top - mapping.imageRect.top).coerceAtLeast(0f)))
                            drawRect(Color.Black.copy(alpha = 0.4f), Offset(rect.left, rect.bottom),
                                Size(rect.width, (mapping.imageRect.bottom - rect.bottom).coerceAtLeast(0f)))
                            drawRect(highlight, rect.topLeft, rect.size, style = Stroke(2.dp.toPx()))
                        }
                    }
                },
            )
        }
        if (snapshot.loadingPreview) Text("正在读取冻结预览…", modifier = Modifier.testTag("portal-screenshot-loading"))
        snapshot.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("portal-screenshot-error")) }
        if (snapshot.target == ScreenshotTarget.Area) {
            Text("在预览内拖动选择区域。坐标使用桌面的全局逻辑单位。", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PortalCoordinateField(regionDraft.x, "X", { regionDraft = regionDraft.copy(x = it) }, control("x").testTag("portal-screenshot-area-x"))
                PortalCoordinateField(regionDraft.y, "Y", { regionDraft = regionDraft.copy(y = it) }, control("y").testTag("portal-screenshot-area-y"))
                PortalCoordinateField(regionDraft.width, "宽度", { regionDraft = regionDraft.copy(width = it) }, control("width").testTag("portal-screenshot-area-width"))
                PortalCoordinateField(regionDraft.height, "高度", { regionDraft = regionDraft.copy(height = it) }, control("height").testTag("portal-screenshot-area-height"))
            }
            OutlinedButton(onClick = { draftRegion?.let(::selectRegion) }, enabled = draftRegion != null,
                modifier = control("apply").testTag("portal-screenshot-area-apply")) { Text("设置区域") }
        }
        if (snapshot.target == ScreenshotTarget.Screen) {
            PortalCaptureSourceRow(
                title = "整个桌面", detail = snapshot.inventory.desktopBounds.size.let { "${it.width} × ${it.height}" },
                selected = snapshot.selection == CaptureSelection.Desktop,
                enabled = desktopAvailable,
                onClick = { model.select(CaptureSelection.Desktop) },
                modifier = control("desktop").testTag("portal-screenshot-desktop"),
            )
        }
        for ((index, source) in sourceRows) {
            val id = "source:$index"
            val selection = source.source?.let { CaptureSelection.Source(it) }
            PortalCaptureSourceRow(
                title = source.title.ifBlank { if (source.source is CaptureSource.Monitor) "显示器" else "未命名窗口" },
                detail = source.detail(), selected = snapshot.selection == selection,
                enabled = id in selectableSourceIds,
                onClick = { selection?.let(model::select) },
                modifier = (if (id in selectableSourceIds) control(id) else Modifier).testTag("portal-screenshot-source-$index"),
            )
        }
        if (snapshot.target == ScreenshotTarget.Window && sourceRows.isEmpty()) {
            Text("没有可捕获的窗口", modifier = Modifier.testTag("portal-screenshot-empty"))
        }
    }
}

private fun ScreenshotTarget.label(): String = when (this) {
    ScreenshotTarget.Screen -> "屏幕"
    ScreenshotTarget.Window -> "窗口"
    ScreenshotTarget.Area -> "区域"
    ScreenshotTarget.ActiveWindow -> "活动窗口"
}

private fun CaptureSourceSnapshot.detail(): String = buildString {
    if (!appId.isNullOrBlank()) append(appId).append(" · ")
    append(size.width).append(" × ").append(size.height)
}

private data class PortalRegionDraft(val x: String = "", val y: String = "", val width: String = "", val height: String = "") {
    fun bounds(desktop: IntRect): IntRect? {
        val left = x.toIntOrNull() ?: return null
        val top = y.toIntOrNull() ?: return null
        val width = width.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val height = height.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val right = left.toLong() + width
        val bottom = top.toLong() + height
        if (left < desktop.left || top < desktop.top || right > desktop.right || bottom > desktop.bottom) return null
        return IntRect(left, top, right.toInt(), bottom.toInt())
    }

    companion object {
        fun from(bounds: IntRect) = PortalRegionDraft(bounds.left.toString(), bounds.top.toString(), bounds.width.toString(), bounds.height.toString())
    }
}

@Composable
private fun PortalCaptureSourceRow(
    title: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        RadioButton(selected, onClick = null, enabled = enabled)
    }
}

@Composable
internal fun PortalCoordinateField(value: String, label: String, onValueChange: (String) -> Unit, modifier: Modifier) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.filter { character -> character in '0'..'9' || character == '-' }) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier.widthIn(min = 104.dp, max = 136.dp),
    )
}

/** The page owns no image: this lease outlives an owner close until Compose removes the preview. */
@Composable
internal fun PortalFrozenPreview(
    frame: PortalFrozenFrame,
    modifier: Modifier,
    interaction: (PortalPreviewMapping) -> Modifier = { Modifier },
    overlay: DrawScope.(PortalPreviewMapping) -> Unit = {},
) {
    DisposableEffect(frame) {
        val lease = frame.retain()
        onDispose { lease.close() }
    }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val mapping = remember(frame, viewport) {
        PortalPreviewMapping(frame.logicalBounds, frame.size, Size(viewport.width.toFloat(), viewport.height.toFloat()))
    }
    val background = MaterialTheme.colorScheme.surfaceContainerLow
    Canvas(modifier.clip(RoundedCornerShape(12.dp)).onSizeChanged { viewport = it }.then(interaction(mapping))) {
        drawRect(background)
        val rect = mapping.imageRect
        if (rect.width > 0 && rect.height > 0) {
            withTransform({
                translate(rect.left, rect.top)
                scale(rect.width / frame.size.width, rect.height / frame.size.height, pivot = Offset.Zero)
            }) {
                drawImage(frame.bitmap, srcOffset = frame.pixelOffset, srcSize = frame.size, dstSize = frame.size, filterQuality = FilterQuality.None)
            }
            overlay(mapping)
        }
    }
}

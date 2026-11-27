package uk.yurin.kons.shell.chrome

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.math.abs
import kotlinx.coroutines.delay
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_minimize
import uk.yurin.kons.shell.interaction.ShellDragPayload
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.interaction.onPressDragOrClick
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable
import uk.yurin.kons.shell.ui.shellFocusHighlight
import uk.yurin.kons.shell.window.WindowThumbnail
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

private val LeftDrawerWidth = 336.dp
private const val FeedbackDurationMillis = 2200L

/**
 * Clusters gallery item IDs into visual rows using their laid-out parent rectangles so
 * `DirectionUp` / `DirectionDown` move cleanly between rows in [FlowRow].
 */
internal fun computeGalleryRows(
    ids: List<String>,
    rects: Map<String, Rect>,
): List<List<String>> {
    if (ids.isEmpty()) return emptyList()
    val allMeasured = ids.all { id ->
        val rect = rects[id]
        rect != null && rect.width > 0f && rect.height > 0f
    }
    if (!allMeasured) return listOf(ids)

    val sortedByY = ids.sortedBy { rects.getValue(it).center.y }
    val rows = mutableListOf<List<String>>()
    var currentRow = mutableListOf(sortedByY.first())
    var rowRefRect = rects.getValue(sortedByY.first())
    for (index in 1 until sortedByY.size) {
        val id = sortedByY[index]
        val rect = rects.getValue(id)
        val tolerance = minOf(rect.height, rowRefRect.height) * 0.5f
        if (abs(rect.center.y - rowRefRect.center.y) < tolerance) {
            currentRow += id
        } else {
            rows += currentRow.sortedBy { rects.getValue(it).left }
            currentRow = mutableListOf(id)
            rowRefRect = rect
        }
    }
    rows += currentRow.sortedBy { rects.getValue(it).left }
    return rows
}

/**
 * Left window list and applet gallery.
 *
 * Closed: a 12dp left-edge gesture strip surrounds the resident pill. The same
 * surface expands into a floating Material 3 drawer, with an Applet gallery and
 * live window thumbnails. Dragging a row or applet chip to the top edge opens
 * the top drawer, whose workspace cards act as drop targets.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LeftDrawer(
    open: Boolean,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    drag: ShellDragState,
    reduceTransparency: Boolean,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    onMoveSlotToWorkspace: (SlotId, WorkspaceId) -> Boolean,
    applets: AppletHost,
    onPlaceApplet: (AppletSpec<*>, WorkspaceId?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    var keyboardTargetWindowId by remember { mutableStateOf<WindowId?>(null) }
    var focusedGalleryId by remember { mutableStateOf<String?>(null) }
    var focusMoveSerial by remember { mutableIntStateOf(0) }
    var placementFeedback by remember { mutableStateOf<String?>(null) }
    var feedbackSerial by remember { mutableIntStateOf(0) }
    val galleryKinds = applets.enabledApplets
    val galleryIds = remember(galleryKinds) { galleryKinds.map { it.id } }
    val galleryRects = remember { mutableStateMapOf<String, Rect>() }
    val rowFocusRequesters = remember { mutableStateMapOf<WindowId, FocusRequester>() }
    val rowBringIntoView = remember { mutableStateMapOf<WindowId, BringIntoViewRequester>() }
    val galleryFocusRequesters = remember { mutableStateMapOf<String, FocusRequester>() }
    val galleryBringIntoView = remember { mutableStateMapOf<String, BringIntoViewRequester>() }
    val emptyFocusRequester = remember { FocusRequester() }
    val drawerScroll = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()

    fun defaultTarget(): WindowId? =
        (windows.firstOrNull { wm.slotId(it.id) == wm.focusedSlot } ?: windows.firstOrNull())?.id

    fun workspaceLabel(workspaceId: WorkspaceId?): String {
        val target = workspaceId ?: wm.activeWorkspaceId
        return wm.workspaces.firstOrNull { it.id == target }?.name ?: "current workspace"
    }

    fun showFeedback(message: String) {
        placementFeedback = message
        feedbackSerial++
    }

    fun placeAppletWithFeedback(kind: AppletSpec<*>, targetWorkspaceId: WorkspaceId?) {
        onPlaceApplet(kind, targetWorkspaceId)
        showFeedback("Added ${kind.label} to ${workspaceLabel(targetWorkspaceId)}")
    }

    LaunchedEffect(feedbackSerial) {
        if (placementFeedback == null) return@LaunchedEffect
        delay(FeedbackDurationMillis)
        placementFeedback = null
    }

    LaunchedEffect(open) {
        if (open) {
            placementFeedback = null
            if (windows.isNotEmpty()) {
                focusedGalleryId = null
                keyboardTargetWindowId = defaultTarget()
            } else if (galleryKinds.isNotEmpty()) {
                keyboardTargetWindowId = null
                focusedGalleryId = galleryKinds.first().id
            } else {
                keyboardTargetWindowId = null
                focusedGalleryId = null
            }
            focusMoveSerial++
        }
    }
    LaunchedEffect(windows) {
        if (focusedGalleryId != null) return@LaunchedEffect
        val current = keyboardTargetWindowId
        if (current != null && windows.any { it.id == current }) return@LaunchedEffect
        val fallback = defaultTarget()
        if (fallback != null) {
            keyboardTargetWindowId = fallback
            focusMoveSerial++
        } else if (galleryKinds.isNotEmpty()) {
            keyboardTargetWindowId = null
            focusedGalleryId = galleryKinds.first().id
            focusMoveSerial++
        } else {
            keyboardTargetWindowId = null
            focusMoveSerial++
        }
    }
    LaunchedEffect(galleryKinds) {
        val current = focusedGalleryId ?: return@LaunchedEffect
        if (galleryKinds.any { it.id == current }) return@LaunchedEffect
        val nextGallery = galleryKinds.firstOrNull()?.id
        if (nextGallery != null) {
            focusedGalleryId = nextGallery
        } else {
            focusedGalleryId = null
            keyboardTargetWindowId = defaultTarget()
        }
        focusMoveSerial++
    }

    fun moveGalleryHorizontal(delta: Int): Boolean {
        val currentId = focusedGalleryId ?: return false
        val ordered = computeGalleryRows(galleryIds, galleryRects).flatten()
        val idx = ordered.indexOf(currentId)
        if (idx < 0) return false
        val next = (idx + delta).coerceIn(0, ordered.lastIndex)
        if (next != idx) {
            focusedGalleryId = ordered[next]
            focusMoveSerial++
        }
        return true
    }

    fun moveGalleryVertical(rowDelta: Int): Boolean {
        val currentId = focusedGalleryId ?: return false
        val rows = computeGalleryRows(galleryIds, galleryRects)
        val currentRowIdx = rows.indexOfFirst { currentId in it }
        if (currentRowIdx < 0) return false
        val targetRowIdx = currentRowIdx + rowDelta
        if (targetRowIdx in rows.indices) {
            val targetRow = rows[targetRowIdx]
            val currentRect = galleryRects[currentId]
            val targetId = if (currentRect != null) {
                targetRow.minByOrNull { candidateId ->
                    val candidateRect = galleryRects[candidateId]
                    if (candidateRect != null) abs(candidateRect.center.x - currentRect.center.x) else Float.MAX_VALUE
                }
            } else {
                targetRow.firstOrNull()
            }
            if (targetId != null && targetId != currentId) {
                focusedGalleryId = targetId
                focusMoveSerial++
            }
            return true
        }
        if (rowDelta > 0 && windows.isNotEmpty()) {
            focusedGalleryId = null
            keyboardTargetWindowId = windows.first().id
            focusMoveSerial++
        }
        return true
    }

    fun moveWindowVertical(delta: Int): Boolean {
        if (windows.isEmpty()) {
            if (delta < 0 && galleryKinds.isNotEmpty()) {
                val rows = computeGalleryRows(galleryIds, galleryRects)
                focusedGalleryId = rows.lastOrNull()?.lastOrNull() ?: galleryKinds.last().id
                focusMoveSerial++
                return true
            }
            return false
        }
        val current = windows.indexOfFirst { it.id == keyboardTargetWindowId }
            .let { if (it < 0) 0 else it }
        val next = current + delta
        if (next < 0 && galleryKinds.isNotEmpty()) {
            val rows = computeGalleryRows(galleryIds, galleryRects)
            focusedGalleryId = rows.lastOrNull()?.lastOrNull() ?: galleryKinds.last().id
            focusMoveSerial++
            return true
        }
        val target = next.coerceIn(0, windows.lastIndex)
        val targetId = windows[target].id
        if (keyboardTargetWindowId != targetId || delta != 0) {
            keyboardTargetWindowId = targetId
            focusMoveSerial++
        }
        return true
    }

    fun moveToSectionEdge(toEnd: Boolean): Boolean {
        if (focusedGalleryId != null && galleryIds.isNotEmpty()) {
            val ordered = computeGalleryRows(galleryIds, galleryRects).flatten()
            val target = if (toEnd) ordered.lastOrNull() else ordered.firstOrNull()
            if (target != null) {
                focusedGalleryId = target
                focusMoveSerial++
                return true
            }
            return false
        }
        if (focusedGalleryId == null && windows.isNotEmpty()) {
            val target = if (toEnd) windows.last().id else windows.first().id
            keyboardTargetWindowId = target
            focusMoveSerial++
            return true
        }
        return false
    }

    MorphingLeftDrawer(
        open = open,
        panelWidth = LeftDrawerWidth,
        reduceTransparency = reduceTransparency,
        openLabel = "Open window list",
        closeLabel = "Close window list",
        onOpen = onOpen,
        onClose = onClose,
        modifier = modifier,
        preservePointerInput = drag.isActive,
    ) { interactive ->
        LaunchedEffect(interactive, focusMoveSerial) {
            if (!interactive || focusMoveSerial == 0) return@LaunchedEffect
            val galleryTarget = focusedGalleryId
            if (galleryTarget != null) {
                withFrameNanos { }
                galleryFocusRequesters[galleryTarget]?.let { runCatching { it.requestFocus() } }
                galleryBringIntoView[galleryTarget]?.let { runCatching { it.bringIntoView() } }
                return@LaunchedEffect
            }
            val windowTarget = keyboardTargetWindowId
            if (windowTarget != null) {
                // Wait until the gate is open and the identity's row has been laid out.
                withFrameNanos { }
                rowFocusRequesters[windowTarget]?.let { runCatching { it.requestFocus() } }
                rowBringIntoView[windowTarget]?.let { runCatching { it.bringIntoView() } }
                return@LaunchedEffect
            }
            if (windows.isEmpty() && galleryKinds.isEmpty()) {
                withFrameNanos { }
                runCatching { emptyFocusRequester.requestFocus() }
            }
        }
        Column(
            Modifier
                .fillMaxSize()
                .padding(12.dp)
                .onKeyEvent { event ->
                    if (!interactive || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionUp -> if (focusedGalleryId != null) moveGalleryVertical(-1) else moveWindowVertical(-1)
                        Key.DirectionDown -> if (focusedGalleryId != null) moveGalleryVertical(1) else moveWindowVertical(1)
                        Key.DirectionLeft -> if (focusedGalleryId != null) moveGalleryHorizontal(-1) else false
                        Key.DirectionRight -> if (focusedGalleryId != null) moveGalleryHorizontal(1) else false
                        Key.MoveHome -> moveToSectionEdge(toEnd = false)
                        Key.MoveEnd -> moveToSectionEdge(toEnd = true)
                        Key.Escape -> {
                            onClose()
                            true
                        }
                        else -> false
                    }
                },
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .keyboardScrollable(drawerScroll, coroutineScope)
                    .verticalScroll(drawerScroll),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (galleryKinds.isNotEmpty()) {
                    SectionTitle("Applets")
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        galleryKinds.forEach { kind ->
                            key(kind) {
                                val chipRequester = remember(kind.id) { FocusRequester() }
                                val chipBringIntoView = remember(kind.id) { BringIntoViewRequester() }
                                SideEffect {
                                    galleryFocusRequesters[kind.id] = chipRequester
                                    galleryBringIntoView[kind.id] = chipBringIntoView
                                }
                                DisposableEffect(kind.id) {
                                    onDispose {
                                        galleryFocusRequesters.remove(kind.id)
                                        galleryBringIntoView.remove(kind.id)
                                        galleryRects.remove(kind.id)
                                    }
                                }
                                AppletGalleryChip(
                                    kind = kind,
                                    wm = wm,
                                    applets = applets,
                                    drag = drag,
                                    enabled = interactive,
                                    focusRequester = chipRequester,
                                    bringIntoViewRequester = chipBringIntoView,
                                    onBoundsInParent = { rect -> galleryRects[kind.id] = rect },
                                    onFocused = { focusedGalleryId = kind.id },
                                    onPlace = ::placeAppletWithFeedback,
                                )
                            }
                        }
                    }
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                SectionTitle("Windows")
                windows.forEach { window ->
                    key(window.id) {
                        val requester = remember(window.id) { FocusRequester() }
                        val bringIntoView = remember(window.id) { BringIntoViewRequester() }
                        SideEffect {
                            rowFocusRequesters[window.id] = requester
                            rowBringIntoView[window.id] = bringIntoView
                        }
                        DisposableEffect(window.id) {
                            onDispose {
                                rowFocusRequesters.remove(window.id)
                                rowBringIntoView.remove(window.id)
                            }
                        }
                        WindowRow(
                            window = window,
                            wm = wm,
                            drag = drag,
                            enabled = interactive,
                            focusRequester = requester,
                            bringIntoViewRequester = bringIntoView,
                            onFocused = {
                                focusedGalleryId = null
                                keyboardTargetWindowId = window.id
                            },
                            onActivated = onClose,
                            onMoveToWorkspace = { slotId, workspaceId ->
                                val moved = onMoveSlotToWorkspace(slotId, workspaceId)
                                if (moved) {
                                    val label = window.title.ifEmpty { window.appId ?: "Window" }
                                    showFeedback("Moved $label to ${workspaceLabel(workspaceId)}")
                                }
                                moved
                            },
                        )
                    }
                }
                if (windows.isEmpty()) {
                    val emptyMod = if (galleryKinds.isEmpty()) {
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .focusRequester(emptyFocusRequester)
                            .shellFocusHighlight(shape = MaterialTheme.shapes.medium)
                            .focusable()
                    } else {
                        Modifier.fillMaxWidth()
                    }
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = emptyMod,
                    ) {
                        Text(
                            text = "No open windows",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp),
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = placementFeedback != null,
                enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
                    expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()),
                exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                    shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()),
            ) {
                placementFeedback?.let { msg ->
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .testTag("left-drawer-feedback"),
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WindowRow(
    window: WindowSlot,
    wm: WindowManagerState,
    drag: ShellDragState,
    enabled: Boolean,
    focusRequester: FocusRequester,
    bringIntoViewRequester: BringIntoViewRequester,
    onFocused: () -> Unit,
    onActivated: () -> Unit,
    onMoveToWorkspace: (SlotId, WorkspaceId) -> Boolean,
) {
    var coords by remember(window.id) { mutableStateOf<LayoutCoordinates?>(null) }
    val slotId = wm.slotId(window.id) ?: return
    val workspaceIndex = wm.workspaces.indexOfFirst { it.id == wm.workspaceOf(slotId) }
    val onActiveWorkspace = wm.workspaces.getOrNull(workspaceIndex)?.id == wm.activeWorkspaceId
    val focused = wm.focusedSlot == slotId
    val colorSpec = MaterialTheme.motionScheme.defaultEffectsSpec<androidx.compose.ui.graphics.Color>()
    val rowColor by animateColorAsState(
        targetValue = when {
            focused -> MaterialTheme.colorScheme.secondaryContainer
            onActiveWorkspace -> MaterialTheme.colorScheme.surfaceContainerHigh
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        animationSpec = colorSpec,
        label = "windowRowColor",
    )
    val contentColor by animateColorAsState(
        targetValue = if (focused) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = colorSpec,
        label = "windowRowContentColor",
    )
    val supportingColor by animateColorAsState(
        targetValue = if (focused) {
            MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.82f)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = colorSpec,
        label = "windowRowSupportingColor",
    )
    val shape = MaterialTheme.shapes.medium
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        shape = shape,
        color = rowColor,
        contentColor = contentColor,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .onGloballyPositioned { coords = it }
            .focusRequester(focusRequester)
            .shellFocusHighlight(shape = shape)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val unmodified = !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed && !event.isShiftPressed
                when {
                    event.key == Key.Delete || event.key == Key.Backspace -> {
                        window.requestClose()
                        true
                    }
                    unmodified -> {
                        val idx = event.key.drawerWorkspaceIndex() ?: return@onKeyEvent false
                        val workspace = wm.workspaces.getOrNull(idx) ?: return@onKeyEvent false
                        onMoveToWorkspace(slotId, workspace.id)
                    }
                    else -> false
                }
            }
            .bringIntoViewRequester(bringIntoViewRequester)
            .onPressDragOrClick(
                enabled = enabled,
                onClickLabel = "Activate window",
                interactionSource = interactionSource,
                indication = ripple(),
                onDragStart = { position ->
                    coords?.localToRoot(position)?.let { drag.startSlot(slotId, it) }
                },
                onDrag = { position, _ ->
                    coords?.localToRoot(position)?.let { drag.update(it) }
                },
                onDragEnd = {
                    val id = (drag.payload as? ShellDragPayload.Slot)?.id
                    val target = drag.end()
                    if (id != null && target != null) onMoveToWorkspace(id, target)
                },
                onDragCancel = { drag.cancel() },
                onClick = {
                    wm.requestActivateSlot(slotId)
                    onActivated()
                },
            ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                WindowThumbnail(window = window, modifier = Modifier.width(96.dp).height(54.dp))
                if (workspaceIndex >= 0) {
                    WorkspaceBadge(workspaceIndex + 1, Modifier.align(Alignment.BottomEnd).padding(3.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    window.title.ifEmpty { window.appId ?: "Untitled" },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                window.appId?.let { appId ->
                    Text(
                        appId,
                        style = MaterialTheme.typography.bodySmall,
                        color = supportingColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (window.id in wm.minimized) {
                ShellIcon(
                    Res.drawable.ic_minimize,
                    "Minimized",
                    Modifier.size(18.dp),
                    tint = supportingColor,
                )
            }
            TooltipIconButton(
                Res.drawable.ic_close,
                "Close window",
                { window.requestClose() },
                enabled = enabled,
                iconSize = 18.dp,
            )
        }
    }
}

@Composable
private fun AppletGalleryChip(
    kind: AppletSpec<*>,
    wm: WindowManagerState,
    applets: AppletHost,
    drag: ShellDragState,
    enabled: Boolean,
    focusRequester: FocusRequester,
    bringIntoViewRequester: BringIntoViewRequester,
    onBoundsInParent: (Rect) -> Unit,
    onFocused: () -> Unit,
    onPlace: (AppletSpec<*>, WorkspaceId?) -> Unit,
) {
    var coordinates by remember(kind) { mutableStateOf<LayoutCoordinates?>(null) }
    val shape = MaterialTheme.shapes.medium
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .clip(shape)
            .onGloballyPositioned { coords ->
                coordinates = coords
                if (coords.isAttached) {
                    onBoundsInParent(Rect(coords.positionInParent(), coords.size.toSize()))
                }
            }
            .focusRequester(focusRequester)
            .shellFocusHighlight(shape = shape)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val unmodified = !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed && !event.isShiftPressed
                if (!unmodified) return@onKeyEvent false
                val idx = event.key.drawerWorkspaceIndex() ?: return@onKeyEvent false
                val workspace = wm.workspaces.getOrNull(idx) ?: return@onKeyEvent false
                onPlace(kind, workspace.id)
                true
            }
            .bringIntoViewRequester(bringIntoViewRequester)
            .onPressDragOrClick(
                enabled = enabled,
                onClickLabel = "Place ${kind.label} in the active workspace",
                interactionSource = interactionSource,
                indication = ripple(),
                onDragStart = { position ->
                    coordinates?.takeIf { it.isAttached }?.localToRoot(position)?.let { root ->
                        drag.startApplet(kind, root)
                    }
                },
                onDrag = { position, _ ->
                    coordinates?.takeIf { it.isAttached }?.localToRoot(position)?.let(drag::update)
                },
                onDragEnd = {
                    drag.end()?.let { target -> onPlace(kind, target) }
                },
                onDragCancel = { drag.cancel() },
                onClick = { onPlace(kind, null) },
            ),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            applets.RenderCompact(kind, Modifier.size(18.dp))
            Text(kind.label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            ShellIcon(
                Res.drawable.ic_add,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun Key.drawerWorkspaceIndex(): Int? = when (this) {
    Key.One -> 0
    Key.Two -> 1
    Key.Three -> 2
    Key.Four -> 3
    Key.Five -> 4
    Key.Six -> 5
    else -> null
}

/** Workspace number on a thumbnail; the top drawer shows the workspaces themselves. */
@Composable
private fun WorkspaceBadge(number: Int, modifier: Modifier = Modifier) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = modifier,
    ) {
        Text(
            "$number",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 5.dp),
        )
    }
}

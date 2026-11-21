package uk.yurin.kons.shell.chrome

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_minimize
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot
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

private val LeftDrawerWidth = 336.dp

/**
 * Left window list.
 *
 * Closed: a 12dp left-edge gesture strip surrounds the resident pill. The same
 * surface expands into a floating Material 3 window list, with live thumbnails
 * and workspace numbers. Dragging a row up to the top edge opens the top drawer,
 * whose workspace cards are the drop targets.
 *
 * The keyboard target is a window identity, not a list position, so rows that
 * move never hand activation to a different window. Focus follows the target
 * only on open and on target invalidation, leaving child buttons in control of
 * their own keys.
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
    val galleryKinds = applets.enabledApplets
    val rowFocusRequesters = remember { mutableStateMapOf<WindowId, FocusRequester>() }
    val rowBringIntoView = remember { mutableStateMapOf<WindowId, BringIntoViewRequester>() }
    val galleryFocusRequesters = remember { mutableStateMapOf<String, FocusRequester>() }
    val galleryBringIntoView = remember { mutableStateMapOf<String, BringIntoViewRequester>() }
    val emptyFocusRequester = remember { FocusRequester() }
    val drawerScroll = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()

    fun defaultTarget(): WindowId? =
        (windows.firstOrNull { wm.slotId(it.id) == wm.focusedSlot } ?: windows.firstOrNull())?.id

    LaunchedEffect(open) {
        if (open) {
            focusedGalleryId = null
            keyboardTargetWindowId = defaultTarget()
        }
    }
    LaunchedEffect(windows) {
        val current = keyboardTargetWindowId
        if (current != null && windows.any { it.id == current }) return@LaunchedEffect
        keyboardTargetWindowId = defaultTarget()
    }
    LaunchedEffect(galleryKinds, focusedGalleryId) {
        val current = focusedGalleryId ?: return@LaunchedEffect
        if (galleryKinds.none { it.id == current }) focusedGalleryId = null
    }

    fun moveSelection(delta: Int): Boolean {
        val galleryId = focusedGalleryId
        if (galleryId != null) {
            val idx = galleryKinds.indexOfFirst { it.id == galleryId }
            if (idx < 0) {
                focusedGalleryId = null
                return false
            }
            val next = idx + delta
            when {
                next in galleryKinds.indices -> focusedGalleryId = galleryKinds[next].id
                delta > 0 -> {
                    focusedGalleryId = null
                    keyboardTargetWindowId = windows.firstOrNull()?.id
                }
            }
            return true
        }
        if (windows.isEmpty()) {
            if (delta < 0 && galleryKinds.isNotEmpty()) {
                focusedGalleryId = galleryKinds.last().id
                return true
            }
            return false
        }
        val current = windows.indexOfFirst { it.id == keyboardTargetWindowId }
            .let { if (it < 0) 0 else it }
        val next = current + delta
        if (next < 0 && galleryKinds.isNotEmpty()) {
            focusedGalleryId = galleryKinds.last().id
            return true
        }
        val target = next.coerceIn(0, windows.lastIndex)
        keyboardTargetWindowId = windows[target].id
        return true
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
        LaunchedEffect(interactive, focusedGalleryId, keyboardTargetWindowId) {
            if (!interactive) return@LaunchedEffect
            val galleryTarget = focusedGalleryId
            if (galleryTarget != null) {
                withFrameNanos { }
                galleryFocusRequesters[galleryTarget]?.let { runCatching { it.requestFocus() } }
                galleryBringIntoView[galleryTarget]?.let { runCatching { it.bringIntoView() } }
                return@LaunchedEffect
            }
            val target = keyboardTargetWindowId ?: return@LaunchedEffect
            // Wait until the gate is open and the identity's row has been laid out.
            withFrameNanos { }
            rowFocusRequesters[target]?.let { runCatching { it.requestFocus() } }
            rowBringIntoView[target]?.let { runCatching { it.bringIntoView() } }
        }
        LaunchedEffect(interactive, windows.isEmpty(), focusedGalleryId) {
            if (!interactive || windows.isNotEmpty() || focusedGalleryId != null) return@LaunchedEffect
            withFrameNanos { }
            runCatching { emptyFocusRequester.requestFocus() }
        }
        Column(
            Modifier
                .fillMaxSize()
                .padding(12.dp)
                .keyboardScrollable(drawerScroll, coroutineScope)
                .verticalScroll(drawerScroll)
                .onKeyEvent { event ->
                    if (!interactive || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionUp -> moveSelection(-1)
                        Key.DirectionDown -> moveSelection(1)
                        Key.DirectionLeft -> if (focusedGalleryId != null) moveSelection(-1) else false
                        Key.DirectionRight -> if (focusedGalleryId != null) moveSelection(1) else false
                        Key.Escape -> {
                            onClose()
                            true
                        }
                        else -> false
                    }
                },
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
                                }
                            }
                            AppletGalleryChip(
                                kind = kind,
                                applets = applets,
                                drag = drag,
                                enabled = interactive,
                                focusRequester = chipRequester,
                                bringIntoViewRequester = chipBringIntoView,
                                onFocused = { focusedGalleryId = kind.id },
                                onPlace = onPlaceApplet,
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
                        selected = focusedGalleryId == null && keyboardTargetWindowId == window.id,
                        focusRequester = requester,
                        bringIntoViewRequester = bringIntoView,
                        onFocused = {
                            focusedGalleryId = null
                            keyboardTargetWindowId = window.id
                        },
                        onActivated = onClose,
                        onMoveToWorkspace = onMoveSlotToWorkspace,
                    )
                }
            }
            if (windows.isEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(emptyFocusRequester)
                        .shellFocusHighlight(shape = MaterialTheme.shapes.medium)
                        .focusable(),
                ) {
                    Text(
                        text = "No open windows",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp),
                    )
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
    selected: Boolean,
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
    val rowColor by animateColorAsState(
        targetValue = when {
            focused -> MaterialTheme.colorScheme.secondaryContainer
            onActiveWorkspace -> MaterialTheme.colorScheme.surfaceContainerHigh
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        animationSpec = tween(180),
        label = "windowRowColor",
    )
    val contentColor by animateColorAsState(
        targetValue = if (focused) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = tween(180),
        label = "windowRowContentColor",
    )
    val supportingColor by animateColorAsState(
        targetValue = if (focused) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(180),
        label = "windowRowSupportingColor",
    )
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = rowColor,
        contentColor = contentColor,
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords = it }
            .focusRequester(focusRequester)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val unmodified = !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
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
    applets: AppletHost,
    drag: ShellDragState,
    enabled: Boolean,
    focusRequester: FocusRequester,
    bringIntoViewRequester: BringIntoViewRequester,
    onFocused: () -> Unit,
    onPlace: (AppletSpec<*>, WorkspaceId?) -> Unit,
) {
    var coordinates by remember(kind) { mutableStateOf<LayoutCoordinates?>(null) }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .onGloballyPositioned { coordinates = it }
            .focusRequester(focusRequester)
            .shellFocusHighlight(shape = MaterialTheme.shapes.medium)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .bringIntoViewRequester(bringIntoViewRequester)
            .onPressDragOrClick(
                enabled = enabled,
                onClickLabel = "Place ${kind.label} in the active workspace",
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
            Text(kind.label, style = MaterialTheme.typography.titleSmall, maxLines = 1)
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

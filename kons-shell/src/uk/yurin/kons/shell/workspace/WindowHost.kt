package uk.yurin.kons.shell.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.layout.LayoutConstraintException
import uk.yurin.kons.layout.SlotLayout
import uk.yurin.kons.layout.SlotPlan
import uk.yurin.kons.window.DragPhase
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowConfiguration
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowRequest
import uk.yurin.kons.window.WindowRequestHandler
import uk.yurin.kons.window.WindowSizing
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.window.WindowState
import uk.yurin.kons.shell.applets.AppletSlotContent
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.interaction.SlotActionsMenu
import uk.yurin.kons.shell.interaction.slotDragHandle
import uk.yurin.kons.shell.launcher.ShellLaunchContent
import uk.yurin.kons.shell.launcher.ShellLaunchPhase
import uk.yurin.kons.shell.presentation.SlotAppearanceController
import uk.yurin.kons.shell.presentation.SlotExitOverlay
import uk.yurin.kons.shell.presentation.SlotSurface
import uk.yurin.kons.shell.presentation.rememberSlotAppearanceController
import uk.yurin.kons.shell.window.WindowDecorator
import uk.yurin.kons.shell.window.windowInitial

internal data class DisplayedWorkspace(
    val serial: Long,
    val activeWorkspaceId: WorkspaceId,
    val fullscreen: Boolean,
    val ids: List<SlotId>,
    val bounds: Map<SlotId, IntRect>,
)

internal data class PlacedFrame(val serial: Long, val activeWorkspaceId: WorkspaceId, val ids: List<SlotId>)

internal class WorkspaceLayoutCoordinator(private val wm: WindowManagerState) {
    val placedFrames = Channel<PlacedFrame>(Channel.CONFLATED)
    private var serial = 0L
    var displayed: DisplayedWorkspace? = null
        private set

    fun displayedRect(id: SlotId): IntRect? = displayed?.bounds?.get(id)
    fun isDisplayed(id: SlotId): Boolean = displayed?.ids?.contains(id) == true
    fun displayedIds(): List<SlotId> = displayed?.ids.orEmpty()

    fun activeOffers(
        render: WorkspaceRenderRecord,
        children: Map<SlotId, Measurable>,
        area: DpSize,
        density: androidx.compose.ui.unit.Density,
    ): Map<SlotId, IntRect> {
        val available = render.slots.filter { it in children }
        if (available.isEmpty() || area.width <= 0.dp || area.height <= 0.dp) return emptyMap()
        val special = render.fullscreenSlot ?: render.maximizedSlot
        if (special != null && special in available) return mapOf(special to area.toIntRect(density))
        val plan = render.activeLayout.planSlots(
            available.map { children.getValue(it) }, area, render.windowGap, density,
        )
        if (plan !is SlotPlan.Ready) return emptyMap()
        return available.mapIndexed { index, id -> id to plan.rects[index] }.toMap()
    }

    fun measureWorkspace(
        scope: MeasureScope,
        measurables: List<Measurable>,
        constraints: Constraints,
        slotOrder: List<SlotId>,
        area: DpSize,
        render: WorkspaceRenderRecord,
        density: androidx.compose.ui.unit.Density,
    ): MeasureResult = with(scope) {
        if (!constraints.hasBoundedWidth || !constraints.hasBoundedHeight) {
            throw LayoutConstraintException("Workspace layouts require bounded constraints")
        }
        val bySlot = if (slotOrder.size == measurables.size) {
            slotOrder.mapIndexed { index, id -> id to measurables[index] }.toMap()
        } else emptyMap()
        val offers = activeOffers(render, bySlot, area, density)
        val measured = offers.mapNotNull { (id, offer) ->
            if (offer.width <= 0 || offer.height <= 0) null else {
                Triple(id, offer, bySlot.getValue(id).measure(Constraints(maxWidth = offer.width, maxHeight = offer.height)))
            }
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            val bounds = LinkedHashMap<SlotId, IntRect>(measured.size)
            for ((id, offer, child) in measured) {
                child.place(offer.left, offer.top)
                if (child.width > 0 && child.height > 0) {
                    bounds[id] = IntRect(offer.left, offer.top, offer.left + child.width, offer.top + child.height)
                }
            }
            val ids = bounds.keys.toList()
            serial++
            displayed = DisplayedWorkspace(serial, render.activeWorkspaceId, render.fullscreen, ids, bounds)
            placedFrames.trySend(PlacedFrame(serial, render.activeWorkspaceId, ids))
        }
    }

    suspend fun consumePlacedFrames(
        onPlaced: (List<SlotId>) -> Unit,
        canRequestFocus: () -> Boolean,
        requestFocus: (SlotId) -> Unit,
    ) {
        for (frame in placedFrames) {
            withFrameNanos { }
            val current = displayed ?: continue
            if (current.serial != frame.serial || wm.activeWorkspaceId != current.activeWorkspaceId) continue
            val eligible = workspaceRenderRecord(wm).slots
            if (current.ids.any { it !in eligible }) continue
            onPlaced(current.ids)
            if (canRequestFocus()) wm.consumeSlotFocusRequest(current.ids)?.let(requestFocus)
        }
    }
}

/** All bound mapped windows stay composed exactly once; only the resolved group is placed. */
@Composable
internal fun <S> WorkspaceArea(
    wm: WindowManagerState,
    previewMenuWindow: WindowId?,
    launcher: LauncherSpec<S>,
    launcherState: S,
    modifier: Modifier = Modifier,
    drag: ShellDragState = remember { ShellDragState() },
    applets: AppletHost,
    keybinds: KeybindHost? = null,
    launches: Map<SlotId, ShellLaunchPhase> = emptyMap(),
    onPickApp: (SlotId, DesktopApp) -> Unit = { _, _ -> },
    onOpenApplets: () -> Unit = {},
    onDismissLaunch: (SlotId) -> Unit = {},
    onMoveSlotToWorkspace: (SlotId, WorkspaceId) -> Boolean = wm::moveSlotToWorkspace,
    overlayOpen: Boolean = false,
    onPlacedWindows: (List<WindowId>) -> Unit = {},
    launcherHost: LauncherHost<*>? = null,
) {
    val windowFlow = LocalWindows.current
    val windows by windowFlow.collectAsState()
    val coordinator = remember(wm) { WorkspaceLayoutCoordinator(wm) }
    val appearance = rememberSlotAppearanceController()
    val focusTargets = remember { mutableMapOf<SlotId, () -> Unit>() }
    val latestPlaced by rememberUpdatedState(onPlacedWindows)
    val invalid = windows.filterNot { it.hasValidHints() }.mapTo(HashSet()) { it.id }
    val render = workspaceRenderRecord(wm, invalid)
    val latestRender by rememberUpdatedState(render)
    val byWindow = windows.associateBy { it.id }
    val entries = wm.workspaces.flatMap { workspace ->
        workspace.slots.mapNotNull { entry ->
            val content = entry.content
            if (content is WorkspaceContent.Window && content.windowId !in byWindow) null else workspace.id to entry
        }
    }
    val switchTransition = wm.animatingWorkspaceSwitch
    appearance.pendingEnterDirection = if (switchTransition?.toWorkspaceId == render.activeWorkspaceId) {
        switchTransition.direction
    } else {
        0
    }
    val latestOverlayOpen by rememberUpdatedState(overlayOpen)
    LaunchedEffect(coordinator, appearance) {
        var notifiedWorkspace: WorkspaceId? = null
        var notifiedSlots: List<SlotId>? = null
        var notifiedWindows: List<WindowId>? = null
        coordinator.consumePlacedFrames(
            onPlaced = { ids ->
                if (notifiedWorkspace != wm.activeWorkspaceId || notifiedSlots != ids) {
                    val previousWorkspace = notifiedWorkspace
                    notifiedWorkspace = wm.activeWorkspaceId
                    notifiedSlots = ids
                    val switchDir = if (previousWorkspace != null && previousWorkspace != wm.activeWorkspaceId) {
                        wm.animatingWorkspaceSwitch?.direction ?: 0
                    } else {
                        0
                    }
                    appearance.reconcile(wm.activeWorkspaceId, ids.toSet(), switchDir)
                }
                val nativeIds = ids.mapNotNull { (wm.entry(it)?.content as? WorkspaceContent.Window)?.windowId }
                if (notifiedWindows != nativeIds) {
                    notifiedWindows = nativeIds
                    latestPlaced(nativeIds)
                }
            },
            canRequestFocus = { !latestOverlayOpen },
            requestFocus = { id -> focusTargets[id]?.invoke() },
        )
    }
    LaunchedEffect(wm.slotFocusRequest?.serial, render.activeWorkspaceId, overlayOpen) {
        if (overlayOpen || wm.slotFocusRequest == null) return@LaunchedEffect
        withFrameNanos { }
        if (latestOverlayOpen) return@LaunchedEffect
        val placed = coordinator.displayed ?: return@LaunchedEffect
        if (placed.activeWorkspaceId != wm.activeWorkspaceId || placed.ids.any { it !in latestRender.slots }) return@LaunchedEffect
        wm.consumeSlotFocusRequest(placed.ids)?.let { focusTargets[it]?.invoke() }
    }
    // A tiling focus change without an explicit request still owns keyboard focus: deliver it to
    // the successor the WM picked (closed, minimized or relocated slot) once the slot is current.
    LaunchedEffect(wm.focusedSlot, render.activeWorkspaceId) {
        val id = wm.focusedSlot ?: return@LaunchedEffect
        if (wm.slotFocusRequest != null) return@LaunchedEffect
        withFrameNanos { }
        if (latestOverlayOpen || wm.focusedSlot != id || wm.slotFocusRequest != null) return@LaunchedEffect
        if (id in latestRender.slots) focusTargets[id]?.invoke()
    }
    val nativeFocused = windows.firstOrNull { it.isFocused && it.isAlive && it.isMapped }?.id
    LaunchedEffect(nativeFocused, overlayOpen) {
        val id = nativeFocused?.let(wm::slotId) ?: return@LaunchedEffect
        if (wm.slotFocusRequest == null && id in latestRender.slots && !overlayOpen) {
            wm.focusSlot(id, requestFocus = false)
        }
    }
    BoxWithConstraints(modifier) {
        val pad = if (render.fullscreen) 0.dp else render.windowGap.coerceAtLeast(0.dp)
        val width = (maxWidth - pad * 2).coerceAtLeast(0.dp)
        val height = (maxHeight - pad * 2).coerceAtLeast(0.dp)
        val area = DpSize(width, height)
        SideEffect { wm.updateViewport(area) }
        val order = entries.map { it.second.id }
        // A replacement keeps the ID and size, but its new leaf still needs a placed-frame acknowledgement.
        val policy = remember(coordinator, render, entries) { WorkspaceSlotMeasurePolicy(coordinator, render, order) }
        SlotLayout(
            Modifier.offset(pad, pad).size(width, height).clipToBounds()
                .onGloballyPositioned { appearance.viewportCoordinates = it },
            policy,
        ) {
            for ((workspaceId, entry) in entries) {
                key(entry.id) {
                    slot {
                        WorkspaceEntrySurface(
                            entry, workspaceId, wm, render, coordinator, appearance, area, drag,
                            byWindow, previewMenuWindow, launcher, launcherState, applets, keybinds, launches,
                            onPickApp, onOpenApplets, onDismissLaunch,
                            onMoveSlotToWorkspace, overlayOpen, focusTargets, launcherHost,
                        )
                    }
                }
            }
        }
        SlotExitOverlay(appearance, render.activeWorkspaceId, Modifier.offset(pad, pad).size(width, height).clipToBounds())
        FocusTransitionIndicator(wm)
        WorkspaceSwitchIndicator(wm)
    }
}

@Composable
private fun <S> WorkspaceEntrySurface(
    entry: WorkspaceEntry,
    workspaceId: WorkspaceId,
    wm: WindowManagerState,
    render: WorkspaceRenderRecord,
    coordinator: WorkspaceLayoutCoordinator,
    appearance: SlotAppearanceController,
    area: DpSize,
    drag: ShellDragState,
    windows: Map<WindowId, WindowSlot>,
    previewMenuWindow: WindowId?,
    launcher: LauncherSpec<S>,
    launcherState: S,
    applets: AppletHost,
    keybinds: KeybindHost?,
    launches: Map<SlotId, ShellLaunchPhase>,
    onPickApp: (SlotId, DesktopApp) -> Unit,
    onOpenApplets: () -> Unit,
    onDismissLaunch: (SlotId) -> Unit,
    onMoveToWorkspace: (SlotId, WorkspaceId) -> Boolean,
    overlayOpen: Boolean,
    focusTargets: MutableMap<SlotId, () -> Unit>,
    launcherHost: LauncherHost<*>? = null,
) {
    val id = entry.id
    val content = wm.entry(id)?.content ?: entry.content
    val window = (content as? WorkspaceContent.Window)?.let { windows[it.windowId] }
    val phase = if (content == WorkspaceContent.Launcher) requireNotNull(launches[id]) { "Missing ShellLaunchPhase for launcher slot $id" } else null
    val visible = workspaceId == render.activeWorkspaceId && id in render.slots
    val focused = wm.focusedSlot == id && !overlayOpen
    val rootRequester = remember(id) { FocusRequester() }
    val searchRequester = remember(id) { FocusRequester() }
    val latestWindow by rememberUpdatedState(window)
    val latestPhase by rememberUpdatedState(phase)
    val latestOverlayOpen by rememberUpdatedState(overlayOpen)
    val latestVisible by rememberUpdatedState(visible)
    SideEffect {
        focusTargets[id] = focus@{
            if (latestOverlayOpen || !latestVisible || !coordinator.isDisplayed(id)) return@focus
            val targetWindow = latestWindow
            if (targetWindow != null) {
                if (targetWindow.isAlive && targetWindow.isMapped) targetWindow.requestFocus()
            } else {
                val target = if (latestPhase == ShellLaunchPhase.Browsing) searchRequester else rootRequester
                target.requestFocus()
            }
        }
    }
    DisposableEffect(id) { onDispose { focusTargets.remove(id) } }
    val windowPinned = if (window != null) remember(id) { mutableStateOf(false) } else null
    val preview = window?.id == previewMenuWindow && previewMenuWindow != null
    LaunchedEffect(preview) { if (preview) windowPinned?.value = true }
    LaunchedEffect(focused) { if (!focused) windowPinned?.value = false }
    // When the search field disappears, keep the same slot's keyboard route alive.
    LaunchedEffect(phase) {
        if (phase != null && phase != ShellLaunchPhase.Browsing && focused) rootRequester.requestFocus()
    }
    val density = LocalDensity.current
    var accumulated by remember(id) { mutableStateOf(Offset.Zero) }
    var handedOff by remember(id) { mutableStateOf(false) }
    val special = render.fullscreenSlot == id || render.maximizedSlot == id
    fun move(phase: DragPhase, delta: Offset, root: Offset) {
        if (handedOff) {
            when (phase) {
                DragPhase.Update -> if (root.isSpecified) drag.update(root)
                DragPhase.End -> { handedOff = false; drag.end()?.let { onMoveToWorkspace(id, it) } }
                DragPhase.Cancel -> { handedOff = false; drag.cancel() }
                DragPhase.Start -> Unit
            }
            return
        }
        if (phase == DragPhase.Update && root.isSpecified && root.y < with(density) { 10.dp.toPx() } &&
            delta.y < 0 && abs(delta.y) >= abs(delta.x)
        ) {
            accumulated = Offset.Zero
            handedOff = true
            drag.startSlot(id, root)
            return
        }
        when (phase) {
            DragPhase.Start -> accumulated = Offset.Zero
            DragPhase.Update -> if (!special) {
                accumulated += delta
                val primary = if (abs(accumulated.x) > abs(accumulated.y)) accumulated.x else accumulated.y
                if (abs(primary) >= with(density) { 48.dp.toPx() }) {
                    wm.moveSlotInOrder(id, if (primary < 0) -1 else 1)
                    accumulated = Offset.Zero
                }
            }
            DragPhase.End, DragPhase.Cancel -> accumulated = Offset.Zero
        }
    }
    fun close() {
        when (content) {
            is WorkspaceContent.Window -> window?.requestClose()
            is WorkspaceContent.Applet -> wm.removeSlot(id)
            WorkspaceContent.Launcher -> onDismissLaunch(id)
        }
    }
    val title = when (content) {
        is WorkspaceContent.Window -> window!!.title.ifEmpty { window.appId ?: "Window" }
        is WorkspaceContent.Applet -> content.kind.label
        WorkspaceContent.Launcher -> when (phase) {
            is ShellLaunchPhase.Launching -> phase.app.name
            is ShellLaunchPhase.Failed -> phase.app.name
            else -> launcherHost?.activeLabel ?: launcher.label
        }
    }
    val contentKey: Any = when (content) {
        WorkspaceContent.Launcher -> requireNotNull(phase)::class
        else -> content
    }
    val contentDragHandle = if (window == null) {
        Modifier.slotDragHandle(
            onFocus = { wm.focusSlot(id) },
            onMove = { phase, delta, root -> move(phase, delta, root) },
            onClickLabel = if (content is WorkspaceContent.Applet) "Open $title" else "Focus $title",
            onClick = { if (content is WorkspaceContent.Applet) onOpenApplets() else wm.focusSlot(id) },
        ).semantics {
            customActions = listOf(
                CustomAccessibilityAction("Move earlier") { wm.moveSlotInOrder(id, -1) },
                CustomAccessibilityAction("Move later") { wm.moveSlotInOrder(id, 1) },
            )
        }
    } else Modifier
    @Composable
    fun contentActions() {
        if (visible && !overlayOpen) {
            SlotActionsMenu(
                title = title, maximized = render.maximizedSlot == id,
                fullscreen = render.fullscreenSlot == id, workspaceId = workspaceId,
                workspaces = wm.workspaces, onMaximizedChange = { wm.setMaximized(id, it) },
                onFullscreenChange = { wm.setFullscreen(id, it) },
                onMoveToWorkspace = { onMoveToWorkspace(id, it) },
                keybinds = keybinds,
            )
        }
    }
    val scrim = remember(id) { MutableInteractionSource() }
    SlotSurface(
        id, workspaceId, contentKey, visible, focused, render.fullscreenSlot == id,
        appearance,
        modifier = Modifier
            .testTag("workspace-slot-${id.value}")
            .pointerInput(id, visible, overlayOpen) {
                if (!visible || overlayOpen) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed && !it.previousPressed }) {
                            wm.focusSlot(id, requestFocus = false)
                        }
                    }
                }
            }
            .onFocusChanged { if (it.hasFocus && visible && !overlayOpen) wm.focusSlot(id, requestFocus = false) }
            .focusRequester(rootRequester).focusTarget()
            .onPreviewKeyEvent { event ->
                if (windowPinned?.value == true && event.key == Key.Escape) {
                    if (event.type == KeyEventType.KeyDown) windowPinned.value = false
                    true
                } else if (phase != null && phase != ShellLaunchPhase.Browsing && event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                    close(); true
                } else false
            },
        overlay = {
            if (window != null) {
                val pinned = requireNotNull(windowPinned)
                if (pinned.value) Box(Modifier.matchParentSize().clickable(scrim, indication = null) { pinned.value = false })
                WindowDecorator(
                    title = title, focused = focused, maximized = render.maximizedSlot == id,
                    fullscreen = render.fullscreenSlot == id, workspaceId = workspaceId, workspaces = wm.workspaces,
                    pinned = pinned.value, onPinnedChange = { pinned.value = it }, onFocus = { wm.focusSlot(id) },
                    onMove = { phase, delta, root -> move(phase, delta, root) }, onClose = { close() },
                    onMaximizedChange = { wm.setMaximized(id, it) }, onFullscreenChange = { wm.setFullscreen(id, it) },
                    onMoveToWorkspace = { onMoveToWorkspace(id, it) },
                    badge = { Text(windowInitial(window), style = MaterialTheme.typography.labelLarge) },
                    onMinimize = { wm.minimize(window.id) },
                    keybinds = keybinds,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp).semantics {
                        customActions = listOf(
                            CustomAccessibilityAction("Move earlier") { wm.moveSlotInOrder(id, -1) },
                            CustomAccessibilityAction("Move later") { wm.moveSlotInOrder(id, 1) },
                        )
                    },
                )
            }
        },
    ) {
        when (content) {
            is WorkspaceContent.Window -> {
                val native = requireNotNull(window)
                val handler: WindowRequestHandler = { request ->
                    when (request) {
                        is WindowRequest.Move -> { move(request.phase, request.delta, Offset.Unspecified); true }
                        is WindowRequest.Maximize -> { wm.setMaximized(id, request.enabled); false }
                        is WindowRequest.Fullscreen -> { wm.setFullscreen(id, request.enabled); false }
                        WindowRequest.Minimize -> { wm.minimize(native.id); false }
                        is WindowRequest.Resize -> false
                    }
                }
                native(
                    state = WindowState(
                        sizing = if (special || !render.activeLayout.respectWindowHintsInTiledSlot) WindowSizing.LayoutBounds else WindowSizing.RespectHints,
                        configuration = WindowConfiguration(
                            maximized = wm.maximizedSlot == id, fullscreen = wm.fullscreenSlot == id,
                            tiled = !special,
                        ),
                    ), onRequest = handler,
                )
            }
            is WorkspaceContent.Applet -> AppletSlotContent(
                kind = content.kind, applets = applets, dragHandle = contentDragHandle,
                onOpen = { wm.focusSlot(id, requestFocus = false); onOpenApplets() },
                onRemove = { wm.removeSlot(id) },
                actions = { contentActions() },
                modifier = Modifier.fillMaxSize().then(ShellContentSizing),
            ) { cellModifier ->
                applets.RenderFull(content.kind, cellModifier)
            }
            WorkspaceContent.Launcher -> {
                ShellLaunchContent(
                    slotId = id, phase = requireNotNull(phase), launcher = launcher, launcherState = launcherState,
                    searchFocusRequester = searchRequester, onSelect = onPickApp,
                    onDismiss = onDismissLaunch,
                    modifier = Modifier.fillMaxSize().then(ShellContentSizing),
                    dragHandle = contentDragHandle, actions = { contentActions() },
                    launcherHost = launcherHost,
                )
            }
        }
    }
}

internal class WorkspaceSlotMeasurePolicy(
    private val coordinator: WorkspaceLayoutCoordinator,
    private val render: WorkspaceRenderRecord,
    private val slotOrder: List<SlotId>,
) : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult =
        coordinator.measureWorkspace(this, measurables, constraints, slotOrder,
            DpSize(constraints.maxWidth.toDp(), constraints.maxHeight.toDp()), render, this)

    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>, height: Int): Int = boundedRequired()
    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>, width: Int): Int = boundedRequired()
    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>, height: Int): Int = boundedRequired()
    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>, width: Int): Int = boundedRequired()
    private fun boundedRequired(): Nothing = throw LayoutConstraintException("Workspace layouts require bounded constraints")
}

private fun DpSize.toIntRect(density: androidx.compose.ui.unit.Density): IntRect =
    IntRect(0, 0, with(density) { width.roundToPx() }, with(density) { height.roundToPx() })

private fun IntRect.toDpRect(density: androidx.compose.ui.unit.Density): DpRect = with(density) {
    DpRect(left.toDp(), top.toDp(), right.toDp(), bottom.toDp())
}

/** Shell content fills its offer and has no client minimum or intrinsic natural size. */
private object ShellContentSizing : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val child = measurable.measure(constraints)
        return layout(child.width, child.height) { child.place(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int = 0
    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int = 0
    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int = 0
    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int = 0
}

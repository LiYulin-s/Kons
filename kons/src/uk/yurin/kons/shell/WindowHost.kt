package uk.yurin.kons.shell

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.window.DragPhase
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowConfiguration
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowRequest
import uk.yurin.kons.window.WindowRequestHandler
import uk.yurin.kons.window.WindowSizing
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.window.WindowState

/**
 * Immutable snapshot of the active workspace presentation, captured during
 * composition. The measure policy and every [WindowCell] read this same value,
 * so measurement can never mix a newer WM flag with older geometry.
 */
internal data class WorkspaceRenderRecord(
    val activeWorkspaceId: WorkspaceId,
    val slots: List<WorkspaceSlot>,
    val layout: Layout,
    val floatRects: Map<WindowId, DpRect>,
    val minimized: Set<WindowId>,
    val maximizedWindow: WindowId?,
    val fullscreenWindow: WindowId?,
    val windowGap: Dp,
    val presentWindows: Set<WindowId>,
    val fullscreen: Boolean,
    val invalidHints: Set<WindowId> = emptySet(),
) {
    val activeWindows: List<WindowId> get() = slots.mapNotNull { (it as? WorkspaceSlot.Window)?.id }
}

internal data class DisplayedWorkspace(
    val serial: Long,
    val activeWorkspaceId: WorkspaceId,
    val fullscreen: Boolean,
    val ids: List<WindowId>,
    val bounds: Map<WindowId, IntRect>,
)

internal data class PlacedFrame(
    val serial: Long,
    val activeWorkspaceId: WorkspaceId,
    val ids: List<WindowId>,
)

/**
 * Final Float offers produced by the layout for one active workspace. [basedOn]
 * records the saved rect each offer was computed from (null = no saved rect), so
 * an effect can reject a plan superseded by a drag or workspace switch.
 */
internal data class FloatOfferPlan(
    val workspaceId: WorkspaceId,
    val offers: Map<WindowId, DpRect>,
    val basedOn: Map<WindowId, DpRect?>,
)

/**
 * Host coordination only: one stable slot per mapped window, actual placement of
 * the active group, and acknowledgement of the frames that were really placed.
 * Per-layout conflict policy lives in the layouts and the native leaf; this host
 * never relocates or rejects a workspace on the client's behalf.
 */
internal class WorkspaceLayoutCoordinator(private val wm: WindowManagerState) {
    val placedFrames = Channel<PlacedFrame>(Channel.CONFLATED)
    val floatPlans = Channel<FloatOfferPlan>(Channel.CONFLATED)

    private var serial = 0L
    private var displayed: DisplayedWorkspace? = null

    fun displayedRect(id: WindowId): IntRect? = displayed?.bounds?.get(id)

    fun isDisplayed(id: WindowId): Boolean = displayed?.ids?.contains(id) == true

    fun displayedIds(): List<WindowId> = displayed?.ids.orEmpty()

    /**
     * Resolves the active group's offers. Exactly one presentation is measured:
     * a fullscreen or maximized window owns the whole viewport, otherwise the
     * active workspace's own layout computes one rectangle per active window.
     */
    fun activeOffers(
        render: WorkspaceRenderRecord,
        children: Map<WorkspaceSlot, Measurable>,
        area: DpSize,
        density: androidx.compose.ui.unit.Density,
    ): Map<WorkspaceSlot, IntRect> {
        val available = render.slots.filter { slot ->
            when (slot) {
                is WorkspaceSlot.Window -> slot.id in render.presentWindows &&
                    slot.id !in render.minimized &&
                    slot.id !in render.invalidHints &&
                    children[slot] != null
                is WorkspaceSlot.Applet, is WorkspaceSlot.Launcher -> children[slot] != null
            }
        }
        if (available.isEmpty()) return emptyMap()
        val special = specialWindow(render, available.mapNotNull { (it as? WorkspaceSlot.Window)?.id })
        if (special != null) {
            return mapOf(WorkspaceSlot.Window(special) to area.toIntRect(density))
        }
        val plan = planSlots(
            layout = render.layout,
            children = available.map { children.getValue(it) },
            area = area,
            gap = render.windowGap,
            density = density,
            floatPlacement = { index, slotArea ->
                val window = available.getOrNull(index) as? WorkspaceSlot.Window
                window?.let { render.floatRects[it.id] } ?: defaultFloatRect(index, slotArea)
            },
        )
        // Rejected is invalid physical geometry (zero viewport, huge gap or
        // non-converging intrinsic expansion), not a client-minimum conflict.
        // Place nothing; the next state/layout change may restore a valid area.
        if (plan !is SlotPlan.Ready) return emptyMap()
        return available.mapIndexed { index, slot -> slot to plan.rects[index] }.toMap()
    }

    private fun specialWindow(render: WorkspaceRenderRecord, available: List<WindowId>): WindowId? {
        val fullscreen = render.fullscreenWindow
        if (fullscreen != null && fullscreen in available) return fullscreen
        val maximized = render.maximizedWindow
        if (maximized != null && maximized in available) return maximized
        return null
    }

    fun measureWorkspace(
        scope: MeasureScope,
        measurables: List<Measurable>,
        constraints: Constraints,
        slotOrder: List<WorkspaceSlot>,
        area: DpSize,
        render: WorkspaceRenderRecord,
        density: androidx.compose.ui.unit.Density,
    ): MeasureResult = with(scope) {
        if (!constraints.hasBoundedWidth || !constraints.hasBoundedHeight) {
            throw LayoutConstraintException("Workspace layouts require bounded constraints")
        }
        if (measurables.size != slotOrder.size) {
            return@with layout(constraints.maxWidth, constraints.maxHeight) {}
        }
        val bySlot = LinkedHashMap<WorkspaceSlot, Measurable>(slotOrder.size)
        slotOrder.forEachIndexed { index, slot -> bySlot[slot] = measurables[index] }
        val offers = activeOffers(render, bySlot, area, density)
        val windowOffers = offers.filterKeys { it is WorkspaceSlot.Window }
        if (render.layout is Layout.Float &&
            specialWindow(render, windowOffers.keys.mapNotNull { (it as WorkspaceSlot.Window).id }) == null &&
            windowOffers.isNotEmpty()
        ) {
            val basedOn = windowOffers.keys.associate { slot ->
                val id = (slot as WorkspaceSlot.Window).id
                id to render.floatRects[id]
            }
            val planned = windowOffers.mapKeys { (it.key as WorkspaceSlot.Window).id }.mapValues { (_, offer) ->
                with(density) {
                    DpRect(
                        offer.left.toDp(),
                        offer.top.toDp(),
                        offer.right.toDp(),
                        offer.bottom.toDp(),
                    )
                }
            }
            floatPlans.trySend(FloatOfferPlan(render.activeWorkspaceId, planned, basedOn))
        }
        val selected = LinkedHashMap<WorkspaceSlot, Measurable>(offers.size)
        for ((slot, offer) in offers) {
            if (offer.width <= 0 || offer.height <= 0) continue
            selected[slot] = bySlot[slot] ?: continue
        }
        val placeables = ArrayList<Pair<IntRect, Placeable>>(selected.size)
        for ((slot, child) in selected) {
            val offer = offers.getValue(slot)
            placeables += offer to child.measure(Constraints(maxWidth = offer.width, maxHeight = offer.height))
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            val bounds = LinkedHashMap<WindowId, IntRect>()
            val placedIds = ArrayList<WindowId>(placeables.size)
            var index = 0
            for ((slot, _) in selected) {
                val (offer, placeable) = placeables[index++]
                placeable.place(offer.left, offer.top)
                if (placeable.width > 0 && placeable.height > 0 && slot is WorkspaceSlot.Window) {
                    bounds[slot.id] = IntRect(
                        offer.left,
                        offer.top,
                        offer.left + placeable.width,
                        offer.top + placeable.height,
                    )
                    placedIds += slot.id
                }
            }
            serial++
            displayed = DisplayedWorkspace(
                serial = serial,
                activeWorkspaceId = render.activeWorkspaceId,
                fullscreen = render.fullscreen,
                ids = placedIds,
                bounds = bounds,
            )
            placedFrames.trySend(PlacedFrame(serial, render.activeWorkspaceId, placedIds))
        }
    }

    suspend fun consumeFloatPlans() {
        for (plan in floatPlans) {
            if (wm.activeWorkspaceId != plan.workspaceId) continue
            if (wm.layout !is Layout.Float) continue
            val current = wm.floatRects
            val fresh = plan.basedOn.all { (id, base) ->
                if (base == null) current[id] == null else current[id] == base
            }
            if (!fresh) continue
            wm.rememberFloatRects(plan.workspaceId, plan.offers)
        }
    }

    suspend fun consumePlacedFrames(
        onPlaced: (List<WindowId>) -> Unit,
        requestFocus: (WindowId) -> Unit,
    ) {
        var notified: List<WindowId>? = null
        for (frame in placedFrames) {
            // The effect always runs against the frame after this one.
            withFrameNanos { }
            val current = displayed ?: continue
            if (current.serial != frame.serial) continue
            if (wm.activeWorkspaceId != current.activeWorkspaceId) continue
            val stillVisible = current.ids.filter { id ->
                id in wm.presentWindows &&
                    id !in wm.minimized &&
                    wm.workspaceOf(id) == current.activeWorkspaceId
            }
            if (stillVisible != current.ids) continue
            if (current.ids != notified) {
                notified = current.ids
                onPlaced(current.ids)
            }
            val focus = wm.consumeFocusAfterCommit(current.ids) ?: continue
            requestFocus(focus)
        }
    }
}

internal fun workspaceRenderRecord(
    wm: WindowManagerState,
    invalidHints: Set<WindowId> = emptySet(),
): WorkspaceRenderRecord {
    val activeId = wm.activeWorkspaceId
    val workspace = wm.workspaces.firstOrNull { it.id == activeId }
    val slots = workspace?.slots.orEmpty()
    val present = wm.presentWindows
    val minimized = wm.minimized
    val fullscreen = wm.fullscreenWindow
    return WorkspaceRenderRecord(
        activeWorkspaceId = activeId,
        slots = slots,
        layout = workspace?.layout ?: Layout.MainSub(),
        floatRects = workspace?.floatRects.orEmpty(),
        minimized = minimized,
        maximizedWindow = wm.maximizedWindow,
        fullscreenWindow = fullscreen,
        windowGap = wm.windowGap,
        presentWindows = present,
        fullscreen = fullscreen != null &&
            fullscreen in present &&
            fullscreen !in minimized &&
            fullscreen !in invalidHints &&
            workspace?.windows?.contains(fullscreen) == true,
        invalidHints = invalidHints,
    )
}

internal fun WindowSlot.hasValidHints(): Boolean =
    minSize.width >= 0 && minSize.height >= 0 &&
        maxSize.width >= 0 && maxSize.height >= 0 &&
        (maxSize.width == 0 || minSize.width <= maxSize.width) &&
        (maxSize.height == 0 || minSize.height <= maxSize.height)

@Composable
private fun rememberWorkspaceRender(
    wm: WindowManagerState,
    windows: List<WindowSlot>,
): WorkspaceRenderRecord {
    val activeId = wm.activeWorkspaceId
    val workspace = wm.workspaces.firstOrNull { it.id == activeId }
    val present = wm.presentWindows
    val minimized = wm.minimized
    val maximized = wm.maximizedWindow
    val fullscreen = wm.fullscreenWindow
    val gap = wm.windowGap
    val invalid = windows.filterNot { it.hasValidHints() }.mapTo(HashSet()) { it.id }
    return remember(workspace, present, minimized, maximized, fullscreen, gap, windows, invalid) {
        workspaceRenderRecord(wm, invalid)
    }
}

/**
 * The single full-root workspace surface. Every mapped window is composed once,
 * in inventory order and keyed by identity; only the active, non-minimized
 * group is measured and placed. With zero resident chrome, the viewport spans
 * the entire output inset only by [WorkspaceRenderRecord.windowGap] in ordinary
 * mode and `0.dp` in fullscreen mode.
 */
@Composable
internal fun WorkspaceArea(
    wm: WindowManagerState,
    previewMenuWindow: WindowId?,
    modifier: Modifier = Modifier,
    drag: ShellDragState = remember { ShellDragState() },
    applets: AppletHost? = null,
    launches: Map<Long, LauncherHost.State> = emptyMap(),
    catalog: AppCatalog? = null,
    iconLoader: AppIconLoader? = null,
    onPickApp: (DesktopApp) -> Unit = {},
    onOpenApplets: () -> Unit = {},
    onDismissLaunch: (Long) -> Unit = {},
    onPlacedWindows: (List<WindowId>) -> Unit = {},
) {
    val windowFlow = LocalWindows.current
    val windows by windowFlow.collectAsState()
    val coordinator = remember(wm) { WorkspaceLayoutCoordinator(wm) }
    val render = rememberWorkspaceRender(wm, windows)
    val latestPlaced by rememberUpdatedState(onPlacedWindows)
    val catalogOrNull = catalog

    LaunchedEffect(coordinator, windowFlow) {
        launch { coordinator.consumeFloatPlans() }
        coordinator.consumePlacedFrames(
            onPlaced = { latestPlaced(it) },
            requestFocus = { id ->
                windowFlow.value.firstOrNull { it.id == id && it.isAlive && it.isMapped }?.requestFocus()
            },
        )
    }
    val focusedActive = windowFlow.value.firstOrNull { window ->
        window.isFocused &&
            window.id in render.activeWindows &&
            window.id in render.presentWindows &&
            window.id !in render.minimized
    }?.id
    LaunchedEffect(focusedActive, render.activeWorkspaceId, render.layout) {
        if (focusedActive == null) return@LaunchedEffect
        withFrameNanos { }
        if (coordinator.isDisplayed(focusedActive)) wm.onWindowFocused(focusedActive)
    }

    BoxWithConstraints(modifier) {
        val outputWidth = maxWidth
        val outputHeight = maxHeight
        val pad = if (render.fullscreen) 0.dp else render.windowGap.coerceAtLeast(0.dp)
        val viewportWidth = (outputWidth - pad * 2).coerceAtLeast(0.dp)
        val viewportHeight = (outputHeight - pad * 2).coerceAtLeast(0.dp)
        SideEffect { wm.updateViewport(DpSize(viewportWidth, viewportHeight)) }
        val extraSlots = render.slots.filter {
            it is WorkspaceSlot.Applet || it is WorkspaceSlot.Launcher
        }
        val slotOrder = windows.map { WorkspaceSlot.Window(it.id) } + extraSlots
        val policy = remember(coordinator, render, windows, extraSlots, viewportWidth, viewportHeight) {
            WorkspaceSlotMeasurePolicy(
                coordinator = coordinator,
                render = render,
                slotOrder = slotOrder,
            )
        }
        SlotLayout(
            modifier = Modifier
                .offset(x = pad, y = pad)
                .size(viewportWidth, viewportHeight)
                .clipToBounds(),
            measurePolicy = policy,
        ) {
            windows.forEach { window ->
                key(window.id) {
                    slot {
                        WindowCell(
                            window = window,
                            wm = wm,
                            coordinator = coordinator,
                            render = render,
                            area = DpSize(viewportWidth, viewportHeight),
                            previewMenuWindow = previewMenuWindow,
                            drag = drag,
                        )
                    }
                }
            }
            extraSlots.forEach { extra ->
                when (extra) {
                    is WorkspaceSlot.Applet -> key("a:${extra.kind.name}:${extra.instance.value}") {
                        slot {
                            AppletCell(
                                slot = extra,
                                content = { cellModifier ->
                                    applets?.get(extra.kind)?.FullView(
                                        onChange = { next -> applets.update(next) },
                                        modifier = cellModifier,
                                    )
                                },
                                onOpen = onOpenApplets,
                                onMoveBy = { delta -> wm.moveSlotInOrder(extra, delta) },
                            )
                        }
                    }
                    is WorkspaceSlot.Launcher -> key("l:${extra.instance.value}") {
                        slot {
                            LauncherCell(
                                slot = extra,
                                state = launches[extra.instance.value],
                                catalog = catalogOrNull ?: AppCatalog(scanner = { emptyList() }, store = null),
                                iconLoader = iconLoader,
                                onPick = onPickApp,
                                onDismiss = { onDismissLaunch(extra.instance.value) },
                            )
                        }
                    }
                    is WorkspaceSlot.Window -> Unit
                }
            }
        }
        val hasVisibleWindow = render.slots.any { slot ->
            slot is WorkspaceSlot.Window &&
                slot.id in render.presentWindows &&
                slot.id !in render.minimized
        }
        if (!hasVisibleWindow && extraSlots.isEmpty()) {
            val activeName = wm.workspaces.firstOrNull { it.id == render.activeWorkspaceId }?.name ?: "Workspace"
            Box(
                Modifier
                    .offset(x = pad, y = pad)
                    .size(viewportWidth, viewportHeight)
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    tonalElevation = 2.dp,
                ) {
                    Row(
                        Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ShellIcon(render.layout.kind.icon, render.layout.label, tint = MaterialTheme.colorScheme.primary)
                        Text(activeName, style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
        FocusTransitionIndicator(wm)
    }
}

internal class WorkspaceSlotMeasurePolicy(
    private val coordinator: WorkspaceLayoutCoordinator,
    private val render: WorkspaceRenderRecord,
    private val slotOrder: List<WorkspaceSlot>,
) : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult =
        coordinator.measureWorkspace(
            scope = this,
            measurables = measurables,
            constraints = constraints,
            slotOrder = slotOrder,
            area = DpSize(constraints.maxWidth.toDp(), constraints.maxHeight.toDp()),
            render = render,
            density = this,
        )

    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.minIntrinsicWidth(
        measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>,
        height: Int,
    ): Int = throw LayoutConstraintException("Workspace layouts require bounded constraints")

    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.minIntrinsicHeight(
        measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>,
        width: Int,
    ): Int = throw LayoutConstraintException("Workspace layouts require bounded constraints")

    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.maxIntrinsicWidth(
        measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>,
        height: Int,
    ): Int = throw LayoutConstraintException("Workspace layouts require bounded constraints")

    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.maxIntrinsicHeight(
        measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>,
        width: Int,
    ): Int = throw LayoutConstraintException("Workspace layouts require bounded constraints")
}

private fun DpSize.toIntRect(density: androidx.compose.ui.unit.Density): IntRect =
    IntRect(0, 0, with(density) { width.roundToPx() }, with(density) { height.roundToPx() })

@Composable
internal fun WindowFrame(
    focused: Boolean,
    modifier: Modifier = Modifier,
    fullscreen: Boolean = false,
    overlay: @Composable BoxScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    val shape = if (fullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(16.dp)
    val frameModifier = if (fullscreen) modifier else modifier.shadow(8.dp, shape)
    Box(frameModifier, propagateMinConstraints = true) {
        content()
        if (!fullscreen) {
            Box(
                Modifier.matchParentSize().border(
                    width = if (focused) 1.5.dp else 1.dp,
                    color = if (focused) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    },
                    shape = shape,
                ),
            )
        }
        Box(Modifier.matchParentSize(), content = overlay)
    }
}

/**
 * Pointer band at the very top of the output where a window handle drag turns
 * into a move-to-workspace drag. Narrow, so moving a window near the top edge
 * still just moves it.
 */
private val WorkspaceHandoffEdge = 10.dp

@Composable
private fun WindowCell(
    window: WindowSlot,
    wm: WindowManagerState,
    coordinator: WorkspaceLayoutCoordinator,
    render: WorkspaceRenderRecord,
    area: DpSize,
    previewMenuWindow: WindowId?,
    drag: ShellDragState,
) {
    val density = LocalDensity.current
    val dragAccumulator = remember(window.id) { mutableStateOf(Offset.Zero) }
    val handedOff = remember(window.id) { mutableStateOf(false) }
    val isFloat = render.layout is Layout.Float

    fun handleMove(phase: DragPhase, delta: Offset) {
        when (phase) {
            DragPhase.Start -> {
                dragAccumulator.value = Offset.Zero
                if (isFloat) {
                    val index = render.activeWindows.indexOf(window.id).coerceAtLeast(0)
                    val actual = coordinator.displayedRect(window.id)
                    val baseline = if (actual != null) {
                        with(density) {
                            DpRect(
                                actual.left.toDp(),
                                actual.top.toDp(),
                                actual.right.toDp(),
                                actual.bottom.toDp(),
                            )
                        }
                    } else {
                        render.floatRects[window.id] ?: defaultFloatRect(index, area)
                    }
                    wm.beginFloatMove(window.id, baseline)
                }
            }
            DragPhase.Update -> {
                if (isFloat) {
                    wm.dragFloat(
                        window.id,
                        with(density) { delta.x.toDp() },
                        with(density) { delta.y.toDp() },
                        area,
                    )
                } else {
                    val next = dragAccumulator.value + delta
                    val threshold = with(density) { 48.dp.toPx() }
                    if (abs(next.y) >= threshold) {
                        wm.moveInOrder(window.id, if (next.y < 0) -1 else 1)
                        dragAccumulator.value = Offset.Zero
                    } else {
                        dragAccumulator.value = next
                    }
                }
            }
            DragPhase.End, DragPhase.Cancel -> {
                dragAccumulator.value = Offset.Zero
                if (isFloat) wm.endFloatMove()
            }
        }
    }

    /**
     * Handle drags move the window until the pointer reaches the very top edge;
     * then the window move ends and the gesture becomes a shell drag, which
     * opens the top drawer so a workspace card can receive the window.
     */
    fun handleHandleDrag(phase: DragPhase, delta: Offset, root: Offset) {
        if (handedOff.value) {
            when (phase) {
                DragPhase.Update -> if (root.isSpecified) drag.update(root)
                DragPhase.End -> {
                    handedOff.value = false
                    drag.end()?.let { wm.moveToWorkspace(window.id, it) }
                }
                DragPhase.Cancel -> {
                    handedOff.value = false
                    drag.cancel()
                }
                DragPhase.Start -> Unit
            }
            return
        }
        if (phase == DragPhase.Update && root.isSpecified && root.y < with(density) { WorkspaceHandoffEdge.toPx() }) {
            handleMove(DragPhase.End, Offset.Zero)
            handedOff.value = true
            drag.start(window.id, root)
            return
        }
        handleMove(phase, delta)
    }

    val onRequest: WindowRequestHandler = { request ->
        when (request) {
            is WindowRequest.Move -> {
                handleMove(request.phase, request.delta)
                true
            }
            is WindowRequest.Maximize -> {
                wm.setMaximized(window.id, request.enabled)
                false
            }
            is WindowRequest.Fullscreen -> {
                wm.setFullscreen(window.id, request.enabled)
                false
            }
            WindowRequest.Minimize -> {
                wm.minimize(window.id)
                false
            }
            is WindowRequest.Resize -> false
        }
    }

    val isWindowFullscreen = render.fullscreenWindow == window.id
    val layoutBounds = render.maximizedWindow == window.id ||
        isWindowFullscreen ||
        (render.layout !is Layout.Niri && render.layout !is Layout.Float)

    // The floating action card: hover previews it, a click pins it. A pinned card
    // closes on Escape, on a click elsewhere in the window, or when focus leaves.
    var cardPinned by remember(window.id) { mutableStateOf(false) }
    val previewMenuOpen = window.id == previewMenuWindow
    LaunchedEffect(previewMenuOpen) { if (previewMenuOpen) cardPinned = true }
    val focusedNow = window.isFocused
    val lastFocused = remember(window.id) { booleanArrayOf(focusedNow) }
    LaunchedEffect(focusedNow) {
        if (lastFocused[0] && !focusedNow) cardPinned = false
        lastFocused[0] = focusedNow
    }
    val scrimInteraction = remember(window.id) { MutableInteractionSource() }

    WindowFrame(
        focused = window.isFocused,
        fullscreen = isWindowFullscreen,
        modifier = Modifier
            .animatePlacement(enabled = render.layout.animatesPositions, resetKey = render.activeWorkspaceId)
            .onPreviewKeyEvent { event ->
                if (!cardPinned || event.key != Key.Escape) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) cardPinned = false
                true
            },
        overlay = {
            if (cardPinned) {
                Box(
                    Modifier
                        .matchParentSize()
                        .clickable(interactionSource = scrimInteraction, indication = null) { cardPinned = false },
                )
            }
            WindowDecorator(
                window = window,
                wm = wm,
                pinned = cardPinned,
                onPinnedChange = { cardPinned = it },
                onMove = ::handleHandleDrag,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp),
            )
        },
    ) {
        window(
            state = WindowState(
                sizing = if (layoutBounds) WindowSizing.LayoutBounds else WindowSizing.RespectHints,
                configuration = WindowConfiguration(
                    maximized = render.maximizedWindow == window.id,
                    fullscreen = isWindowFullscreen,
                    // A layout-mode declaration, not a client resize guarantee.
                    tiled = !isFloat &&
                        render.maximizedWindow != window.id &&
                        !isWindowFullscreen,
                ),
            ),
            onRequest = onRequest,
        )
    }
}

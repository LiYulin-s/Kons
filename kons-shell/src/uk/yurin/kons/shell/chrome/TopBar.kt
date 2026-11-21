package uk.yurin.kons.shell.chrome

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.zIndex
import androidx.compose.ui.util.lerp as lerpFloat
import kotlin.math.roundToInt
import uk.yurin.kons.resources.Res
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.resources.ic_notifications
import uk.yurin.kons.resources.ic_notifications_off
import uk.yurin.kons.resources.ic_power_settings_new
import uk.yurin.kons.resources.ic_space_bar
import uk.yurin.kons.resources.ic_splitscreen_bottom
import uk.yurin.kons.resources.ic_splitscreen_right
import uk.yurin.kons.resources.ic_swap_horiz
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.interaction.shellInputGate
import uk.yurin.kons.shell.inputmethod.InputMethodOwner
import uk.yurin.kons.shell.inputmethod.imePresentation
import uk.yurin.kons.inputmethod.ui.imeHitRegion
import uk.yurin.kons.inputmethod.ui.imeNoFocus
import uk.yurin.kons.shell.inputmethod.LocalShellInputMethod
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.icon
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.shellFocusTrap
import uk.yurin.kons.shell.workspace.MaxWorkspaces
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.Workspace
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.shell.workspace.WorkspaceSchematic

/** Resident height of the topbar; [WorkspaceArea] is padded by it so windows never sit under the bar. */
internal val TopBarHeight = 44.dp

/** Dragging a window into this band at the top edge expands the bar as a drop target. */
private val TopDragEdge = 48.dp

private val WorkspaceCardMaxWidth = 208.dp
private val CompactTopBarShape = RoundedCornerShape(0.dp)

private fun interpolateShape(
    start: CornerBasedShape,
    end: CornerBasedShape,
    fraction: Float,
    size: Size,
    density: Density,
): RoundedCornerShape = RoundedCornerShape(
    topStart = lerpFloat(start.topStart.toPx(size, density), end.topStart.toPx(size, density), fraction).coerceAtLeast(0f),
    topEnd = lerpFloat(start.topEnd.toPx(size, density), end.topEnd.toPx(size, density), fraction).coerceAtLeast(0f),
    bottomEnd = lerpFloat(start.bottomEnd.toPx(size, density), end.bottomEnd.toPx(size, density), fraction).coerceAtLeast(0f),
    bottomStart = lerpFloat(start.bottomStart.toPx(size, density), end.bottomStart.toPx(size, density), fraction).coerceAtLeast(0f),
)

/**
 * Single morphing topbar surface that continuously transitions between the
 * resident 44dp topbar and the workspace configuration drawer.
 */
@Composable
internal fun TopBar(
    expanded: Boolean,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    applets: AppletHost,
    drag: ShellDragState,
    reduceTransparency: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onLauncher: () -> Unit,
    selectedApplet: AppletSpec<*>? = null,
    onSelectApplet: (AppletSpec<*>?) -> Unit = {},
    notifications: NotificationHost? = null,
    onOpenNotifications: () -> Unit = {},
    keybinds: KeybindHost? = null,
    onExit: () -> Unit = {},
    modifier: Modifier = Modifier,
    notificationDragModifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (reduceTransparency) 1f else 0.94f
    val containerColor by animateColorAsState(
        targetValue = if (expanded) {
            MaterialTheme.colorScheme.surfaceContainerLow
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "topBarContainerColor",
    )

    val edgePx = with(density) { TopDragEdge.toPx() }
    val dragging = drag.isActive
    val nearTop = dragging && drag.rootPosition.y < edgePx
    var openedByDrag by remember { mutableStateOf(false) }
    val latestExpanded by rememberUpdatedState(expanded)
    val latestSelectedApplet by rememberUpdatedState(selectedApplet)
    val latestOnSelectApplet by rememberUpdatedState(onSelectApplet)

    LaunchedEffect(dragging, nearTop) {
        if (dragging && latestSelectedApplet != null) {
            latestOnSelectApplet(null)
        }
        if (nearTop && !latestExpanded) {
            openedByDrag = true
            latestOnSelectApplet(null)
            onExpandedChange(true)
        } else if (!dragging && openedByDrag) {
            openedByDrag = false
            if (latestExpanded) onExpandedChange(false)
        }
    }

    LaunchedEffect(expanded) {
        if (expanded && latestSelectedApplet != null) {
            latestOnSelectApplet(null)
        }
    }

    val topbarApplets = applets.topbarApplets
    LaunchedEffect(topbarApplets, selectedApplet) {
        if (selectedApplet != null && selectedApplet !in topbarApplets) {
            onSelectApplet(null)
        }
    }

    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val transition = updateTransition(targetState = expanded, label = "topBarTransition")
    val p by transition.animateFloat(
        transitionSpec = { spatialSpec },
        label = "morphProgress",
    ) { isExpanded -> if (isExpanded) 1f else 0f }
    val effectsProgress by transition.animateFloat(
        transitionSpec = { effectsSpec },
        label = "effectsProgress",
    ) { isExpanded -> if (isExpanded) 1f else 0f }
    val effectsFraction = effectsProgress.coerceIn(0f, 1f)

    val isCompactEndpoint = !expanded && !transition.isRunning && p <= 0.001f
    val isExpandedReady = expanded && p >= 0.25f

    LaunchedEffect(isCompactEndpoint, selectedApplet) {
        if (!isCompactEndpoint && selectedApplet != null) {
            onSelectApplet(null)
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val outputWidth = maxWidth
        val outputHeight = maxHeight
        if (outputWidth <= 0.dp || outputHeight <= 0.dp) {
            SideEffect {
                if (drag.workspaceBounds.isNotEmpty()) drag.clearWorkspaceBounds()
                if (selectedApplet != null) onSelectApplet(null)
            }
            return@BoxWithConstraints
        }

        val isNarrow = outputWidth < 600.dp
        val expandedMarginX = if (isNarrow) 8.dp else 24.dp
        val expandedWidth = minOf(860.dp, (outputWidth - expandedMarginX * 2).coerceAtLeast(0.dp))
        val innerWidth = (expandedWidth - 32.dp).coerceAtLeast(0.dp)

        if (expandedWidth <= 0.dp || innerWidth <= 0.dp) {
            SideEffect {
                if (drag.workspaceBounds.isNotEmpty()) drag.clearWorkspaceBounds()
                if (selectedApplet != null) onSelectApplet(null)
            }
            return@BoxWithConstraints
        }

        val cardWidth = minOf(WorkspaceCardMaxWidth, innerWidth).coerceAtLeast(32.dp)
        val viewport = wm.viewport
        val hasValidViewport = viewport.width > 0.dp && viewport.height > 0.dp &&
            viewport.width.value.isFinite() && viewport.height.value.isFinite()
        val effectiveAspect = if (hasValidViewport) {
            (viewport.width.value / viewport.height.value).coerceIn(0.25f, 4f)
        } else {
            16f / 9f
        }
        val previewWidth = (cardWidth - 24.dp).coerceAtLeast(8.dp)
        val previewHeight = minOf(128.dp, (previewWidth.value / effectiveAspect).dp).coerceAtLeast(24.dp)
        val cardHeight = 48.dp + previewHeight

        val fullExpandedHeight = 68.dp + cardHeight + 12.dp + 48.dp + 12.dp + 48.dp + 16.dp
        val compactContainerHeight = minOf(TopBarHeight, outputHeight)
        val maxAllowedExpandedHeight = (outputHeight - 24.dp).coerceAtLeast(compactContainerHeight)
        val expandedContainerHeight = minOf(fullExpandedHeight, maxAllowedExpandedHeight)

        val expandedX = ((outputWidth - expandedWidth) / 2f).coerceAtLeast(0.dp)
        val expandedY = minOf(12.dp, ((outputHeight - expandedContainerHeight) / 2f).coerceAtLeast(0.dp))

        // Keep spring overshoot where it fits, but never measure outside the output.
        val containerWidth = lerp(outputWidth, expandedWidth, p).coerceIn(0.dp, outputWidth)
        val containerHeight = lerp(compactContainerHeight, expandedContainerHeight, p).coerceIn(0.dp, outputHeight)
        val containerX = lerp(0.dp, expandedX, p).coerceIn(0.dp, outputWidth - containerWidth)
        val containerY = lerp(0.dp, expandedY, p).coerceIn(0.dp, outputHeight - containerHeight)
        if (containerWidth <= 0.dp || containerHeight <= 0.dp) {
            SideEffect {
                if (drag.workspaceBounds.isNotEmpty()) drag.clearWorkspaceBounds()
                if (selectedApplet != null) onSelectApplet(null)
            }
            return@BoxWithConstraints
        }
        val containerShape = interpolateShape(
            start = CompactTopBarShape,
            end = MaterialTheme.shapes.extraLarge,
            fraction = p,
            size = with(density) { Size(containerWidth.toPx(), containerHeight.toPx()) },
            density = density,
        )
        val containerAlpha = lerpFloat(1f, panelAlpha, effectsFraction)

        var rightClusterWidthPx by remember { mutableIntStateOf(0) }
        val rightClusterWidthDp = with(density) { rightClusterWidthPx.toDp() }
        // The right cluster (notification button plus optional applet chips) is a real Row
        // aligned at TopEnd; the workspace strip stops before it. Until that Row is
        // measured, reserve a conservative width so the strip can never cover it and
        // swallow its first click.
        val rightReservedCompact = 4.dp + when {
            rightClusterWidthPx > 0 -> rightClusterWidthDp
            topbarApplets.isNotEmpty() -> 68.dp + minOf(outputWidth / 2f, 140.dp * topbarApplets.size)
            else -> 68.dp
        }
        val stripWidthCompact = (outputWidth - 82.dp - rightReservedCompact).coerceAtLeast(32.dp)
        val stripWidthExpanded = innerWidth.coerceAtLeast(32.dp)

        val stripX = lerp(82.dp, 16.dp, p)
        val stripY = lerp(8.dp, 68.dp, p)
        val stripWidth = lerp(stripWidthCompact, stripWidthExpanded, p).coerceAtLeast(0.dp)
        val stripHeight = lerp(28.dp, cardHeight, p).coerceAtLeast(0.dp)

        val indicatorWidth = lerp(32.dp, cardWidth, p).coerceAtLeast(0.dp)
        val indicatorHeight = lerp(28.dp, cardHeight, p).coerceAtLeast(0.dp)
        val indicatorSpacing = lerp(4.dp, 8.dp, p).coerceAtLeast(0.dp)

        val compactAlpha = 1f - effectsFraction
        val expandedAlpha = effectsFraction
        val scrimAlpha = 0.32f * effectsFraction

        val stripScrollState = rememberScrollState()
        val containerVerticalScroll = rememberScrollState()
        val layoutSelectorScroll = rememberScrollState()
        val parameterScroll = rememberScrollState()

        val compactContentWidth = wm.workspaces.size * 32.dp.value +
            (wm.workspaces.size - 1).coerceAtLeast(0) * 4.dp.value
        val compactMaxScrollPx = with(density) {
            (compactContentWidth.dp - stripWidthCompact).coerceAtLeast(0.dp).roundToPx()
        }
        LaunchedEffect(expanded, compactMaxScrollPx) {
            if (!expanded && stripScrollState.value > compactMaxScrollPx) {
                stripScrollState.animateScrollTo(compactMaxScrollPx)
            }
            if (!expanded && containerVerticalScroll.value > 0) {
                containerVerticalScroll.animateScrollTo(0)
            }
        }

        var keyboardTargetWorkspaceId by remember {
            mutableStateOf(wm.activeWorkspaceId)
        }
        val indicatorRequesters = remember {
            mutableStateMapOf<WorkspaceId, FocusRequester>()
        }
        LaunchedEffect(wm.workspaces, wm.activeWorkspaceId) {
            val currentIds = wm.workspaces.map { it.id }.toSet()
            indicatorRequesters.keys.retainAll(currentIds)
            if (keyboardTargetWorkspaceId !in currentIds) {
                keyboardTargetWorkspaceId = wm.activeWorkspaceId
            }
        }
        var focusSerial by remember { mutableStateOf(0) }
        LaunchedEffect(expanded) {
            if (expanded) {
                keyboardTargetWorkspaceId = wm.activeWorkspaceId
                focusSerial++
            }
        }
        LaunchedEffect(focusSerial, expanded) {
            if (!expanded || focusSerial == 0) return@LaunchedEffect
            // The indicator node must be attached and laid out before it can take focus.
            withFrameNanos { }
            indicatorRequesters[keyboardTargetWorkspaceId]?.let { runCatching { it.requestFocus() } }
        }

        LaunchedEffect(keyboardTargetWorkspaceId, expanded, p >= 0.99f) {
            if (expanded) {
                val index = wm.workspaces.indexOfFirst { it.id == keyboardTargetWorkspaceId }
                if (index >= 0) {
                    val itemPitchPx = with(density) { (cardWidth + 8.dp).roundToPx() }
                    val itemWidthPx = with(density) { cardWidth.roundToPx() }
                    val viewportPx = with(density) { stripWidthExpanded.roundToPx() }
                    val itemStart = index * itemPitchPx
                    val itemEnd = itemStart + itemWidthPx
                    val current = stripScrollState.value
                    when {
                        itemStart < current -> stripScrollState.animateScrollTo(itemStart)
                        itemEnd > current + viewportPx ->
                            stripScrollState.animateScrollTo((itemEnd - viewportPx).coerceAtLeast(0))
                    }
                }
            }
        }

        val chipAnchorBounds = remember { mutableStateMapOf<AppletSpec<*>, Rect>() }
        var surfaceBoundsInRoot by remember { mutableStateOf<Rect?>(null) }
        var stripBoundsInRoot by remember { mutableStateOf<Rect?>(null) }
        val rawIndicatorBounds = remember { mutableStateMapOf<WorkspaceId, Rect>() }

        fun syncDropBounds() {
            if (!expanded) {
                if (drag.workspaceBounds.isNotEmpty()) drag.clearWorkspaceBounds()
                return
            }
            val validIds = wm.workspaces.map { it.id }.toSet()
            rawIndicatorBounds.keys.retainAll(validIds)
            val surfaceClip = surfaceBoundsInRoot
            val stripClip = stripBoundsInRoot
            val updated = mutableMapOf<WorkspaceId, Rect>()
            for (ws in wm.workspaces) {
                val raw = rawIndicatorBounds[ws.id] ?: continue
                var visible = raw
                if (stripClip != null) visible = visible.intersect(stripClip)
                if (surfaceClip != null) visible = visible.intersect(surfaceClip)
                if (visible.width > 0f && visible.height > 0f && !visible.isEmpty) {
                    updated[ws.id] = visible
                }
            }
            if (drag.workspaceBounds != updated) drag.setWorkspaceBounds(updated)
        }

        SideEffect {
            syncDropBounds()
        }

        DisposableEffect(Unit) {
            onDispose {
                drag.clearWorkspaceBounds()
            }
        }

        if (expanded || scrimAlpha > 0f) {
            val scrimInput = if (expanded && !dragging) {
                Modifier.clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    onClickLabel = "Close workspaces",
                ) { onExpandedChange(false) }
            } else {
                Modifier
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = scrimAlpha))
                    .then(scrimInput),
            )
        }

        // Only while a compact popover is open: dismiss it on any click outside the bar.
        // Never a resident blocker, and it sits below the bar so chips stay clickable.
        if (selectedApplet != null && isCompactEndpoint) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = scrimInteraction,
                        indication = null,
                        onClickLabel = "Close applet",
                    ) { onSelectApplet(null) },
            )
        }

        var collapseOrExpandDrag by remember { mutableFloatStateOf(0f) }
        val canScrollVertically = expanded && p >= 0.99f && fullExpandedHeight > expandedContainerHeight
        val canScrollStrip = (isCompactEndpoint || (expanded && p >= 0.99f))

        Surface(
            shape = containerShape,
            color = containerColor.copy(alpha = containerAlpha),
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = with(density) { containerX.roundToPx() },
                        y = with(density) { containerY.roundToPx() },
                    )
                }
                .size(width = containerWidth, height = containerHeight)
                .testTag("topbar-surface")
                .onGloballyPositioned { coords ->
                    surfaceBoundsInRoot = coords.boundsInRoot()
                    syncDropBounds()
                }
                .then(
                    if (!expanded) {
                        Modifier.pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = true)
                                // Ownership is decided at down and never follows the pointer
                                // across the notification trigger during this sequence.
                                if (down.position.x >= size.width - 64.dp.toPx()) return@awaitEachGesture
                                collapseOrExpandDrag = 0f
                                val start = awaitVerticalTouchSlopOrCancellation(down.id) { change, overSlop ->
                                    change.consume()
                                    collapseOrExpandDrag = overSlop
                                } ?: return@awaitEachGesture
                                verticalDrag(start.id) { change ->
                                    collapseOrExpandDrag += change.positionChange().y
                                    change.consume()
                                    if (collapseOrExpandDrag > 32.dp.toPx()) {
                                        collapseOrExpandDrag = 0f
                                        onSelectApplet(null)
                                        onExpandedChange(true)
                                    }
                                }
                            }
                        }
                    } else {
                        Modifier
                    },
                )
                .shellFocusTrap(enabled = expanded)
                .onKeyEvent { event ->
                    if (!expanded || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val unmodified = !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
                    when {
                        event.key == Key.Escape -> {
                            onExpandedChange(false)
                            true
                        }
                        unmodified && event.key == Key.N -> {
                            if (wm.workspaces.size < MaxWorkspaces && wm.addWorkspace()) {
                                wm.workspaces.lastOrNull()?.let { ws ->
                                    keyboardTargetWorkspaceId = ws.id
                                    wm.activate(ws.id)
                                    focusSerial++
                                }
                            }
                            true
                        }
                        unmodified -> {
                            val index = event.key.workspaceIndex() ?: return@onKeyEvent false
                            val workspace = wm.workspaces.getOrNull(index) ?: return@onKeyEvent true
                            keyboardTargetWorkspaceId = workspace.id
                            wm.activate(workspace.id)
                            indicatorRequesters[workspace.id]?.let { runCatching { it.requestFocus() } }
                            true
                        }
                        else -> false
                    }
                },
        ) {
            val innerContentHeight = lerp(compactContainerHeight, fullExpandedHeight, p).coerceAtLeast(0.dp)
            Box(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (canScrollVertically) {
                            Modifier.verticalScroll(containerVerticalScroll)
                        } else {
                            Modifier
                        },
                    )
                    .height(innerContentHeight),
            ) {
                // Compact controls: Launcher button on the left, Expand + Applet chips on the right.
                if (compactAlpha > 0f) {
                    Box(
                        Modifier
                            .offset(x = 8.dp, y = 2.dp)
                            .size(40.dp)
                            .graphicsLayer { alpha = compactAlpha }
                            .then(
                                if (!isCompactEndpoint) {
                                    Modifier
                                        .focusProperties { canFocus = false }
                                        .clearAndSetSemantics {}
                                } else {
                                    Modifier
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isCompactEndpoint) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_apps,
                                label = "Launcher",
                                onClick = {
                                    onSelectApplet(null)
                                    onLauncher()
                                },
                            )
                        } else {
                            ShellIcon(
                                Res.drawable.ic_apps,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Box(
                        Modifier
                            .offset(x = 50.dp, y = 8.dp)
                            .size(28.dp)
                            .graphicsLayer { alpha = compactAlpha }
                            .then(
                                if (!isCompactEndpoint) {
                                    Modifier
                                        .focusProperties { canFocus = false }
                                        .clearAndSetSemantics {}
                                } else {
                                    Modifier
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isCompactEndpoint) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_expand_more,
                                label = "Expand workspaces",
                                onClick = {
                                    onSelectApplet(null)
                                    onExpandedChange(true)
                                },
                                modifier = Modifier.size(28.dp),
                            )
                        } else {
                            ShellIcon(
                                Res.drawable.ic_expand_more,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Row(
                        Modifier
                            .align(Alignment.TopEnd)
                            .height(TopBarHeight)
                            .zIndex(1f)
                            .onSizeChanged { rightClusterWidthPx = it.width }
                            .graphicsLayer { alpha = compactAlpha }
                            .then(
                                if (!isCompactEndpoint) {
                                    Modifier
                                        .focusProperties { canFocus = false }
                                        .clearAndSetSemantics {}
                                } else {
                                    Modifier
                                },
                            ),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val chipStripScroll = rememberScrollState()
                        val rightExtras = 76.dp
                        val maxChipStripWidth = minOf(
                            (outputWidth - 190.dp - rightExtras).coerceAtLeast(72.dp),
                            (outputWidth - 440.dp - rightExtras).coerceAtLeast(outputWidth * 0.40f),
                        ).coerceAtLeast(0.dp)
                        Row(
                            Modifier
                                .widthIn(max = maxChipStripWidth)
                                .horizontalScroll(chipStripScroll, enabled = isCompactEndpoint),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            topbarApplets.forEach { kind ->
                                key(kind) {
                                    CompactAppletSlot(
                                        applets = applets,
                                        spec = kind,
                                        isNarrow = isNarrow,
                                        isCompactEndpoint = isCompactEndpoint,
                                        popoverOpen = isCompactEndpoint && selectedApplet == kind,
                                        onToggle = {
                                            if (isCompactEndpoint) {
                                                onSelectApplet(if (selectedApplet == kind) null else kind)
                                            }
                                        },
                                        onPositioned = { rect -> chipAnchorBounds[kind] = rect },
                                    )
                                }
                            }
                        }
                        NotificationTopBarChip(
                            notifications = notifications,
                            enabled = isCompactEndpoint,
                            onClick = {
                                onSelectApplet(null)
                                onOpenNotifications()
                            },
                            modifier = notificationDragModifier,
                        )
                    }
                }

                // Persistent workspace strip: exists at all progress values with identical keyed children.
                Row(
                    Modifier
                        .offset {
                            IntOffset(
                                x = with(density) { stripX.roundToPx() },
                                y = with(density) { stripY.roundToPx() },
                            )
                        }
                        .size(width = stripWidth, height = stripHeight)
                        .onGloballyPositioned { coords ->
                            stripBoundsInRoot = coords.boundsInRoot()
                            syncDropBounds()
                        }
                        .horizontalScroll(stripScrollState, enabled = canScrollStrip)
                        .onKeyEvent { event ->
                            if (!expanded || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            val currentIndex = wm.workspaces.indexOfFirst { it.id == keyboardTargetWorkspaceId }
                                .coerceAtLeast(0)
                            when (event.key) {
                                Key.DirectionLeft -> {
                                    if (currentIndex > 0) {
                                        val targetId = wm.workspaces[currentIndex - 1].id
                                        keyboardTargetWorkspaceId = targetId
                                        indicatorRequesters[targetId]?.let { runCatching { it.requestFocus() } }
                                    }
                                    true
                                }
                                Key.DirectionRight -> {
                                    if (currentIndex < wm.workspaces.size - 1) {
                                        val targetId = wm.workspaces[currentIndex + 1].id
                                        keyboardTargetWorkspaceId = targetId
                                        indicatorRequesters[targetId]?.let { runCatching { it.requestFocus() } }
                                    }
                                    true
                                }
                                else -> false
                            }
                        },
                    horizontalArrangement = Arrangement.spacedBy(indicatorSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    wm.workspaces.forEachIndexed { index, workspace ->
                        key(workspace.id) {
                            val requester = remember(workspace.id) { FocusRequester() }
                            SideEffect {
                                indicatorRequesters[workspace.id] = requester
                            }
                            DisposableEffect(workspace.id) {
                                onDispose {
                                    indicatorRequesters.remove(workspace.id)
                                    rawIndicatorBounds.remove(workspace.id)
                                    drag.removeWorkspaceBounds(workspace.id)
                                }
                            }
                            WorkspaceIndicator(
                                workspace = workspace,
                                number = index + 1,
                                wm = wm,
                                windows = windows,
                                applets = applets,
                                progress = p,
                                expandedAlpha = expandedAlpha,
                                expandedTarget = expanded,
                                isExpandedReady = isExpandedReady,
                                hasValidViewport = hasValidViewport,
                                width = indicatorWidth,
                                height = indicatorHeight,
                                previewHeight = previewHeight,
                                active = wm.activeWorkspaceId == workspace.id,
                                targeted = expanded && drag.target == workspace.id,
                                keyboardTarget = expanded && keyboardTargetWorkspaceId == workspace.id,
                                canRemove = wm.workspaces.size > 1,
                                focusRequester = requester,
                                onFocused = {
                                    keyboardTargetWorkspaceId = workspace.id
                                },
                                onClick = {
                                    keyboardTargetWorkspaceId = workspace.id
                                    wm.activate(workspace.id)
                                },
                                onActivateAndClose = {
                                    keyboardTargetWorkspaceId = workspace.id
                                    wm.activate(workspace.id)
                                    onExpandedChange(false)
                                },
                                onBoundsChanged = { rect ->
                                    rawIndicatorBounds[workspace.id] = rect
                                    syncDropBounds()
                                },
                            )
                        }
                    }
                    if (expandedAlpha > 0f) {
                        Box(
                            Modifier
                                .graphicsLayer { alpha = expandedAlpha }
                                .then(
                                    if (!isExpandedReady) {
                                        Modifier
                                            .focusProperties { canFocus = false }
                                            .clearAndSetSemantics {}
                                    } else {
                                        Modifier
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isExpandedReady) {
                                FilledTonalIconButton(
                                    onClick = { wm.addWorkspace() },
                                    enabled = wm.workspaces.size < MaxWorkspaces,
                                ) {
                                    ShellIcon(Res.drawable.ic_add, "New workspace")
                                }
                            } else {
                                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                                    ShellIcon(Res.drawable.ic_add, contentDescription = null)
                                }
                            }
                        }
                    }
                }

                // Expanded drawer controls: Bottom LayoutSelector & LayoutParameterControls, plus top Header.
                // Ordered in composition after the strip so Tab visits strip -> New workspace -> LayoutSelector -> Parameters -> Header.
                if (expandedAlpha > 0f) {
                    val controlsEnabled = isExpandedReady
                    val controlsY = 68.dp + cardHeight + 12.dp
                    Column(
                        Modifier
                            .offset(x = 16.dp, y = controlsY)
                            .width(innerWidth)
                            .graphicsLayer { alpha = expandedAlpha }
                            .then(
                                if (!controlsEnabled) {
                                    Modifier
                                        .focusProperties { canFocus = false }
                                        .clearAndSetSemantics {}
                                } else {
                                    Modifier
                                },
                            ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .horizontalScroll(layoutSelectorScroll, enabled = controlsEnabled),
                            contentAlignment = Alignment.Center,
                        ) {
                            LayoutSelector(
                                wm = wm,
                                enabled = controlsEnabled,
                                modifier = Modifier.widthIn(min = 520.dp).fillMaxWidth(),
                            )
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .horizontalScroll(parameterScroll, enabled = controlsEnabled),
                            contentAlignment = Alignment.Center,
                        ) {
                            LayoutParameterControls(
                                wm = wm,
                                enabled = controlsEnabled,
                            )
                        }
                    }

                    Row(
                        Modifier
                            .offset(x = 16.dp, y = 16.dp)
                            .width(innerWidth)
                            .height(40.dp)
                            .graphicsLayer { alpha = expandedAlpha }
                            .then(
                                if (!controlsEnabled) {
                                    Modifier
                                        .focusProperties { canFocus = false }
                                        .clearAndSetSemantics {}
                                } else {
                                    Modifier.pointerInput(Unit) {
                                        detectVerticalDragGestures(
                                            onDragStart = { collapseOrExpandDrag = 0f },
                                            onDragEnd = { collapseOrExpandDrag = 0f },
                                            onDragCancel = { collapseOrExpandDrag = 0f },
                                        ) { change, amount ->
                                            change.consume()
                                            collapseOrExpandDrag += amount
                                            if (collapseOrExpandDrag < -32.dp.toPx()) {
                                                collapseOrExpandDrag = 0f
                                                onExpandedChange(false)
                                            }
                                        }
                                    }
                                },
                            ),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TopBarDragHandle(
                            enabled = controlsEnabled,
                            onCollapse = { onExpandedChange(false) },
                        )
                        if (controlsEnabled) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_power_settings_new,
                                label = "Exit compositor",
                                onClick = onExit,
                            )
                        } else {
                            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                                ShellIcon(Res.drawable.ic_power_settings_new, contentDescription = null)
                            }
                        }
                    }
                }
            }
        }

        val openApplet = selectedApplet
        val anchor = openApplet?.let { chipAnchorBounds[it] }
        if (openApplet != null && isCompactEndpoint && anchor != null) {
            val popupWidth = minOf(openApplet.popoverWidth, (outputWidth - 16.dp).coerceAtLeast(0.dp))
            val anchorBottomDp = with(density) { anchor.bottom.toDp() }
            val anchorRightDp = with(density) { anchor.right.toDp() }
            val popoverTop = maxOf(anchorBottomDp, TopBarHeight) + 4.dp
            val availableBelow = outputHeight - popoverTop - 8.dp
            val popupHeight = minOf(openApplet.popoverHeight, availableBelow)
            if (popupWidth > 0.dp && popupHeight > 0.dp) {
                val left = (anchorRightDp - popupWidth)
                    .coerceIn(8.dp, (outputWidth - popupWidth - 8.dp).coerceAtLeast(8.dp))
                CompactAppletPopover(
                    applets = applets,
                    spec = openApplet,
                    width = popupWidth,
                    height = popupHeight,
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = with(density) { left.roundToPx() },
                                y = with(density) { popoverTop.roundToPx() },
                            )
                        }
                        .zIndex(10f),
                    onDismiss = { onSelectApplet(null) },
                )
            } else {
                LaunchedEffect(openApplet) { onSelectApplet(null) }
            }
        }
    }
}

/**
 * In-place popover anchored under one compact chip: a plain surface in the shell's own
 * layer, so it is neither an invisible full-screen blocker nor a second focus tree.
 */
@Composable
private fun CompactAppletPopover(
    applets: AppletHost,
    spec: AppletSpec<*>,
    width: Dp,
    height: Dp,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val preservesEditorFocus = spec.preservesEditorFocus
    val imeHost = LocalShellInputMethod.current
    val imeRegion = remember { Any() }
    val focusRequester = remember { FocusRequester() }
    val enterProgress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        enterProgress.animateTo(1f, tween(durationMillis = 180, easing = FastOutSlowInEasing))
    }
    if (!preservesEditorFocus) {
        LaunchedEffect(Unit) {
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
        }
    }
    val p = enterProgress.value
    val imeGuard = if (preservesEditorFocus) Modifier.imeHitRegion(imeHost, imeRegion).imeNoFocus() else Modifier
    val sizeModifier = if (spec.wrapPopoverHeight) {
        Modifier.width(width).heightIn(max = height)
    } else {
        Modifier.size(width = width, height = height)
    }
    Surface(
        shape = MaterialTheme.shapes.largeIncreased,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 8.dp,
        modifier = modifier
            .imePresentation(InputMethodOwner.Applet(spec))
            .then(sizeModifier)
            .graphicsLayer {
                alpha = p
                val s = 0.94f + 0.06f * p
                scaleX = s
                scaleY = s
                transformOrigin = TransformOrigin(0.85f, 0f)
            }
            .testTag("applet-popover-surface")
            .shellFocusTrap(enabled = !preservesEditorFocus)
            .then(if (preservesEditorFocus) imeGuard else Modifier)
            .then(
                if (preservesEditorFocus) {
                    Modifier
                } else {
                    Modifier
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                                onDismiss()
                                true
                            } else {
                                false
                            }
                        }
                        .focusable()
                },
            ),
    ) {
        applets.RenderFull(
            spec = spec,
            modifier = if (spec.wrapPopoverHeight) Modifier.fillMaxWidth() else Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun WorkspaceIndicator(
    workspace: Workspace,
    number: Int,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    applets: AppletHost,
    progress: Float,
    expandedAlpha: Float,
    expandedTarget: Boolean,
    isExpandedReady: Boolean,
    hasValidViewport: Boolean,
    width: Dp,
    height: Dp,
    previewHeight: Dp,
    active: Boolean,
    targeted: Boolean,
    keyboardTarget: Boolean,
    canRemove: Boolean,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    onActivateAndClose: () -> Unit,
    onBoundsChanged: (Rect) -> Unit,
) {
    val density = LocalDensity.current
    val shape = interpolateShape(
        start = MaterialTheme.shapes.medium,
        end = MaterialTheme.shapes.largeIncreased,
        fraction = progress,
        size = with(density) { Size(width.toPx(), height.toPx()) },
        density = density,
    )
    val bgColor by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "workspaceIndicatorBg",
    )
    val contentColor by animateColorAsState(
        targetValue = if (active) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "workspaceIndicatorFg",
    )
    val borderModifier = when {
        targeted -> Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape)
        keyboardTarget -> Modifier.border(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f), shape)
        else -> Modifier
    }

    var numberSizePx by remember { mutableStateOf(IntOffset(8, 14)) }
    val numWidthDp = with(density) { numberSizePx.x.toDp() }
    val numHeightDp = with(density) { numberSizePx.y.toDp() }
    val compactNumX = ((32.dp - numWidthDp) / 2f).coerceAtLeast(2.dp)
    val compactNumY = ((28.dp - numHeightDp) / 2f).coerceAtLeast(2.dp)
    val expandedNumX = 12.dp
    val expandedNumY = ((40.dp - numHeightDp) / 2f).coerceAtLeast(4.dp)
    val numX = lerp(compactNumX, expandedNumX, progress)
    val numY = lerp(compactNumY, expandedNumY, progress)

    val interactionSource = remember { MutableInteractionSource() }
    var selfFocused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .size(width = width, height = height)
            .testTag("workspace-indicator-${workspace.id.value}")
            .onGloballyPositioned { coords ->
                onBoundsChanged(coords.boundsInRoot())
            }
            .clip(shape)
            .background(bgColor)
            .then(borderModifier)
            .focusRequester(focusRequester)
            .onFocusChanged { state ->
                selfFocused = state.isFocused
                if (state.isFocused) onFocused()
            }
            .onPreviewKeyEvent { event ->
                // Enter on the indicator itself activates and closes the drawer; a focused
                // child button (Remove) keeps its own activation behaviour.
                if (
                    expandedTarget && selfFocused &&
                    event.type == KeyEventType.KeyDown &&
                    (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar)
                ) {
                    onActivateAndClose()
                    true
                } else {
                    false
                }
            }
            .selectable(
                selected = active,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .semantics {
                contentDescription = "Workspace $number: ${workspace.name}"
                selected = active
            },
    ) {
        // Persistent single workspace number node (never duplicated, never glyph-scaled).
        Text(
            text = "$number",
            color = contentColor,
            style = if (progress < 0.5f) MaterialTheme.typography.labelSmall else MaterialTheme.typography.titleSmall,
            maxLines = 1,
            modifier = Modifier
                .onSizeChanged { size ->
                    if (size.width > 0 && size.height > 0) {
                        numberSizePx = IntOffset(size.width, size.height)
                    }
                }
                .offset {
                    IntOffset(
                        x = with(density) { numX.roundToPx() },
                        y = with(density) { numY.roundToPx() },
                    )
                },
        )

        if (expandedAlpha > 0f) {
            val titleStart = (12.dp + numWidthDp + 6.dp).coerceAtMost((width - 40.dp).coerceAtLeast(12.dp))
            val titleWidth = (width - titleStart - 36.dp).coerceAtLeast(0.dp)
            Row(
                Modifier
                    .offset(x = titleStart, y = 0.dp)
                    .width((width - titleStart - 4.dp).coerceAtLeast(0.dp))
                    .height(40.dp)
                    .graphicsLayer { alpha = expandedAlpha },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (titleWidth > 0.dp) {
                    Text(
                        text = workspace.name,
                        color = contentColor,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Box(
                    Modifier.then(
                        if (!isExpandedReady) {
                            Modifier
                                .focusProperties { canFocus = false }
                                .clearAndSetSemantics {}
                        } else {
                            Modifier
                        },
                    ),
                ) {
                    if (isExpandedReady) {
                        CompositionLocalProvider(LocalContentColor provides contentColor) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_close,
                                label = "Remove ${workspace.name}",
                                onClick = { wm.removeWorkspace(workspace.id) },
                                enabled = canRemove,
                                iconSize = 18.dp,
                            )
                        }
                    }
                }
            }

            val schematicWidth = (width - 24.dp).coerceAtLeast(0.dp)
            if (schematicWidth > 0.dp && previewHeight > 0.dp) {
                Box(
                    Modifier
                        .offset(x = 12.dp, y = 40.dp)
                        .size(width = schematicWidth, height = previewHeight)
                        .graphicsLayer { alpha = expandedAlpha },
                    contentAlignment = Alignment.Center,
                ) {
                    if (hasValidViewport) {
                        WorkspaceSchematic(
                            workspace = workspace,
                            wm = wm,
                            windows = windows,
                            applets = applets,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .clip(MaterialTheme.shapes.medium)
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                            contentAlignment = Alignment.Center,
                        ) {
                            ShellIcon(
                                workspace.layout.kind.icon,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact chip in the resident bar. Reports its placed bounds so [TopBar] can anchor the
 * in-place popover below it; the chip itself never opens the right sidebar.
 */
@Composable
private fun CompactAppletSlot(
    applets: AppletHost,
    spec: AppletSpec<*>,
    isNarrow: Boolean,
    isCompactEndpoint: Boolean,
    popoverOpen: Boolean,
    onToggle: () -> Unit,
    onPositioned: (Rect) -> Unit,
) {
    val imeHost = LocalShellInputMethod.current
    val imeRegion = remember { Any() }
    // Editor-preserving applets count as IM surface, so taps on the chip never
    // take the active editor's keyboard focus or dismiss it as a background press.
    val imeGuard = if (spec.preservesEditorFocus) Modifier.imeHitRegion(imeHost, imeRegion).imeNoFocus() else Modifier
    Box(
        Modifier
            .testTag("topbar-applet-${spec.id}")
            .onGloballyPositioned { coords ->
                onPositioned(coords.boundsInRoot())
            },
    ) {
        AppletChip(
            applets = applets,
            spec = spec,
            isNarrow = isNarrow,
            enabled = isCompactEndpoint,
            popoverOpen = popoverOpen,
            onClick = onToggle,
            modifier = if (isCompactEndpoint) imeGuard else Modifier,
        )
    }
}

@Composable
private fun AppletChip(
    applets: AppletHost,
    spec: AppletSpec<*>,
    isNarrow: Boolean,
    enabled: Boolean,
    popoverOpen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor by animateColorAsState(
        targetValue = if (popoverOpen) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        animationSpec = tween(160),
        label = "appletChipBg",
    )
    val contentColor by animateColorAsState(
        targetValue = if (popoverOpen) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = tween(160),
        label = "appletChipFg",
    )
    if (enabled) {
        Surface(
            onClick = onClick,
            shape = MaterialTheme.shapes.medium,
            color = containerColor,
            contentColor = contentColor,
            modifier = modifier
                .height(32.dp)
                .semantics {
                    role = Role.Button
                    contentDescription = spec.label
                    stateDescription = if (popoverOpen) "Expanded" else "Collapsed"
                },
        ) {
            AppletChipContent(applets = applets, spec = spec, isNarrow = isNarrow)
        }
    } else {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = containerColor,
            contentColor = contentColor,
            modifier = modifier.height(32.dp),
        ) {
            AppletChipContent(applets = applets, spec = spec, isNarrow = isNarrow)
        }
    }
}

@Composable
private fun AppletChipContent(applets: AppletHost, spec: AppletSpec<*>, isNarrow: Boolean) {
    val chipLabel = if (!isNarrow) applets.RenderCompactLabel(spec) else ""
    Row(
        Modifier.padding(horizontal = if (chipLabel.isEmpty()) 8.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        applets.RenderCompact(spec = spec, modifier = Modifier.size(18.dp))
        if (chipLabel.isNotEmpty()) {
            Text(
                text = chipLabel,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
        }
    }
}

@Composable
private fun NotificationTopBarChip(
    notifications: NotificationHost?,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val unread = notifications?.unreadCount ?: 0
    val dnd = notifications?.doNotDisturb == true
    val icon = if (dnd) Res.drawable.ic_notifications_off else Res.drawable.ic_notifications
    val label = when {
        dnd && unread > 0 -> "Notifications ($unread unread, Do not disturb)"
        dnd -> "Notifications (Do not disturb)"
        unread > 0 -> "Notifications ($unread unread)"
        else -> "Notifications"
    }
    val containerColor = if (unread > 0 && !dnd) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val contentColor = if (unread > 0 && !dnd) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier
            .size(width = 64.dp, height = TopBarHeight)
            .testTag("topbar-notifications-button")
            .clickable(enabled = enabled, onClickLabel = "Open notifications", onClick = onClick)
            .semantics {
                role = Role.Button
                contentDescription = label
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = containerColor,
            contentColor = contentColor,
            modifier = Modifier.padding(horizontal = 6.dp).height(32.dp),
        ) {
            Row(
                Modifier.padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ShellIcon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                if (unread > 0) {
                    Text(
                        text = "$unread",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Drag handle for the sheet: an upward 32dp drag or click collapses it. */
@Composable
private fun TopBarDragHandle(
    enabled: Boolean,
    onCollapse: () -> Unit,
) {
    var dragTotal by remember { mutableFloatStateOf(0f) }
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .then(
                if (enabled) {
                    Modifier
                        .semantics { contentDescription = "Collapse workspaces" }
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.Button,
                            onClickLabel = "Collapse workspaces",
                            onClick = onCollapse,
                        )
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = { dragTotal = 0f },
                                onDragEnd = { dragTotal = 0f },
                                onDragCancel = { dragTotal = 0f },
                            ) { change, amount ->
                                change.consume()
                                dragTotal += amount
                                if (dragTotal < -32.dp.toPx()) {
                                    dragTotal = 0f
                                    onCollapse()
                                }
                            }
                        }
                } else {
                    Modifier
                },
            )
            .padding(vertical = 8.dp)
            .size(width = 32.dp, height = 4.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
    )
}

/** Numeric workspace shortcut: 1-based list position, matching the displayed numbers. */
private fun Key.workspaceIndex(): Int? = when (this) {
    Key.One -> 0
    Key.Two -> 1
    Key.Three -> 2
    Key.Four -> 3
    Key.Five -> 4
    Key.Six -> 5
    else -> null
}

@Composable
private fun LayoutSelector(
    wm: WindowManagerState,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val kinds = LayoutKind.entries
    SingleChoiceSegmentedButtonRow(modifier) {
        kinds.forEachIndexed { index, kind ->
            SegmentedButton(
                selected = wm.layout.kind == kind,
                onClick = { if (enabled) wm.selectLayout(kind) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, kinds.size),
                icon = { ShellIcon(kind.icon, null, Modifier.size(SegmentedButtonDefaults.IconSize)) },
            ) {
                Text(
                    kind.label,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Icon-only controls for the active layout's parameters; the schematic shows their effect. */
@Composable
private fun LayoutParameterControls(
    wm: WindowManagerState,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val latestEnabled by rememberUpdatedState(enabled)
    val hostGate = Modifier.shellInputGate(enabled)

    Row(
        modifier = modifier.then(hostGate),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.Start),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val state = wm.layout
            state.Configurator(
                state = state,
                onSet = { next -> if (latestEnabled) wm.setLayout(next) },
            )
        }
        Row(
            modifier = Modifier.width(144.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.Start),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ShellIcon(
                Res.drawable.ic_space_bar,
                contentDescription = null,
                modifier = Modifier.padding(horizontal = 6.dp).size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = wm.windowGap.value,
                onValueChange = { if (latestEnabled) wm.setWindowGap(it.dp) },
                enabled = enabled,
                valueRange = 0f..24f,
                modifier = Modifier
                    .width(96.dp)
                    .semantics { contentDescription = "Window gap" },
            )
        }
    }
}

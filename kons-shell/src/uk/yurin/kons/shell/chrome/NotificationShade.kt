package uk.yurin.kons.shell.chrome

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.navigation3.runtime.NavBackStack
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.plugin.PluginHost
import uk.yurin.kons.wallpaper.WallpaperHost
import uk.yurin.kons.shell.inputmethod.InputMethodOwner
import uk.yurin.kons.shell.inputmethod.imePresentation
import uk.yurin.kons.shell.interaction.shellInputGate
import uk.yurin.kons.shell.settings.SettingsPanel
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.ui.shellFocusHighlight
import uk.yurin.kons.shell.ui.shellFocusTrap
import uk.yurin.kons.shell.workspace.AppletPlacement
import uk.yurin.kons.shell.workspace.SlotId

private val NotificationShadeWidth = 376.dp
private val SettingsDrawerWidth = 560.dp

/** A fixed top-right surface whose visible height follows the shared anchored drag position. */
@Composable
internal fun NotificationShade(
    state: NotificationShadeState,
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    applets: AppletHost,
    onAppletPlacement: (AppletSpec<*>, AppletPlacementConfig) -> Unit,
    keybinds: KeybindHost,
    notifications: NotificationHost? = null,
    iconLoader: AppIconLoader? = null,
    currentWorkspaceName: String = "current workspace",
    appletPlacements: (AppletSpec<*>) -> List<AppletPlacement> = { emptyList() },
    onAddApplet: (AppletSpec<*>) -> Unit = {},
    onRemoveApplet: (SlotId) -> Unit = {},
    onMoveAppletSlot: (SlotId, Int) -> Unit = { _, _ -> },
    windowGap: Dp,
    onWindowGapChange: (Dp) -> Unit,
    onExit: () -> Unit,
    reduceTransparency: Boolean,
    onClose: () -> Unit,
    onExpandControls: () -> Unit,
    onCollapseControls: () -> Unit,
    launcherConfigurator: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onMoveAppletOrder: (AppletSpec<*>, Int) -> Unit = { kind, delta -> applets.moveOrder(kind, delta) },
    onOpenShortcuts: (() -> Unit)? = null,
    settingsBackStack: NavBackStack<SettingsRoute> = remember { NavBackStack(SettingsRoute.ControlCenter) },
    plugins: PluginHost? = null,
    launcherHost: LauncherHost<*>? = null,
    wallpaperHost: WallpaperHost<*>? = null,
) {
    val currentRoute = settingsBackStack.lastOrNull() ?: SettingsRoute.Home
    val allowNotifications = currentRoute == SettingsRoute.ControlCenter
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    var surfacePlaced by remember { mutableStateOf(false) }
    val desiredWidth = if (allowNotifications) NotificationShadeWidth else SettingsDrawerWidth
    val widthAnimatable = remember { Animatable(desiredWidth, Dp.VectorConverter) }
    var animateWidth by remember { mutableStateOf(false) }
    val widthSpatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Dp>()
    LaunchedEffect(surfacePlaced) {
        if (!surfacePlaced) {
            animateWidth = false
            widthAnimatable.snapTo(desiredWidth)
        } else {
            widthAnimatable.snapTo(desiredWidth)
            animateWidth = true
        }
    }
    LaunchedEffect(desiredWidth) {
        if (surfacePlaced && animateWidth) {
            widthAnimatable.animateTo(desiredWidth, widthSpatialSpec)
        } else {
            widthAnimatable.snapTo(desiredWidth)
        }
    }
    val targetDrawerWidth = if (surfacePlaced && animateWidth) widthAnimatable.value else desiredWidth
    val interactive = surfacePlaced && state.isSettled &&
        state.requestedStage != ShadeStage.Closed &&
        state.draggableState.settledValue != ShadeStage.Closed
    val fullControlsInteractive = interactive && state.draggableState.settledValue == ShadeStage.Controls
    val dragModifier = notificationShadeDragModifier(state)
    val controlsHeight = state.draggableState.anchors.positionOf(ShadeStage.Controls)
    val notificationsHeight = state.draggableState.anchors.positionOf(ShadeStage.Notifications)
    val offset = state.draggableState.offset
    val controlsExpansion = when {
        !allowNotifications -> 1f
        !offset.isFinite() || !notificationsHeight.isFinite() || !controlsHeight.isFinite() ||
            controlsHeight <= notificationsHeight -> 0f
        else -> ((offset - notificationsHeight) / (controlsHeight - notificationsHeight))
            .coerceIn(0f, 1f)
    }
    val scrimTarget = if (controlsHeight.isFinite() && controlsHeight > 0f && offset.isFinite()) {
        (offset / controlsHeight).coerceIn(0f, 1f) * 0.32f
    } else {
        0f
    }
    val scrimAlpha by animateFloatAsState(
        targetValue = scrimTarget,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "notificationShadeScrim",
    )
    val scrimInteraction = remember { MutableInteractionSource() }
    val gripInteraction = remember { MutableInteractionSource() }
    val gripLabel = when {
        !allowNotifications -> "Close notifications"
        state.draggableState.settledValue == ShadeStage.Notifications -> "Expand controls"
        else -> "Collapse controls"
    }
    val onGripClick = when {
        !allowNotifications -> onClose
        state.draggableState.settledValue == ShadeStage.Notifications -> onExpandControls
        else -> onCollapseControls
    }

    LaunchedEffect(interactive, currentRoute, notifications, notifications?.notifications) {
        if (interactive && allowNotifications) notifications?.markAllRead()
    }

    Layout(
        modifier = modifier.fillMaxSize().clipToBounds(),
        content = {
            val scrimInput = if (state.isVisible && state.requestedStage != ShadeStage.Closed) {
                Modifier.clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    onClickLabel = "Close notifications",
                    onClick = onClose,
                )
            } else {
                Modifier
            }
            Box(
                Modifier
                    .background(colors.scrim.copy(alpha = scrimAlpha.coerceIn(0f, 0.32f)))
                    .then(scrimInput),
            )
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = colors.surfaceContainerLow.copy(alpha = if (reduceTransparency) 1f else 0.94f),
                contentColor = colors.onSurface,
                modifier = Modifier
                    .imePresentation(InputMethodOwner.NotificationShade)
                    .shellFocusTrap(enabled = interactive)
                    .then(
                        if (surfacePlaced && state.isVisible) {
                            Modifier.testTag("notification-shade-surface")
                        } else {
                            Modifier.clearAndSetSemantics {}
                        },
                    ),
            ) {
                Column(Modifier.fillMaxSize()) {
                    SettingsPanel(
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        applets = applets,
                        onAppletPlacement = onAppletPlacement,
                        keybinds = keybinds,
                        notifications = notifications,
                        iconLoader = iconLoader,
                        currentWorkspaceName = currentWorkspaceName,
                        appletPlacements = appletPlacements,
                        onAddApplet = onAddApplet,
                        onRemoveApplet = onRemoveApplet,
                        onMoveAppletSlot = onMoveAppletSlot,
                        windowGap = windowGap,
                        onWindowGapChange = onWindowGapChange,
                        onExit = onExit,
                        launcherConfigurator = launcherConfigurator,
                        onMoveAppletOrder = onMoveAppletOrder,
                        onOpenShortcuts = onOpenShortcuts,
                        onClose = onClose,
                        backStack = settingsBackStack,
                        headerDragModifier = dragModifier,
                        interactive = interactive,
                        controlsExpansion = controlsExpansion,
                        controlsInteractive = fullControlsInteractive,
                        onExpandControls = onExpandControls,
                        onCollapseControls = onCollapseControls,
                        plugins = plugins,
                        launcherHost = launcherHost,
                        wallpaperHost = wallpaperHost,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .layout { measurable, constraints ->
                                // Keep a compact handle, without consuming body space on tiny outputs.
                                val gripHeight = minOf(
                                    32.dp.roundToPx(),
                                    if (constraints.hasBoundedHeight) constraints.maxHeight / 4 else Int.MAX_VALUE,
                                )
                                val grip = measurable.measure(
                                    constraints.copy(minHeight = gripHeight, maxHeight = gripHeight),
                                )
                                layout(grip.width, grip.height) { grip.place(0, 0) }
                            }
                            .then(dragModifier)
                            .testTag("notification-shade-grip"),
                    ) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .clip(MaterialTheme.shapes.medium)
                                .shellInputGate(interactive, preservePointerInput = true)
                                .shellFocusHighlight(MaterialTheme.shapes.medium)
                                .clickable(
                                    enabled = interactive,
                                    interactionSource = gripInteraction,
                                    indication = ripple(),
                                    role = Role.Button,
                                    onClickLabel = gripLabel,
                                    onClick = onGripClick,
                                )
                                .semantics { contentDescription = gripLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .size(width = 32.dp, height = 4.dp)
                                    .background(colors.onSurfaceVariant.copy(alpha = 0.4f), CircleShape),
                            )
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val outputWidth = constraints.maxWidth
        val outputHeight = constraints.maxHeight
        val topBarHeight = with(density) { TopBarHeight.roundToPx() }
        val surfaceTop = with(density) { (TopBarHeight + 8.dp).roundToPx() }
        val rightMargin = with(density) { 12.dp.roundToPx() }
        val horizontalMargins = with(density) { 24.dp.roundToPx() }
        val bottomAndTop = with(density) { (TopBarHeight + 20.dp).roundToPx() }
        val availableHeight = (outputHeight - bottomAndTop).coerceAtLeast(0)
        val surfaceWidth = minOf(
            with(density) { targetDrawerWidth.roundToPx() },
            (outputWidth - horizontalMargins).coerceAtLeast(0),
        )
        val notificationsHeight = minOf(
            with(density) { 420.dp.toPx() },
            availableHeight * 0.65f,
        )
        // The state caches this geometry and route, so offset-only remeasurement does
        // not replace anchors or redirect an in-flight anchored transaction.
        state.updateAnchors(
            notificationsHeightPx = notificationsHeight,
            controlsHeightPx = availableHeight.toFloat(),
            allowNotifications = allowNotifications,
        )
        val surfaceHeight = state.draggableState.offset
            .takeIf { it.isFinite() }
            ?.coerceIn(0f, availableHeight.toFloat())
            ?.roundToInt() ?: 0
        val placeSurface = surfaceWidth > 0 && surfaceHeight > 0
        surfacePlaced = placeSurface
        val scrim = if (surfaceWidth > 0 && availableHeight > 0 &&
            (placeSurface || scrimAlpha > 0f)
        ) {
            measurables[0].measure(
                Constraints.fixed(outputWidth, (outputHeight - topBarHeight).coerceAtLeast(0)),
            )
        } else {
            null
        }
        val surface = if (placeSurface) {
            measurables[1].measure(Constraints.fixed(surfaceWidth, surfaceHeight))
        } else {
            null
        }
        layout(outputWidth, outputHeight) {
            scrim?.place(0, topBarHeight)
            surface?.place(outputWidth - rightMargin - surfaceWidth, surfaceTop)
        }
    }
}

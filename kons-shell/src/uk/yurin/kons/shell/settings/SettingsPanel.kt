package uk.yurin.kons.shell.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import com.materialkolor.PaletteStyle
import kotlinx.serialization.Serializable
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.plugin.PluginHost
import uk.yurin.kons.plugin.PluginLoadState
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.resources.ic_arrow_back
import uk.yurin.kons.resources.ic_arrow_downward
import uk.yurin.kons.resources.ic_arrow_upward
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_dashboard
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.resources.ic_keyboard
import uk.yurin.kons.resources.ic_language
import uk.yurin.kons.resources.ic_notifications
import uk.yurin.kons.resources.ic_notifications_off
import uk.yurin.kons.resources.ic_palette
import uk.yurin.kons.resources.ic_settings
import uk.yurin.kons.resources.ic_tune
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import uk.yurin.kons.resources.ic_brightness_6
import uk.yurin.kons.resources.ic_lock
import uk.yurin.kons.resources.ic_speed
import uk.yurin.kons.resources.ic_volume_up
import uk.yurin.kons.resources.ic_widgets
import uk.yurin.kons.shell.appearance.LocalMonetSeed
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.chrome.ControlCenter
import uk.yurin.kons.shell.inputmethod.InputMethodSettings
import uk.yurin.kons.shell.interaction.shellInputGate
import uk.yurin.kons.shell.keybind.KeybindSettings
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.plugins.SettingsPluginsScreen
import uk.yurin.kons.wallpaper.WallpaperHost
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.TooltipIconToggleButton
import uk.yurin.kons.shell.ui.keyboardScrollable
import uk.yurin.kons.shell.workspace.AppletPlacement
import uk.yurin.kons.shell.workspace.SlotId

private val PaletteStyles = listOf(
    PaletteStyle.TonalSpot,
    PaletteStyle.Vibrant,
    PaletteStyle.Expressive,
    PaletteStyle.Neutral,
    PaletteStyle.Monochrome,
)

/**
 * Typed Navigation 3 routes for Settings. The backstack is a [NavBackStack]
 * driven by [NavDisplay] with Material You shared-axis horizontal transitions.
 */
@Immutable
@Serializable
internal sealed interface SettingsRoute : NavKey {
    val title: String

    @Serializable
    data object ControlCenter : SettingsRoute {
        override val title: String get() = "Control center"
    }

    @Serializable
    data object Home : SettingsRoute {
        override val title: String get() = "Settings"
    }

    @Serializable
    data object Displays : SettingsRoute {
        override val title: String get() = "Displays"
    }

    @Serializable
    data object Sound : SettingsRoute {
        override val title: String get() = "Sound"
    }

    @Serializable
    data object InputDevices : SettingsRoute {
        override val title: String get() = "Mouse & touchpad"
    }

    @Serializable
    data object LockSecurity : SettingsRoute {
        override val title: String get() = "Lock & security"
    }

    @Serializable
    data object Appearance : SettingsRoute {
        override val title: String get() = "Appearance"
    }

    @Serializable
    data object Applets : SettingsRoute {
        override val title: String get() = "Applets"
    }

    @Serializable
    data object Launcher : SettingsRoute {
        override val title: String get() = "Launcher"
    }

    @Serializable
    data object Keybinds : SettingsRoute {
        override val title: String get() = "Shortcuts"
    }

    @Serializable
    data object InputMethods : SettingsRoute {
        override val title: String get() = "Input methods"
    }

    @Serializable
    data object Plugins : SettingsRoute {
        override val title: String get() = "Plugins"
    }

    @Serializable
    data object Credits : SettingsRoute {
        override val title: String get() = "About & Credits"
    }
}

/**
 * Provides root [LocalLifecycleOwner] and [LocalNavigationEventDispatcherOwner]
 * when the host (such as `CanvasLayersComposeScene` or `ImageComposeScene`)
 * does not install AndroidX host defaults.
 */
@Composable
internal fun ProvideNav3Environment(content: @Composable () -> Unit) {
    val lifecycleOwner = remember {
        object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this).apply {
                currentState = Lifecycle.State.RESUMED
            }
            override val lifecycle: Lifecycle get() = registry
        }
    }
    DisposableEffect(lifecycleOwner) {
        onDispose {
            lifecycleOwner.registry.currentState = Lifecycle.State.DESTROYED
        }
    }
    val dispatcherOwner = LocalNavigationEventDispatcherOwner.current
        ?: rememberNavigationEventDispatcherOwner(parent = null)
    CompositionLocalProvider(
        LocalLifecycleOwner provides lifecycleOwner,
        LocalNavigationEventDispatcherOwner provides dispatcherOwner,
        content = content,
    )
}

/**
 * Settings hub and sub-screens powered by Navigation 3 ([NavDisplay] + [NavBackStack]).
 * Uses grouped surface containers, paired accent content colors, and shared-axis transitions.
 * Full controls are the default; a notification shade supplies its height-driven
 * expansion and enables QS input only after settling at the full controls stage.
 */
@Composable
internal fun SettingsPanel(
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    applets: AppletHost,
    onAppletPlacement: (AppletSpec<*>, AppletPlacementConfig) -> Unit,
    keybinds: KeybindHost,
    windowGap: Dp,
    onWindowGapChange: (Dp) -> Unit,
    onExit: () -> Unit,
    launcherConfigurator: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    notifications: NotificationHost? = null,
    iconLoader: AppIconLoader? = null,
    currentWorkspaceName: String = "current workspace",
    appletPlacements: (AppletSpec<*>) -> List<AppletPlacement> = { emptyList() },
    onAddApplet: (AppletSpec<*>) -> Unit = {},
    onRemoveApplet: (SlotId) -> Unit = {},
    onMoveAppletSlot: (SlotId, Int) -> Unit = { _, _ -> },
    onMoveAppletOrder: (AppletSpec<*>, Int) -> Unit = { kind, delta -> applets.moveOrder(kind, delta) },
    onOpenShortcuts: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    backStack: NavBackStack<SettingsRoute> = remember { NavBackStack(SettingsRoute.Home) },
    headerDragModifier: Modifier = Modifier,
    interactive: Boolean = true,
    controlsExpansion: Float = 1f,
    controlsInteractive: Boolean = true,
    onExpandControls: () -> Unit = {},
    onCollapseControls: (() -> Unit)? = null,
    plugins: PluginHost? = null,
    launcherHost: LauncherHost<*>? = null,
    wallpaperHost: WallpaperHost<*>? = null,
) {
    if (backStack.isEmpty()) {
        backStack.add(SettingsRoute.Home)
    }
    val currentRoute = backStack.lastOrNull() ?: SettingsRoute.Home
    val controlsExpanded = controlsExpansion >= 1f
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(currentRoute, interactive, controlsInteractive) {
        if (!interactive ||
            (currentRoute == SettingsRoute.ControlCenter && controlsInteractive)
        ) return@LaunchedEffect
        withFrameNanos { }
        focusRequester.requestFocus()
    }

    fun navigateTo(route: SettingsRoute) {
        if (backStack.lastOrNull() != route) {
            backStack.add(route)
        }
    }

    fun popBack(): Boolean {
        if (backStack.size > 1) {
            backStack.removeLastOrNull()
            return true
        }
        return false
    }

    ProvideNav3Environment {
        Column(
            modifier
                .fillMaxSize()
                .onKeyEvent { event ->
                    if (!interactive || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when {
                        event.key == Key.Escape -> {
                            if (backStack.size > 1) {
                                popBack()
                            } else if (currentRoute == SettingsRoute.ControlCenter &&
                                controlsExpanded && onCollapseControls != null
                            ) {
                                onCollapseControls()
                                true
                            } else if (onClose != null) {
                                onClose()
                                true
                            } else {
                                false
                            }
                        }
                        event.isAltPressed && event.key == Key.DirectionLeft -> popBack()
                        else -> false
                    }
                }
                .focusRequester(focusRequester)
                .focusable(enabled = interactive),
        ) {
            val showHeader = onClose != null || backStack.size > 1
            val headerEffectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
            val headerSpatialSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
            AnimatedVisibility(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        // Reserve space for the content scroller on very short outputs.
                        val headerMaxHeight = if (constraints.hasBoundedHeight) {
                            constraints.maxHeight / 2
                        } else {
                            constraints.maxHeight
                        }
                        val header = measurable.measure(
                            constraints.copy(minHeight = 0, maxHeight = headerMaxHeight),
                        )
                        layout(header.width, header.height) { header.place(0, 0) }
                    }
                    .clipToBounds(),
                visible = showHeader,
                enter = fadeIn(headerEffectsSpec) + expandVertically(headerSpatialSpec),
                exit = fadeOut(headerEffectsSpec) + shrinkVertically(headerSpatialSpec),
            ) {
                SettingsAdaptiveHeader(
                    currentRoute = currentRoute,
                    title = if (currentRoute == SettingsRoute.ControlCenter && !controlsExpanded) {
                        "Notifications"
                    } else {
                        currentRoute.title
                    },
                    canPop = backStack.size > 1,
                    onBack = { popBack() },
                    notifications = notifications,
                    controlsExpanded = controlsExpanded,
                    onOpenShortcuts = onOpenShortcuts,
                    onOpenSettings = {
                        if (currentRoute == SettingsRoute.ControlCenter) {
                            onExpandControls()
                            navigateTo(SettingsRoute.Home)
                        }
                    },
                    onClose = onClose,
                    dragModifier = headerDragModifier,
                    interactive = interactive,
                )
            }

            val navZIndex = remember { floatArrayOf(0f) }
            val navSpatialSpec = MaterialTheme.motionScheme.fastEffectsSpec<IntOffset>()
            val navEffectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
            NavDisplay(
                backStack = backStack,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                onBack = { if (interactive) popBack() },
                transitionSpec = {
                    ContentTransform(
                        targetContentEnter = slideInHorizontally(
                            animationSpec = navSpatialSpec,
                        ) { it / 4 } + fadeIn(navEffectsSpec),
                        initialContentExit = slideOutHorizontally(
                            animationSpec = navSpatialSpec,
                        ) { -it / 4 } + fadeOut(navEffectsSpec),
                        targetContentZIndex = ++navZIndex[0],
                    )
                },
                popTransitionSpec = {
                    ContentTransform(
                        targetContentEnter = slideInHorizontally(
                            animationSpec = navSpatialSpec,
                        ) { -it / 4 } + fadeIn(navEffectsSpec),
                        initialContentExit = slideOutHorizontally(
                            animationSpec = navSpatialSpec,
                        ) { it / 4 } + fadeOut(navEffectsSpec),
                        targetContentZIndex = ++navZIndex[0],
                    )
                },
                entryProvider = entryProvider {
                    entry<SettingsRoute.ControlCenter> {
                        val isActiveScene = currentRoute == SettingsRoute.ControlCenter
                        ControlCenter(
                            applets = applets,
                            notifications = notifications,
                            iconLoader = iconLoader,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                            controlsExpansion = controlsExpansion,
                            controlsInteractive = interactive && controlsInteractive && isActiveScene,
                            onExpandControls = onExpandControls,
                        )
                    }
                    entry<SettingsRoute.Home> {
                        val isActiveScene = currentRoute == SettingsRoute.Home
                        SettingsHomeScreen(
                            settings = settings,
                            applets = applets,
                            keybinds = keybinds,
                            appletPlacements = appletPlacements,
                            plugins = plugins,
                            launcherHost = launcherHost,
                            wallpaperHost = wallpaperHost,
                            onNavigate = ::navigateTo,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.Displays> {
                        val isActiveScene = currentRoute == SettingsRoute.Displays
                        SettingsDisplaysScreen(
                            settings = settings,
                            onSettingsChange = onSettingsChange,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.Sound> {
                        val isActiveScene = currentRoute == SettingsRoute.Sound
                        SettingsSoundScreen(
                            settings = settings,
                            onSettingsChange = onSettingsChange,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.InputDevices> {
                        val isActiveScene = currentRoute == SettingsRoute.InputDevices
                        SettingsInputDevicesScreen(
                            settings = settings,
                            onSettingsChange = onSettingsChange,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.LockSecurity> {
                        val isActiveScene = currentRoute == SettingsRoute.LockSecurity
                        SettingsLockSecurityScreen(
                            settings = settings,
                            onSettingsChange = onSettingsChange,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.Appearance> {
                        val isActiveScene = currentRoute == SettingsRoute.Appearance
                        SettingsAppearanceScreen(
                            settings = settings,
                            onSettingsChange = onSettingsChange,
                            wallpaperHost = wallpaperHost,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.Applets> {
                        val isActiveScene = currentRoute == SettingsRoute.Applets
                        SettingsAppletsScreen(
                            applets = applets,
                            onAppletPlacement = onAppletPlacement,
                            currentWorkspaceName = currentWorkspaceName,
                            appletPlacements = appletPlacements,
                            onAddApplet = onAddApplet,
                            onRemoveApplet = onRemoveApplet,
                            onMoveAppletSlot = onMoveAppletSlot,
                            onMoveAppletOrder = onMoveAppletOrder,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.Launcher> {
                        val isActiveScene = currentRoute == SettingsRoute.Launcher
                        SettingsLauncherScreen(
                            launcherConfigurator = launcherConfigurator,
                            launcherHost = launcherHost,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.Keybinds> {
                        val isActiveScene = currentRoute == SettingsRoute.Keybinds
                        SettingsKeybindsScreen(
                            keybinds = keybinds,
                            onOpenShortcuts = onOpenShortcuts,
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.InputMethods> {
                        val isActiveScene = currentRoute == SettingsRoute.InputMethods
                        InputMethodSettings(
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                    entry<SettingsRoute.Plugins> {
                        val isActiveScene = currentRoute == SettingsRoute.Plugins
                        if (plugins != null) {
                            SettingsPluginsScreen(
                                plugins = plugins,
                                modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                            )
                        }
                    }
                    entry<SettingsRoute.Credits> {
                        val isActiveScene = currentRoute == SettingsRoute.Credits
                        SettingsCreditsScreen(
                            modifier = Modifier.fillMaxSize().shellInputGate(interactive && isActiveScene),
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun SettingsAdaptiveHeader(
    currentRoute: SettingsRoute,
    title: String,
    canPop: Boolean,
    onBack: () -> Unit,
    notifications: NotificationHost?,
    controlsExpanded: Boolean,
    onOpenShortcuts: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    onClose: (() -> Unit)?,
    dragModifier: Modifier,
    interactive: Boolean,
) {
    Surface(
        color = if (canPop) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.largeIncreased.copy(
            topStart = CornerSize(0.dp),
            topEnd = CornerSize(0.dp),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(
                    start = if (canPop) 8.dp else 20.dp,
                    end = 8.dp,
                    top = if (canPop) 6.dp else 10.dp,
                    bottom = 6.dp,
                ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canPop) {
                Box(Modifier.shellInputGate(interactive)) {
                    TooltipIconButton(
                        icon = Res.drawable.ic_arrow_back,
                        label = if (currentRoute == SettingsRoute.Home) "Back to control center" else "Back to settings",
                        onClick = onBack,
                        enabled = interactive,
                    )
                }
            }
            Box(
                Modifier.weight(1f).heightIn(min = 40.dp).then(dragModifier),
                contentAlignment = Alignment.CenterStart,
            ) {
                val titleFadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
                AnimatedContent(
                    targetState = title,
                    modifier = Modifier.fillMaxWidth(),
                    transitionSpec = {
                        ContentTransform(
                            targetContentEnter = fadeIn(titleFadeSpec),
                            initialContentExit = fadeOut(titleFadeSpec),
                        )
                    },
                    label = "subpageTitle",
                ) { targetTitle ->
                    Text(
                        targetTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Row(
                Modifier.shellInputGate(interactive),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (currentRoute == SettingsRoute.ControlCenter) {
                    if (notifications != null) {
                        TooltipIconToggleButton(
                            icon = if (notifications.doNotDisturb) {
                                Res.drawable.ic_notifications_off
                            } else {
                                Res.drawable.ic_notifications
                            },
                            label = "Do not disturb",
                            checked = notifications.doNotDisturb,
                            onCheckedChange = notifications::setDoNotDisturb,
                            enabled = interactive,
                            modifier = Modifier.testTag("dnd-toggle"),
                            iconSize = 20.dp,
                        )
                    }
                    if (controlsExpanded && onOpenShortcuts != null) {
                        TooltipIconButton(
                            icon = Res.drawable.ic_keyboard,
                            label = "Keyboard shortcuts",
                            onClick = onOpenShortcuts,
                            modifier = Modifier.testTag("open-shortcuts-modal-button"),
                            enabled = interactive,
                            iconSize = 20.dp,
                        )
                    }
                    TooltipIconButton(
                        icon = Res.drawable.ic_settings,
                        label = "Settings",
                        onClick = onOpenSettings,
                        modifier = Modifier.testTag("open-settings-button"),
                        enabled = interactive,
                        iconSize = 20.dp,
                    )
                }
                if (onClose != null) {
                    TooltipIconButton(
                        icon = Res.drawable.ic_close,
                        label = "Close",
                        onClick = onClose,
                        enabled = interactive,
                    )
                }
            }
        }
    }
}

private fun formatPaletteStyleName(style: PaletteStyle): String = when (style) {
    PaletteStyle.TonalSpot -> "Tonal spot"
    else -> style.name
}

@Composable
private fun SettingsHomeScreen(
    settings: SettingsState,
    applets: AppletHost,
    keybinds: KeybindHost,
    appletPlacements: (AppletSpec<*>) -> List<AppletPlacement>,
    plugins: PluginHost?,
    launcherHost: LauncherHost<*>?,
    wallpaperHost: WallpaperHost<*>?,
    onNavigate: (SettingsRoute) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    Column(
        modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionTitle("System")
        SettingsCardGroup {
            SettingsNavigationTile(
                icon = Res.drawable.ic_brightness_6,
                title = "Displays",
                subtitle = "Scale, resolution & rotation",
                onClick = { onNavigate(SettingsRoute.Displays) },
                testTag = "nav-displays",
            )
            HorizontalDivider(color = dividerColor)
            SettingsNavigationTile(
                icon = Res.drawable.ic_volume_up,
                title = "Sound",
                subtitle = "Devices, Bluetooth profiles & volume",
                onClick = { onNavigate(SettingsRoute.Sound) },
                testTag = "nav-sound",
            )
            HorizontalDivider(color = dividerColor)
            SettingsNavigationTile(
                icon = Res.drawable.ic_speed,
                title = "Mouse & touchpad",
                subtitle = buildString {
                    append(if (settings.input.touchpadNaturalScroll) "Natural scroll on" else "Standard scroll")
                    if (settings.input.touchpadTapToClick) append(" · Tap to click")
                },
                onClick = { onNavigate(SettingsRoute.InputDevices) },
                testTag = "nav-input-devices",
            )
            HorizontalDivider(color = dividerColor)
            SettingsNavigationTile(
                icon = Res.drawable.ic_lock,
                title = "Lock & security",
                subtitle = if (settings.lock.autoLockTimeoutMinutes > 0) {
                    "Auto-lock after ${settings.lock.autoLockTimeoutMinutes} min"
                } else if (settings.lock.lockBeforeSleep) {
                    "Lock before sleep"
                } else {
                    "Manual lock"
                },
                onClick = { onNavigate(SettingsRoute.LockSecurity) },
                testTag = "nav-lock-security",
            )
        }

        SectionTitle("Personalization")
        SettingsCardGroup {
            SettingsNavigationTile(
                icon = Res.drawable.ic_palette,
                title = "Appearance",
                subtitle = run {
                    val wallpaperName = if (wallpaperHost != null && wallpaperHost.activeId != wallpaperHost.builtIn.id) {
                        wallpaperHost.activeSpec.label
                    } else {
                        settings.wallpaperKind.label
                    }
                    "$wallpaperName · ${formatPaletteStyleName(settings.paletteStyle)}"
                },
                onClick = { onNavigate(SettingsRoute.Appearance) },
                testTag = "nav-appearance",
            )
            HorizontalDivider(color = dividerColor)
            SettingsNavigationTile(
                icon = Res.drawable.ic_widgets,
                title = "Applets",
                subtitle = run {
                    val placed = applets.enabledApplets.sumOf { appletPlacements(it).size }
                    if (placed > 0) "${applets.enabledApplets.size} enabled · $placed in workspaces"
                    else "${applets.enabledApplets.size} enabled"
                },
                onClick = { onNavigate(SettingsRoute.Applets) },
                testTag = "nav-applets",
            )
            HorizontalDivider(color = dividerColor)
            SettingsNavigationTile(
                icon = Res.drawable.ic_apps,
                title = "Launcher",
                subtitle = if (launcherHost != null && launcherHost.activeId != launcherHost.builtIn.id) {
                    launcherHost.activeLabel
                } else {
                    "${settings.launcher.kind.label} view · ${if (settings.launcher.showPinned) "Pinned apps shown" else "Pinned apps hidden"}"
                },
                onClick = { onNavigate(SettingsRoute.Launcher) },
                testTag = "nav-launcher",
            )
        }

        SectionTitle("Input & shortcuts")
        SettingsCardGroup {
            SettingsNavigationTile(
                icon = Res.drawable.ic_keyboard,
                title = "Shortcuts",
                subtitle = "${keybinds.entries.size} bindings",
                onClick = { onNavigate(SettingsRoute.Keybinds) },
                testTag = "nav-keybinds",
            )
            HorizontalDivider(color = dividerColor)
            SettingsNavigationTile(
                icon = Res.drawable.ic_language,
                title = "Input methods",
                subtitle = "Engines & on-screen keyboard",
                onClick = { onNavigate(SettingsRoute.InputMethods) },
                testTag = "nav-input-methods",
            )
        }

        SectionTitle("Extensions & about")
        SettingsCardGroup {
            if (plugins != null) {
                val activeCount = plugins.records.count { it.state is PluginLoadState.Loaded }
                val pendingCount = plugins.records.count { it.state is PluginLoadState.BlockedByTrust }
                SettingsNavigationTile(
                    icon = Res.drawable.ic_tune,
                    title = "Plugins",
                    subtitle = when {
                        plugins.records.isEmpty() -> "No plugins installed"
                        pendingCount > 0 -> "$activeCount active · $pendingCount untrusted"
                        else -> "$activeCount active of ${plugins.records.size}"
                    },
                    onClick = { onNavigate(SettingsRoute.Plugins) },
                    testTag = "nav-plugins",
                )
                HorizontalDivider(color = dividerColor)
            }
            SettingsNavigationTile(
                icon = Res.drawable.ic_dashboard,
                title = "About & Credits",
                subtitle = "Kons & open-source notices",
                onClick = { onNavigate(SettingsRoute.Credits) },
                testTag = "nav-credits",
            )
        }
    }
}

@Composable
private fun SettingsAppearanceScreen(
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    wallpaperHost: WallpaperHost<*>? = null,
    modifier: Modifier = Modifier,
) {
    val seed = LocalMonetSeed.current
    val scheme = MaterialTheme.colorScheme
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionTitle("Theme")
        SettingsCardGroup {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                SettingSwitch("Dark theme", settings.darkTheme) {
                    onSettingsChange(settings.copy(darkTheme = it))
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Dynamic colors from wallpaper", settings.dynamicColor) {
                    onSettingsChange(settings.copy(dynamicColor = it))
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Reduce transparency", settings.reduceTransparency) {
                    onSettingsChange(settings.copy(reduceTransparency = it))
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionTitle("Palette style")
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(seed, scheme.primary, scheme.secondary, scheme.tertiary).forEach { dotColor ->
                    val animatedDot by animateColorAsState(
                        targetValue = dotColor,
                        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                        label = "paletteHeaderDot",
                    )
                    Box(
                        Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(animatedDot),
                    )
                }
            }
        }
        SettingsCardGroup {
            PaletteStyleSelector(
                selected = settings.paletteStyle,
                onSelect = { onSettingsChange(settings.copy(paletteStyle = it)) },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }

        SectionTitle("Wallpaper")
        if (wallpaperHost != null && wallpaperHost.wallpapers.size > 1) {
            SettingsCardGroup {
                ProviderSelectorList(
                    items = wallpaperHost.wallpapers.map { it.id to it.label },
                    selectedId = wallpaperHost.activeId,
                    onSelect = wallpaperHost::select,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
        SettingsCardGroup {
            Box(Modifier.padding(12.dp)) {
                if (wallpaperHost != null) {
                    wallpaperHost.RenderActiveConfigurator()
                } else {
                    Wallpaper.Configurator(
                        state = settings.wallpaperKind,
                        onSet = { onSettingsChange(settings.copy(wallpaperKind = it)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsAppletsScreen(
    applets: AppletHost,
    onAppletPlacement: (AppletSpec<*>, AppletPlacementConfig) -> Unit,
    currentWorkspaceName: String,
    appletPlacements: (AppletSpec<*>) -> List<AppletPlacement>,
    onAddApplet: (AppletSpec<*>) -> Unit,
    onRemoveApplet: (SlotId) -> Unit,
    onMoveAppletSlot: (SlotId, Int) -> Unit,
    onMoveAppletOrder: (AppletSpec<*>, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AppletConfiguratorList(
            applets = applets,
            onAppletPlacement = onAppletPlacement,
            currentWorkspaceName = currentWorkspaceName,
            appletPlacements = appletPlacements,
            onAddApplet = onAddApplet,
            onRemoveApplet = onRemoveApplet,
            onMoveAppletSlot = onMoveAppletSlot,
            onMoveAppletOrder = onMoveAppletOrder,
        )
    }
}

@Composable
private fun SettingsLauncherScreen(
    launcherConfigurator: @Composable () -> Unit,
    launcherHost: LauncherHost<*>? = null,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (launcherHost != null && launcherHost.launchers.size > 1) {
            SectionTitle("Launcher provider")
            SettingsCardGroup {
                ProviderSelectorList(
                    items = launcherHost.launchers.map { it.id to it.label },
                    selectedId = launcherHost.activeId,
                    onSelect = launcherHost::select,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
        SettingsCardGroup {
            Box(Modifier.padding(16.dp)) {
                if (launcherHost != null) {
                    launcherHost.RenderActiveConfigurator()
                } else {
                    launcherConfigurator()
                }
            }
        }
    }
}

@Composable
private fun ProviderSelectorList(
    items: List<Pair<String, String>>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEach { (id, label) ->
            val selected = id == selectedId
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .background(
                        if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                    )
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { onSelect(id) },
                    )
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                Text(
                    label,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun SettingsKeybindsScreen(
    keybinds: KeybindHost,
    onOpenShortcuts: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        KeybindSettings(host = keybinds, onOpenShortcuts = onOpenShortcuts)
    }
}

@Composable
private fun AppletConfiguratorList(
    applets: AppletHost,
    onAppletPlacement: (AppletSpec<*>, AppletPlacementConfig) -> Unit,
    currentWorkspaceName: String,
    appletPlacements: (AppletSpec<*>) -> List<AppletPlacement>,
    onAddApplet: (AppletSpec<*>) -> Unit,
    onRemoveApplet: (SlotId) -> Unit,
    onMoveAppletSlot: (SlotId, Int) -> Unit,
    onMoveAppletOrder: (AppletSpec<*>, Int) -> Unit,
) {
    val ordered = applets.orderedApplets
    var expandedAppletId by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ordered.forEachIndexed { index, kind ->
            key(kind) {
                val expanded = expandedAppletId == kind.id
                AppletPlacementCard(
                    kind = kind,
                    applets = applets,
                    orderIndex = index,
                    totalCount = ordered.size,
                    expanded = expanded,
                    onToggleExpanded = {
                        expandedAppletId = if (expanded) null else kind.id
                    },
                    placements = appletPlacements(kind),
                    currentWorkspaceName = currentWorkspaceName,
                    onAppletPlacement = onAppletPlacement,
                    onAddApplet = { onAddApplet(kind) },
                    onRemoveApplet = onRemoveApplet,
                    onMoveAppletSlot = onMoveAppletSlot,
                    onMoveAppletOrder = { delta -> onMoveAppletOrder(kind, delta) },
                )
            }
        }
    }
}

@Composable
private fun AppletPlacementCard(
    kind: AppletSpec<*>,
    applets: AppletHost,
    orderIndex: Int,
    totalCount: Int,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    placements: List<AppletPlacement>,
    currentWorkspaceName: String,
    onAppletPlacement: (AppletSpec<*>, AppletPlacementConfig) -> Unit,
    onAddApplet: () -> Unit,
    onRemoveApplet: (SlotId) -> Unit,
    onMoveAppletSlot: (SlotId, Int) -> Unit,
    onMoveAppletOrder: (Int) -> Unit,
) {
    val config = applets.placement(kind)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "appletAccordionChevron",
    )
    val headerColor by animateColorAsState(
        targetValue = if (expanded) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            Color.Transparent
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "appletHeaderColor",
    )
    val headerContentColor by animateColorAsState(
        targetValue = if (expanded) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "appletHeaderContentColor",
    )
    val headerSubtitleColor by animateColorAsState(
        targetValue = if (expanded) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "appletHeaderSubtitleColor",
    )
    SettingsCardGroup {
        Column(Modifier.fillMaxWidth()) {
            Surface(
                color = headerColor,
                contentColor = headerContentColor,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onToggleExpanded),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(30.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        applets.RenderCompact(kind, Modifier.size(18.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            kind.label,
                            style = MaterialTheme.typography.titleSmall,
                            color = headerContentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            if (config.enabled) {
                                buildList {
                                    if (config.inTopbar) add("Top bar")
                                    if (config.inDrawer) add("Controls")
                                    val workspaceNames = placements.map { it.workspaceName }.distinct()
                                    if (workspaceNames.isNotEmpty()) add(workspaceNames.joinToString())
                                }.ifEmpty { listOf("Enabled") }.joinToString(" · ")
                            } else {
                                "Disabled"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = headerSubtitleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = config.enabled,
                        onCheckedChange = { enabled ->
                            onAppletPlacement(kind, config.copy(enabled = enabled))
                        },
                        modifier = Modifier.semantics {
                            contentDescription = "${kind.label} enabled"
                        },
                    )
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("applet-settings-toggle-${kind.id}")
                            .semantics(mergeDescendants = true) {
                                contentDescription = if (expanded) {
                                    "Collapse ${kind.label} settings"
                                } else {
                                    "Expand ${kind.label} settings"
                                }
                                stateDescription = if (expanded) "Expanded" else "Collapsed"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        ShellIcon(
                            Res.drawable.ic_expand_more,
                            contentDescription = null,
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer { rotationZ = chevronRotation },
                            tint = headerSubtitleColor,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
                    expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()),
                exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                    shrinkVertically(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!config.enabled) {
                        Text(
                            text = "Enable ${kind.label} above to configure placement and options.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        SectionTitle("Placement")
                        SettingSwitch("Top bar", config.inTopbar) { inTopbar ->
                            onAppletPlacement(kind, config.copy(inTopbar = inTopbar))
                        }
                        SettingSwitch("Control center", config.inDrawer) { inDrawer ->
                            onAppletPlacement(kind, config.copy(inDrawer = inDrawer))
                        }

                        placements.forEach { placement ->
                            key(placement.slotId) {
                                AppletPlacementRow(
                                    placement = placement,
                                    onRemove = { onRemoveApplet(placement.slotId) },
                                    onMove = { delta -> onMoveAppletSlot(placement.slotId, delta) },
                                )
                            }
                        }
                        FilledTonalButton(
                            onClick = onAddApplet,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ShellIcon(Res.drawable.ic_add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text("Add to $currentWorkspaceName")
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                        SectionTitle("Ordering")
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Display order", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "#${orderIndex + 1} of $totalCount",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TooltipIconButton(
                                    icon = Res.drawable.ic_arrow_upward,
                                    label = "Move ${kind.label} up",
                                    onClick = { onMoveAppletOrder(-1) },
                                    enabled = orderIndex > 0,
                                    iconSize = 18.dp,
                                )
                                TooltipIconButton(
                                    icon = Res.drawable.ic_arrow_downward,
                                    label = "Move ${kind.label} down",
                                    onClick = { onMoveAppletOrder(1) },
                                    enabled = orderIndex < totalCount - 1,
                                    iconSize = 18.dp,
                                )
                            }
                        }

                        if (kind.hasConfigurator) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                            SectionTitle("Options")
                            applets.RenderConfigurator(kind)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppletPlacementRow(
    placement: AppletPlacement,
    onRemove: () -> Unit,
    onMove: (Int) -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(placement.workspaceName, style = MaterialTheme.typography.titleSmall)
                Text(
                    if (placement.activeWorkspace) {
                        "Slot ${placement.slotIndex + 1} · active workspace"
                    } else {
                        "Slot ${placement.slotIndex + 1}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TooltipIconButton(
                icon = Res.drawable.ic_arrow_upward,
                label = "Move ${placement.kind.label} instance in ${placement.workspaceName} earlier",
                onClick = { onMove(-1) },
                iconSize = 18.dp,
            )
            TooltipIconButton(
                icon = Res.drawable.ic_arrow_downward,
                label = "Move ${placement.kind.label} instance in ${placement.workspaceName} later",
                onClick = { onMove(1) },
                iconSize = 18.dp,
            )
            TooltipIconButton(
                icon = Res.drawable.ic_close,
                label = "Remove ${placement.kind.label} from ${placement.workspaceName}",
                onClick = onRemove,
                iconSize = 18.dp,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PaletteStyleSelector(
    selected: PaletteStyle,
    onSelect: (PaletteStyle) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PaletteStyles.forEach { style ->
            FilterChip(
                selected = selected == style,
                onClick = { onSelect(style) },
                label = { Text(formatPaletteStyleName(style)) },
            )
        }
    }
}

/** Material You grouped container card used across Settings. */
@Composable
internal fun SettingsCardGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.largeIncreased,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
private fun SettingsNavigationTile(
    icon: DrawableResource,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    testTag: String,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .testTag(testTag)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            ShellIcon(
                icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ShellIcon(
            Res.drawable.ic_chevron_right,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
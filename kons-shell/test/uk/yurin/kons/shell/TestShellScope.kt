package uk.yurin.kons.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.display.DisplayEffectsHost
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.toEntry
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.Applications
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.Notifications
import uk.yurin.kons.scope.ScreenCapture
import uk.yurin.kons.scope.ShellChrome
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.scope.Shortcuts
import uk.yurin.kons.shell.runtime.capabilities.WindowManagementImpl
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.shell.keybind.coreShellKeybinds
import uk.yurin.kons.shell.workspace.WindowManagerState

/** Tests retain ownership of [coroutineScope] and cancel it when their scene or session closes. */
internal class TestShellScope(
    override val coroutineScope: CoroutineScope,
    wm: WindowManagerState = WindowManagerState(2),
    windowsProvider: () -> List<WindowSlot> = { emptyList() },
    apps: List<DesktopApp> = emptyList(),
    pins: List<DesktopApp> = emptyList(),
    onLaunch: (DesktopApp) -> Unit = {},
    onToggleLauncher: () -> Unit = {},
    onClosePanels: () -> Unit = {},
    iconLoader: AppIconLoader? = null,
    applicationsError: String? = null,
    canEditPins: Boolean = true,
    captureFrame: () -> ImageBitmap? = { null },
    captureOutputDir: Path = Path.of(System.getProperty("java.io.tmpdir"), "kons-test-screenshots"),
    val notificationHost: NotificationHost = NotificationHost(coroutineScope),
    override val notifications: Notifications = NotificationsAdapter(notificationHost),
    override val screenCapture: ScreenCapture = ScreenCaptureHost(
        outputDir = captureOutputDir,
        captureFrame = captureFrame,
        notifications = notifications,
    ),
    override val displayEffects: DisplayEffectsHost = DisplayEffectsHost(),
    override val shortcuts: Shortcuts = object : Shortcuts {
        override fun hint(actionId: String): String? = null
    },
) : ShellScope {
    override val wm = WindowManagementImpl(wm, windowsProvider, onClosePanels)
    override val applications = TestApplications(
        apps, pins, onLaunch, iconLoader, applicationsError, canEditPins,
    )
    override val chrome = object : ShellChrome {
        override fun toggleLauncher() = onToggleLauncher()
        override fun closePanels() = onClosePanels()
    }
}

internal class TestApplications(
    apps: List<DesktopApp>,
    pins: List<DesktopApp>,
    private val onLaunch: (DesktopApp) -> Unit,
    iconLoader: AppIconLoader?,
    error: String?,
    canEditPins: Boolean,
) : Applications {
    override var installed: List<DesktopApp> by mutableStateOf(apps.toList())
    override var pinned: List<DesktopApp> by mutableStateOf(pins.toList())
    override var iconLoader: AppIconLoader? by mutableStateOf(iconLoader)
    override var error: String? by mutableStateOf(error)
    override var canEditPins: Boolean by mutableStateOf(canEditPins)

    val launches = mutableStateListOf<DesktopApp>()
    val pinCalls = mutableStateListOf<DesktopApp>()
    val unpinCalls = mutableStateListOf<DesktopApp>()
    val movePinnedCalls = mutableStateListOf<Pair<DesktopApp, Int>>()

    override fun launch(app: DesktopApp) {
        launches += app
        onLaunch(app)
    }

    override fun pin(app: DesktopApp) {
        if (!canEditPins) return
        pinCalls += app
        if (pinned.none { it.id == app.id }) pinned = pinned + app
    }

    override fun unpin(app: DesktopApp) {
        if (!canEditPins) return
        unpinCalls += app
        pinned = pinned.filterNot { it.id == app.id }
    }

    override fun movePinned(app: DesktopApp, delta: Int) {
        if (!canEditPins) return
        movePinnedCalls += app to delta
        val current = pinned.toMutableList()
        val index = current.indexOfFirst { it.id == app.id }
        if (index < 0) return
        val target = (index + delta).coerceIn(0, current.lastIndex)
        if (target == index) return
        current.add(target, current.removeAt(index))
        pinned = current
    }
}

internal fun keybindHost(store: PreferenceStore? = null): KeybindHost =
    KeybindHost(coreShellKeybinds { }.map { it.toEntry() }, store)

@OptIn(ExperimentalComposeUiApi::class)
internal fun testShellScene(
    width: Int,
    height: Int,
    scope: ShellScope,
    content: @Composable () -> Unit,
): ImageComposeScene = ImageComposeScene(width, height) {
    CompositionLocalProvider(LocalShellScope provides scope, content = content)
}

internal fun <C> testPreferences(current: () -> C, onSet: (C) -> Unit): ComponentPreferences<C> =
    object : ComponentPreferences<C> {
        override val value: C get() = current()
        override fun update(transform: (C) -> C) = onSet(transform(value))
    }

package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.apps.AppLauncher
import uk.yurin.kons.apps.ApplicationRepository
import uk.yurin.kons.apps.ApplicationWatchPaths
import uk.yurin.kons.apps.DesktopAppScanner
import uk.yurin.kons.apps.IconThemeResolver
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.apps.createAppIconLoader
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.display.DisplayEffectsHost
import uk.yurin.kons.notification.DbusNotificationService
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.captureDesktop
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applications.PinnedAppStore
import uk.yurin.kons.shell.applications.iconThemeOverride
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.launcher.ShellLaunchCoordinator
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.ShellStateStore
import uk.yurin.kons.shell.workspace.ShellFocusController
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.hasValidHints
import uk.yurin.kons.shell.workspace.workspaceRenderRecord
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

/** One composition-owned service lifetime; domain hosts retain their own state and policy. */
internal class ShellSession(
    val scope: CoroutineScope,
    val persistenceScope: CoroutineScope,
    val wm: WindowManagerState,
    val drag: ShellDragState,
    private val windowsState: State<List<WindowSlot>>,
    val applications: ApplicationRepository,
    val store: ShellStateStore,
    val settings: SettingsHost,
    val applets: AppletHost,
    val notificationHost: NotificationHost,
    val notifications: NotificationsAdapter,
    val notificationService: DbusNotificationService,
    val screenCapture: ScreenCaptureHost,
    val displayEffects: DisplayEffectsHost,
    val launches: ShellLaunchCoordinator,
    val focus: ShellFocusController,
    val requestExit: () -> Unit,
) {
    val windows: List<WindowSlot> get() = windowsState.value

    // Bindings and scene share a cached projection; the policy remains in workspace.
    val workspaceRender by derivedStateOf {
        val invalidHints = HashSet<WindowId>()
        for (window in windows) if (!window.hasValidHints()) invalidHints += window.id
        workspaceRenderRecord(wm, invalidHints)
    }
}

@Composable
internal fun rememberShellSession(): ShellSession {
    val wlroots = LocalWlroots.current
    val graphics = LocalGraphics.current
    val windows = LocalWindows.current.collectAsState()
    val scope = rememberCoroutineScope()
    val session = remember(wlroots, graphics, windows, scope) {
        val wm = WindowManagerState()
        val persistenceScope = CoroutineScope(
            scope.coroutineContext + Dispatchers.IO + SupervisorJob(scope.coroutineContext[Job]),
        )
        val dirs = XdgDirs()
        val pins = PinnedAppStore(dirs)
        val applications = ApplicationRepository(
            parentScope = scope,
            scanner = DesktopAppScanner(dirs, desktops = listOf("Kons"))::scan,
            defaultPins = PinnedAppStore::defaults,
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs, iconThemeOverride(dirs))) },
            watchPaths = ApplicationWatchPaths.from(dirs),
            loadPins = pins::load,
            savePins = pins::save,
        )
        val store = ShellStateStore(scope = persistenceScope)
        val notificationHost = NotificationHost(scope)
        val notifications = NotificationsAdapter(notificationHost)
        val appLauncher = AppLauncher(configureEnvironment = { environment ->
            wlroots.socketName?.let { environment["WAYLAND_DISPLAY"] = it }
            environment.remove("DISPLAY")
        })
        val launches = ShellLaunchCoordinator(wm, scope, launchApp = appLauncher::launch)
        ShellSession(
            scope = scope,
            persistenceScope = persistenceScope,
            wm = wm,
            drag = ShellDragState(),
            windowsState = windows,
            applications = applications,
            store = store,
            settings = SettingsHost(store),
            applets = AppletHost(BuiltInApplets, store.preferences),
            notificationHost = notificationHost,
            notifications = notifications,
            notificationService = DbusNotificationService(notificationHost, persistenceScope),
            screenCapture = ScreenCaptureHost(
                captureFrame = { graphics?.captureDesktop() },
                notifications = notifications,
            ),
            displayEffects = DisplayEffectsHost(),
            launches = launches,
            focus = ShellFocusController(wm, launches),
            requestExit = wlroots::requestStop,
        )
    }
    DisposableEffect(session) {
        session.applications.start()
        session.notificationService.start()
        onDispose {
            session.notificationService.close()
            session.persistenceScope.cancel()
            session.applications.close()
        }
    }
    LaunchedEffect(session) {
        try {
            session.settings.hydrate()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // Keep the existing in-memory defaults when storage is unavailable.
        }
        try {
            session.applets.hydrate()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // Individual preference decoding already falls back without rewriting bad data.
        }
    }
    return session
}

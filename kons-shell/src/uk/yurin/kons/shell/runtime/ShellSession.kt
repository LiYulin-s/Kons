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
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.apps.AppLauncher
import uk.yurin.kons.apps.ApplicationRepository
import uk.yurin.kons.apps.ApplicationWatchPaths
import uk.yurin.kons.apps.DesktopAppScanner
import uk.yurin.kons.apps.IconThemeResolver
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.apps.createAppIconLoader
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.capture.LocalCaptureService
import uk.yurin.kons.clipboard.ClipboardHost
import uk.yurin.kons.clipboard.LocalClipboardPlatform
import uk.yurin.kons.display.DisplayEffectsHost
import uk.yurin.kons.inputmethod.InputMethodHost
import uk.yurin.kons.inputmethod.rememberInputMethodHost
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.layout.LayoutRegistry
import uk.yurin.kons.lyrics.host.LyricsHost
import uk.yurin.kons.mpris.MediaArtworkLoader
import uk.yurin.kons.mpris.MprisHost
import uk.yurin.kons.plugin.PluginHost
import uk.yurin.kons.plugin.ReservedComponentIds
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.inputmethod.InputMethodPreferenceState
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.builtInLayoutRegistry
import uk.yurin.kons.wallpaper.WallpaperHost
import uk.yurin.kons.notification.DbusNotificationService
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.portal.platform.LocalPortalPlatform
import uk.yurin.kons.runtime.LocalCompositorController
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.captureDesktop
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applications.PinnedAppStore
import uk.yurin.kons.shell.applications.iconThemeOverride
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.launcher.ShellLaunchCoordinator
import uk.yurin.kons.shell.lock.LockScreenController
import uk.yurin.kons.shell.portal.runtime.ShellPortalSession
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.ShellStateStore
import uk.yurin.kons.shell.workspace.ShellFocusController
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.hasValidHints
import uk.yurin.kons.shell.workspace.workspaceRenderRecord
import uk.yurin.kons.system.SystemControlsHost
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
    val layoutRegistry: LayoutRegistry,
    val launcherHost: LauncherHost<LauncherState>,
    val wallpaperHost: WallpaperHost<WallpaperPreferences>,
    val plugins: PluginHost,
    val notificationHost: NotificationHost,
    val notifications: NotificationsAdapter,
    val notificationService: DbusNotificationService,
    val screenCapture: ScreenCaptureHost,
    val displayEffects: DisplayEffectsHost,
    val inputMethod: InputMethodHost,
    val media: MprisHost,
    val lyrics: LyricsHost,
    val mediaArtwork: MediaArtworkLoader,
    val system: SystemControlsHost,
    val clipboard: ClipboardHost,
    val lockScreen: LockScreenController,
    val launches: ShellLaunchCoordinator,
    val focus: ShellFocusController,
    val portal: ShellPortalSession,
    val requestExit: () -> Unit,
    val startPortalEagerly: Boolean = true,
) : AutoCloseable {
    private val closingJob = SupervisorJob()
    private val closingScope = CoroutineScope(scope.coroutineContext.minusKey(Job) + closingJob)
    private val stopped = CompletableDeferred<Unit>()
    private val readyPublished = AtomicBoolean(false)
    private var closing = false
    internal fun tryClaimReadyPublication(): Boolean = readyPublished.compareAndSet(false, true)
    val windows: List<WindowSlot> get() = windowsState.value
    val inputMethodPreferences = InputMethodPreferenceState(store.preferences, scope)

    // Bindings and scene share a cached projection; the policy remains in workspace.
    val workspaceRender by derivedStateOf {
        val invalidHints = HashSet<WindowId>()
        for (window in windows) if (!window.hasValidHints()) invalidHints += window.id
        workspaceRenderRecord(wm, invalidHints)
    }

    override fun close() {
        if (closing) return
        closing = true
        var failure: Throwable? = null
        fun record(error: Throwable) {
            val previous = failure
            if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
        }
        for (resource in listOf<AutoCloseable>(
            plugins,
            lyrics,
            media,
            system,
            clipboard,
            inputMethod,
            inputMethodPreferences,
            portal,
            notificationService,
            applications,
            settings,
        )) {
            try {
                resource.close()
            } catch (error: Throwable) {
                record(error)
            }
        }
        closingScope.launch {
            try {
                plugins.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                lyrics.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                media.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                system.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                clipboard.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                inputMethod.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                portal.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                notificationService.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                settings.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            }
            try {
                inputMethodPreferences.awaitClosed()
            } catch (error: Throwable) {
                record(error)
            } finally {
                persistenceScope.cancel()
                failure?.let(stopped::completeExceptionally) ?: stopped.complete(Unit)
                closingJob.complete()
            }
        }
    }

    suspend fun shutdown() {
        close()
        stopped.await()
    }
}

@Composable
internal fun rememberShellSession(startPortalEagerly: Boolean = true): ShellSession {
    val wlroots = LocalWlroots.current
    val graphics = LocalGraphics.current
    val compositorController = LocalCompositorController.current
    val portalPlatform = LocalPortalPlatform.current
    val capture = LocalCaptureService.current
    val clipboardPlatform = LocalClipboardPlatform.current
    val windows = LocalWindows.current.collectAsState()
    val scope = rememberCoroutineScope()
    val inputMethod = rememberInputMethodHost(scope)
    val session = remember(wlroots, graphics, compositorController, windows, scope, portalPlatform, capture, clipboardPlatform, inputMethod, startPortalEagerly) {
        val layoutRegistry = builtInLayoutRegistry()
        val wm = WindowManagerState(layoutRegistry = layoutRegistry)
        val persistenceScope = CoroutineScope(
            scope.coroutineContext + Dispatchers.IO + SupervisorJob(scope.coroutineContext[Job]),
        )
        val dirs = XdgDirs()
        val pins = PinnedAppStore(dirs)
        val applicationScanner = DesktopAppScanner(dirs, desktops = listOf("Kons"))
        val applications = ApplicationRepository(
            parentScope = scope,
            scanner = applicationScanner::scan,
            defaultPins = PinnedAppStore::defaults,
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs, iconThemeOverride(dirs))) },
            watchPaths = ApplicationWatchPaths.from(dirs),
            loadPins = pins::load,
            savePins = pins::save,
            metadataLookup = applicationScanner::lookupMetadata,
        )
        val store = ShellStateStore(scope = persistenceScope)
        val settings = SettingsHost(store, scope)
        val launcherHost = LauncherHost(Launcher, settings.launcherPreferences, store.preferences)
        val wallpaperHost = WallpaperHost(Wallpaper, settings.wallpaperPreferences, store.preferences)
        val plugins = PluginHost(
            parentScope = scope,
            store = store.preferences,
            dirs = dirs,
            reservedIds = ReservedComponentIds(
                applets = BuiltInApplets.mapTo(HashSet()) { it.id },
                layouts = LayoutKind.entries.mapTo(HashSet()) { it.id },
                launchers = setOf(Launcher.id),
                wallpapers = setOf(Wallpaper.id),
                keybinds = ShellAction.entries.mapTo(HashSet()) { it.id },
            ),
        )
        val notificationHost = NotificationHost(scope)
        val notifications = NotificationsAdapter(notificationHost)
        val appLauncher = AppLauncher(configureEnvironment = { environment ->
            wlroots.socketName?.let { environment["WAYLAND_DISPLAY"] = it }
            environment.remove("DISPLAY")
            environment["XDG_CURRENT_DESKTOP"] = "Kons"
        })
        val launches = ShellLaunchCoordinator(wm, scope, launchApp = appLauncher::launch)
        val mediaHost = MprisHost(scope)
        val lyricsHost = LyricsHost(scope, mediaHost)
        val mediaArtwork = lyricsHost.createArtworkLoader()
        val systemHost = SystemControlsHost(scope)
        val clipboardHost = ClipboardHost(
            parentScope = scope,
            platform = clipboardPlatform,
            storageDir = dirs.dataHome.resolve("kons/clipboard"),
        )
        val lockScreen = LockScreenController(
            scope = scope,
            onLockStateChanged = { locked ->
                compositorController?.setBuiltinLockActive(locked)
                systemHost.setLockedHint(locked)
            },
        )
        ShellSession(
            scope = scope,
            persistenceScope = persistenceScope,
            wm = wm,
            drag = ShellDragState(),
            windowsState = windows,
            applications = applications,
            store = store,
            settings = settings,
            applets = AppletHost(BuiltInApplets, store.preferences),
            layoutRegistry = layoutRegistry,
            launcherHost = launcherHost,
            wallpaperHost = wallpaperHost,
            plugins = plugins,
            notificationHost = notificationHost,
            notifications = notifications,
            notificationService = DbusNotificationService(notificationHost, scope),
            screenCapture = ScreenCaptureHost(
                captureFrame = { graphics?.captureDesktop() },
                notifications = notifications,
            ),
            displayEffects = DisplayEffectsHost(),
            inputMethod = inputMethod,
            media = mediaHost,
            lyrics = lyricsHost,
            mediaArtwork = mediaArtwork,
            system = systemHost,
            clipboard = clipboardHost,
            lockScreen = lockScreen,
            launches = launches,
            focus = ShellFocusController(wm, launches),
            portal = ShellPortalSession(scope, portalPlatform, applications, notificationHost, settings, store.preferences, capture),
            requestExit = wlroots::requestStop,
            startPortalEagerly = startPortalEagerly,
        )
    }
    DisposableEffect(session) {
        val shutdown = portalPlatform.onShutdown(session::shutdown)
        session.inputMethod.start()
        session.applications.start()
        session.media.start()
        session.lyrics.start()
        session.system.start()
        session.clipboard.start()
        onDispose {
            session.close()
            // Keep the shutdown barrier registered until its asynchronous IO has drained.
            val cleanupJob = SupervisorJob()
            val cleanup = CoroutineScope(wlroots.dispatcher + cleanupJob)
            cleanup.launch {
                try {
                    session.shutdown()
                } finally {
                    shutdown.close()
                    cleanupJob.complete()
                }
            }
        }
    }
    LaunchedEffect(session.portal.control) {
        session.portal.control.start().exceptionOrNull()?.let { error ->
            System.err.println("Kons control service unavailable: ${error.message}")
        }
    }
    LaunchedEffect(session) {
        val readyPath = System.getenv("KONS_SESSION_READY_FILE")?.takeIf { it.isNotEmpty() }
            ?: return@LaunchedEffect
        if (!session.tryClaimReadyPublication()) return@LaunchedEffect
        try {
            session.portal.control.start().getOrThrow()
            session.notificationService.start().getOrThrow()
            session.portal.start().getOrThrow()
            val socket = wlroots.socketName?.takeIf { it.isNotEmpty() }
                ?: wlroots.state.first { !it.socketName.isNullOrEmpty() }.socketName!!
            writeSessionReady(socket, readyPath)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            System.err.println("Kons session startup failed: ${error.message}")
            session.requestExit()
        }
    }
    LaunchedEffect(session.notificationService) {
        session.notificationService.start().exceptionOrNull()?.let { error ->
            System.err.println("Kons notification service unavailable: ${error.message}")
        }
    }
    LaunchedEffect(session) {
        try {
            session.applets.hydrate()
            session.launcherHost.hydrate()
            session.wallpaperHost.hydrate()
            session.plugins.hydrateAndScan()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // Individual preference decoding already falls back without rewriting bad data.
        }
    }
    return session
}

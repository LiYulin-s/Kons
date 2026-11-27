package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.materialkolor.PaletteStyle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.semantics.SemanticsOwner
import java.lang.foreign.Arena
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import uk.yurin.kons.runtime.ComposeSceneHost
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_pointer_axis_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_button_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_motion_absolute_event
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.runtime.captureDesktop
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.encodePng
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.applet.applet
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.toEntry
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.preferences.PreferenceKey
import uk.yurin.kons.scope.ScreenCaptureRecord
import uk.yurin.kons.shell.runtime.ShellSession
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.appearance.WallpaperRenderer
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.applets.inputmethod.InputMethodApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotPreferences
import uk.yurin.kons.shell.chrome.TopBarHeight
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherKind
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.launcher.LaunchReplacement
import uk.yurin.kons.shell.launcher.ShellLaunchCoordinator
import uk.yurin.kons.shell.launcher.ShellLaunchPhase
import uk.yurin.kons.shell.notification.NotificationToastOverlay
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.settings.ShellStateStore
import uk.yurin.kons.shell.settings.preferencesKey
import uk.yurin.kons.shell.workspace.ShellFocusController
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.window.WindowId

class AppletModelTest {
    private val json = Json {
        classDiscriminator = "class"
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    @TempDir
    lateinit var tmp: Path

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    @Test
    fun settingsRoundTripAndUnknownEnumsFallBack() {
        val settings = SettingsState(
            darkTheme = false,
            dynamicColor = false,
            paletteStyle = PaletteStyle.Vibrant,
            wallpaperKind = WallpaperPreferences(WallpaperKind.Ember),
            reduceTransparency = true,
        )
        val encoded = json.encodeToString(SettingsState.serializer(), settings)
        assertEquals(settings, json.decodeFromString(SettingsState.serializer(), encoded))

        val fallback = json.decodeFromString(
            SettingsState.serializer(),
            """{"paletteStyle":"DoesNotExist","wallpaperKind":"Nope"}""",
        )
        assertEquals(PaletteStyle.TonalSpot, fallback.paletteStyle)
        assertEquals(WallpaperPreferences(), fallback.wallpaperKind)
    }

    @Test
    fun launcherSettingsRoundTripAndNormalizeWithoutLegacyPayloadLoss() {
        val settings = SettingsState(
            launcher = LauncherState(showPinned = false, gridMinCellWidthDp = 128, kind = LauncherKind.List),
        )
        val encoded = json.encodeToString(SettingsState.serializer(), settings)
        assertEquals(settings, json.decodeFromString(SettingsState.serializer(), encoded))

        val legacy = json.decodeFromString(SettingsState.serializer(), """{"darkTheme":false}""")
        assertEquals(LauncherState(), legacy.launcher, "an old payload keeps the previous launcher behaviour")

        val unknownKind = json.decodeFromString(
            SettingsState.serializer(),
            """{"launcher":{"kind":"NonExistentLauncherKind"}}""",
        )
        assertEquals(LauncherKind.Grid, unknownKind.launcher.kind)

        val host = SettingsHost(null)
        host.update(SettingsState(launcher = LauncherState(gridMinCellWidthDp = 0)))
        assertEquals(LauncherState.MinGridCellWidthDp, host.state.launcher.gridMinCellWidthDp)
        assertTrue(host.state.launcher.showPinned)
        assertTrue(host.state.darkTheme)

        host.update(SettingsState(launcher = LauncherState(gridMinCellWidthDp = 999)))
        assertEquals(LauncherState.MaxGridCellWidthDp, host.state.launcher.gridMinCellWidthDp)
    }


    @Test
    fun moveOrderThenToggleConfigPreservesNewOrder() {
        val host = AppletHost(BuiltInApplets, null)
        assertEquals(BuiltInApplets, host.orderedApplets)
        val tail = BuiltInApplets.drop(2)

        assertTrue(host.moveOrder(ScreenshotApplet, -1))
        assertEquals(listOf(ScreenshotApplet, BrightnessApplet) + tail, host.orderedApplets)

        host.setPlacement(ScreenshotApplet, host.placement(ScreenshotApplet).copy(inTopbar = false))
        assertEquals(
            listOf(ScreenshotApplet, BrightnessApplet) + tail,
            host.orderedApplets,
            "changing topbar placement must not revert the moved order",
        )
        assertEquals(
            (listOf(BrightnessApplet) + tail).filter { host.placement(it).inTopbar },
            host.topbarApplets,
        )
        assertEquals(
            (listOf(ScreenshotApplet, BrightnessApplet) + tail).filter { host.placement(it).inDrawer },
            host.drawerApplets,
        )
    }

    @Test
    fun preferencesPersistAndLoadIndependentlyInShellStateStore() = runBlocking {
        val file = tmp.resolve("slices.preferences_pb").toFile()
        val screenshotPreferences = PreferenceKey(
            key = "applet.state.${ScreenshotApplet.id}",
            serializer = ScreenshotPreferences.serializer(),
            default = { ScreenshotPreferences() },
        )
        val screenshotPlacement = PreferenceKey(
            key = "applet.config.${ScreenshotApplet.id}",
            serializer = AppletPlacementConfig.serializer(),
            default = { AppletPlacementConfig() },
        )
        val settings = SettingsState(reduceTransparency = true, wallpaperKind = WallpaperPreferences(WallpaperKind.Ember))
        val launcher = LauncherState(showPinned = false, gridMinCellWidthDp = 132, kind = LauncherKind.List)
        val placement = AppletPlacementConfig(enabled = true, inTopbar = false, inDrawer = true, order = 1)
        val writerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = ShellStateStore(scope = writerScope, file = file)
            store.preferences.save(
                PreferenceKey("settings", SettingsState.serializer(), { SettingsState() }),
                settings,
            )
            store.preferences.save(Wallpaper.preferencesKey(), WallpaperPreferences(WallpaperKind.Forest))
            store.preferences.save(Launcher.preferencesKey(), launcher)
            store.preferences.save(screenshotPreferences, ScreenshotPreferences(notifyOnCapture = false))
            store.preferences.save(screenshotPlacement, placement)
        } finally {
            writerScope.coroutineContext.job.cancelAndJoin()
        }

        val readerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val reloaded = ShellStateStore(scope = readerScope, file = file)
            assertEquals(WallpaperPreferences(WallpaperKind.Forest), reloaded.preferences.load(Wallpaper.preferencesKey()))
            assertEquals(launcher, reloaded.preferences.load(Launcher.preferencesKey()))
            assertEquals(
                ScreenshotPreferences(notifyOnCapture = false),
                reloaded.preferences.load(screenshotPreferences),
            )
            assertEquals(placement, reloaded.preferences.load(screenshotPlacement))
            assertEquals(
                settings.copy(wallpaperKind = WallpaperPreferences(WallpaperKind.Forest), launcher = launcher),
                reloaded.loadSettings(),
            )
            assertFalse(
                reloaded.preferences.strings().containsKey("applet.state.${BrightnessApplet.id}"),
                "session display effects have no preference payload",
            )
        } finally {
            readerScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun screenshotAppletConsumesShellScopeWritesPngAndPostsNotification() {
        val failure = AtomicReference<Throwable?>()
        val scope = CoroutineScope(
            SceneDispatcher + SupervisorJob() + CoroutineExceptionHandler { _, error -> failure.compareAndSet(null, error) },
        )
        val applets = AppletHost(BuiltInApplets, null)
        val keybinds = KeybindHost(applets.keybinds.values.map { it.toEntry() }, null)
        runBlocking { keybinds.hydrate() }
        val notifications = NotificationHost(scope, clock = { 1_700_000_000_000L })
        val notificationCapability = NotificationsAdapter(notifications)
        val shotsDir = tmp.resolve("screenshots")
        val frameBitmap = WallpaperRenderer.render(WallpaperKind.Aurora)
        val captureHost = ScreenCaptureHost(
            outputDir = shotsDir,
            captureFrame = { frameBitmap },
            notifications = notificationCapability,
            clock = { 1_700_000_000_123L },
        )
        val shellScope = TestShellScope(
            coroutineScope = scope,
            notificationHost = notifications,
            notifications = notificationCapability,
            screenCapture = captureHost,
            shortcuts = keybinds,
        )
        var time = 0L
        fun ImageComposeScene.frame(deltaMs: Long = 16) {
            Snapshot.sendApplyNotifications()
            time += deltaMs
            SceneDispatcher.advanceTo(time)
            render(time * 1_000_000).close()
            failure.get()?.let { throw AssertionError("Screenshot UI coroutine failed", it) }
        }
        fun findTag(node: SemanticsNode, tag: String): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
            return node.children.firstNotNullOfOrNull { findTag(it, tag) }
        }
        fun findText(node: SemanticsNode, text: String): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
            return node.children.firstNotNullOfOrNull { findText(it, text) }
        }

        val scene = ImageComposeScene(420, 480) {
            CompositionLocalProvider(LocalShellScope provides shellScope) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        applets.RenderFull(
                            spec = ScreenshotApplet,
                            modifier = Modifier.fillMaxSize(),
                        )
                        NotificationToastOverlay(
                            host = notifications,
                            modifier = Modifier.align(Alignment.TopEnd),
                        )
                    }
                }
            }
        }
        try {
            scene.frame()
            val root = scene.semanticsOwners.single().rootSemanticsNode
            assertNotNull(findText(root, "PrintScreen"), "Screenshot button renders live shortcut hint from ShellScope")
            val captureButton = assertNotNull(findTag(root, "capture-screen-button"))
            val center = captureButton.boundsInRoot.center
            scene.sendPointerEvent(
                PointerEventType.Press,
                center,
                timeMillis = time,
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary,
            )
            scene.frame()
            scene.sendPointerEvent(
                PointerEventType.Release,
                center,
                timeMillis = time,
                buttons = PointerButtons(),
                button = PointerButton.Primary,
            )
            val deadline = System.nanoTime() + 10_000_000_000L
            while (captureHost.lastCapture == null || captureHost.isCapturing) {
                scene.frame()
                check(System.nanoTime() < deadline) { "Timed out waiting for screenshot capture" }
                Thread.sleep(10)
            }
            scene.frame()
            val record = assertNotNull(captureHost.lastCapture)
            assertTrue(Files.isRegularFile(record.path), "Screenshot PNG must exist on disk: ${record.path}")
            assertPngDimensions(record.path, frameBitmap.width, frameBitmap.height)
            assertEquals(frameBitmap.width, record.width)
            assertEquals(frameBitmap.height, record.height)
            assertEquals(1, notifications.notifications.size)
            assertEquals("Screenshot saved", notifications.notifications.single().summary)
            assertNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "1600×1000"))
            var toastFrames = 0
            while (findText(scene.semanticsOwners.single().rootSemanticsNode, "Screenshot saved") == null) {
                check(toastFrames++ < 120) { "Screenshot notification never became visible" }
                scene.frame()
            }
            failure.get()?.let { throw AssertionError("Screenshot UI coroutine failed", it) }
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun rootShellScopeLaunchesAppIntoActiveWorkspaceAndReplacesSlotOnWindowMap() {
        val failure = AtomicReference<Throwable?>()
        val scope = CoroutineScope(
            SceneDispatcher + SupervisorJob() + CoroutineExceptionHandler { _, error -> failure.compareAndSet(null, error) },
        )
        val wm = WindowManagerState(2)
        wm.activateWorkspaceIndex(1)
        val targetWorkspace = wm.activeWorkspaceId
        var panelsOpen = true
        val launchedApps = mutableListOf<DesktopApp>()
        val coordinator = ShellLaunchCoordinator(wm, scope, launchApp = { app ->
            launchedApps += app
            Result.success(Unit)
        })
        val focusController = ShellFocusController(wm, coordinator)
        val targetApp = DesktopApp(
            id = "konsole.desktop",
            name = "Konsole",
            genericName = "Terminal",
            comment = null,
            icon = null,
            exec = "konsole",
            workingDirectory = null,
            terminal = false,
            keywords = emptyList(),
            categories = emptyList(),
            source = Path.of("/usr/share/applications/konsole.desktop"),
        )
        val shellScope = TestShellScope(
            coroutineScope = scope,
            wm = wm,
            apps = listOf(targetApp),
            onClosePanels = { panelsOpen = false },
            onLaunch = { app ->
                focusController.launchApp(
                    app = app,
                    windows = emptyList(),
                    overlayOpen = panelsOpen,
                    onCloseOverlays = { panelsOpen = false },
                )
            },
        )
        val quickLaunchApplet = applet(
            id = "quick-launch",
            label = "Quick Launch",
        ) {
            compact { _, _ -> }
            full { _, _ ->
                androidx.compose.material3.Button(
                    onClick = {
                        applications.installed.firstOrNull()?.let(applications::launch)
                    },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    androidx.compose.material3.Text("Launch first app")
                }
            }
        }
        val applets = AppletHost(listOf(quickLaunchApplet), null)
        var time = 0L
        fun ImageComposeScene.frame(deltaMs: Long = 16) {
            Snapshot.sendApplyNotifications()
            time += deltaMs
            SceneDispatcher.advanceTo(time)
            render(time * 1_000_000).close()
            failure.get()?.let { throw AssertionError("Launch UI coroutine failed", it) }
        }
        val scene = ImageComposeScene(240, 120) {
            CompositionLocalProvider(LocalShellScope provides shellScope) {
                MaterialTheme {
                    applets.RenderFull(quickLaunchApplet, Modifier.fillMaxSize())
                }
            }
        }
        try {
            scene.frame()
            scene.sendPointerEvent(
                PointerEventType.Press,
                Offset(120f, 60f),
                timeMillis = time,
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary,
            )
            scene.frame()
            scene.sendPointerEvent(
                PointerEventType.Release,
                Offset(120f, 60f),
                timeMillis = time,
                buttons = PointerButtons(),
                button = PointerButton.Primary,
            )
            scene.frame()
            assertFalse(panelsOpen, "launching through applications closes the active shell panel")
            assertEquals(listOf(targetApp), shellScope.applications.launches)
            assertEquals(listOf(targetApp), launchedApps)
            val launcherSlot = assertNotNull(wm.activeLauncher(), "applications.launch must place a launcher slot")
            assertEquals(targetWorkspace, wm.workspaceOf(launcherSlot))
            assertEquals(launcherSlot, wm.focusedSlot)
            assertEquals(ShellLaunchPhase.Launching(targetApp), coordinator.states[launcherSlot])

            // When the native window maps, it replaces the launcher slot in place.
            val mappedWindow = WindowId(77)
            val replacements = coordinator.onWindows(listOf(mappedWindow))
            assertEquals(listOf(LaunchReplacement(launcherSlot, mappedWindow)), replacements)
            assertEquals(WorkspaceContent.Window(mappedWindow), wm.entry(launcherSlot)?.content)
            assertEquals(targetWorkspace, wm.workspaceOf(launcherSlot), "mapping preserves the target workspace")
            failure.get()?.let { throw AssertionError("Launch UI coroutine failed", it) }
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun liveWlrootsGraphicsCaptureDesktopDoesNotCrash() {
        if (System.getenv("WLR_BACKENDS") == null) return
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifacts = Files.createDirectories(repo.resolve("build/native-smoke/applets"))
        val draws = AtomicLong()
        val dirtyEpoch = mutableIntStateOf(0)
        val ready = CompletableFuture<Pair<WlrootsBackend, ShellSession>>()
        val captureComposed = AtomicReference<(() -> ImageBitmap?)?>()
        val failure = AtomicReference<Throwable?>()
        val owner = Thread({
            try {
                uk.yurin.kons.runtime.runCompose {
                    val backend = uk.yurin.kons.runtime.LocalWlroots.current
                    val graphics = LocalGraphics.current
                    val session = rememberShellSession()
                    DisposableEffect(session) {
                        val observer = session.scope.coroutineContext.job.invokeOnCompletion { error ->
                            if (error != null && error !is CancellationException) failure.compareAndSet(null, error)
                        }
                        onDispose { observer.dispose() }
                    }
                    SideEffect {
                        captureComposed.set { graphics?.captureDesktop() }
                        if (!ready.isDone) ready.complete(backend to session)
                    }
                    Box(
                        Modifier.fillMaxSize().drawWithContent {
                            dirtyEpoch.intValue
                            drawContent()
                            draws.incrementAndGet()
                        },
                    ) {
                        KonsShell(ShellPreview.Applets, session)
                    }
                }
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                ready.completeExceptionally(error)
            }
        }, "kons-capture-smoke")
        owner.start()
        var backendRef: WlrootsBackend? = null
        val createdShots = mutableSetOf<Path>()
        try {
            val (backend, session) = ready.get(15, TimeUnit.SECONDS)
            backendRef = backend
            fun <T> onOwner(block: () -> T): T {
                val future = CompletableFuture<T>()
                backend.dispatcher.dispatch(EmptyCoroutineContext, Runnable {
                    try {
                        future.complete(block())
                    } catch (error: Throwable) {
                        future.completeExceptionally(error)
                    }
                })
                return future.get(10, TimeUnit.SECONDS)
            }
            fun await(label: String, condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (true) {
                    failure.get()?.let { throw AssertionError("Compositor failed during $label", it) }
                    backend.failure?.let { throw AssertionError("Backend failed during $label", it) }
                    if (onOwner(condition)) return
                    check(System.nanoTime() < deadline) {
                        onOwner {
                            "Timed out waiting for $label; capture=${session.screenCapture.lastCapture?.path}, " +
                                "capturing=${session.screenCapture.isCapturing}, " +
                                "notifications=${session.notificationHost.notifications.map { it.summary }}, " +
                                "output=${backend.desktopBounds}, draws=${draws.get()}"
                        }
                    }
                    Thread.sleep(15)
                }
            }
            val composeHost = onOwner { reflectCall(backend.events, "getHost") as ComposeSceneHost }
            val input = onOwner { reflectCall(backend.events, "getInput")!! }
            fun semanticNodes(): List<SemanticsNode> {
                composeHost.beforeInput()
                val scene: ComposeScene = composeHost.scene
                val owners = ArrayList<Any>()
                owners += reflectField(scene, "mainOwner")!!
                for (attached in reflectField(scene, "layers") as List<*>) {
                    owners += reflectCall(attached!!, "getOwner")!!
                }
                val result = ArrayList<SemanticsNode>()
                fun visit(node: SemanticsNode) {
                    result += node
                    node.children.forEach(::visit)
                }
                owners.forEach { owner ->
                    visit((reflectCall(owner, "getSemanticsOwner") as SemanticsOwner).rootSemanticsNode)
                }
                return result
            }
            fun visibleNodes(): List<SemanticsNode> = semanticNodes().filter { node ->
                val bounds = node.boundsInWindow
                val output = backend.desktopBounds
                bounds.width > 1f && bounds.height > 1f &&
                    bounds.center.x in 0f..<output.width.toFloat() &&
                    bounds.center.y in 0f..<output.height.toFloat()
            }
            fun SemanticsNode.hasText(text: String): Boolean =
                config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
            fun SemanticsNode.hasDescription(description: String): Boolean =
                description in config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            fun SemanticsNode.hasTag(tag: String): Boolean = config.getOrNull(SemanticsProperties.TestTag) == tag
            fun repaint() {
                val before = draws.get()
                onOwner {
                    dirtyEpoch.intValue++
                    Snapshot.sendApplyNotifications()
                    reflectCall(backend.events, "invalidate")
                    backend.invalidateOutputs()
                }
                await("presented frame") { draws.get() > before }
            }
            fun nativeMove(position: Offset) {
                val output = backend.desktopBounds
                Arena.ofConfined().use { arena ->
                    val event = wlr_pointer_motion_absolute_event.allocate(arena)
                    wlr_pointer_motion_absolute_event.time_msec(event, (System.nanoTime() / 1_000_000L).toInt())
                    wlr_pointer_motion_absolute_event.x(event, (position.x / output.width).toDouble())
                    wlr_pointer_motion_absolute_event.y(event, (position.y / output.height).toDouble())
                    reflectCall(input, "handlePointerMotionAbsolute", event)
                    reflectCall(input, "handlePointerFrame")
                }
            }
            fun nativeButton(pressed: Boolean) {
                Arena.ofConfined().use { arena ->
                    val event = wlr_pointer_button_event.allocate(arena)
                    wlr_pointer_button_event.time_msec(event, (System.nanoTime() / 1_000_000L).toInt())
                    wlr_pointer_button_event.button(event, 0x110)
                    wlr_pointer_button_event.state(
                        event,
                        if (pressed) C.WL_POINTER_BUTTON_STATE_PRESSED() else C.WL_POINTER_BUTTON_STATE_RELEASED(),
                    )
                    reflectCall(input, "handlePointerButton", event)
                    reflectCall(input, "handlePointerFrame")
                }
            }
            fun nativeClick(position: Offset) {
                // Two native event-loop turns, not a Semantics OnClick or an offscreen pointer event.
                onOwner {
                    nativeMove(position)
                    nativeButton(pressed = true)
                    Snapshot.sendApplyNotifications()
                    reflectCall(backend.events, "invalidate")
                }
                onOwner {
                    // Guarantee a dirty frame immediately before release. Capture must not
                    // synchronously re-enter Compose recording from this input flush.
                    dirtyEpoch.intValue++
                    Snapshot.sendApplyNotifications()
                    reflectCall(backend.events, "invalidate")
                    nativeButton(pressed = false)
                }
            }
            fun nativeScroll(position: Offset, amount: Double) {
                onOwner {
                    nativeMove(position)
                    Arena.ofConfined().use { arena ->
                        val event = wlr_pointer_axis_event.allocate(arena)
                        wlr_pointer_axis_event.time_msec(event, (System.nanoTime() / 1_000_000L).toInt())
                        wlr_pointer_axis_event.source(event, C.WL_POINTER_AXIS_SOURCE_WHEEL())
                        wlr_pointer_axis_event.orientation(event, C.WL_POINTER_AXIS_VERTICAL_SCROLL())
                        wlr_pointer_axis_event.relative_direction(event, C.WL_POINTER_AXIS_RELATIVE_DIRECTION_IDENTICAL())
                        wlr_pointer_axis_event.delta(event, amount)
                        wlr_pointer_axis_event.delta_discrete(event, if (amount > 0) 120 else -120)
                        reflectCall(input, "handlePointerAxis", event)
                        reflectCall(input, "handlePointerFrame")
                    }
                }
            }
            fun stableTarget(label: String, matches: (SemanticsNode) -> Boolean): Rect {
                var previous: Rect? = null
                var stableSince = 0L
                await("stable native pointer target: $label") {
                    val bounds = visibleNodes().firstOrNull(matches)?.boundsInWindow
                    if (bounds != previous) {
                        previous = bounds
                        stableSince = System.nanoTime()
                    }
                    bounds != null && System.nanoTime() - stableSince >= TimeUnit.MILLISECONDS.toNanos(80)
                }
                return onOwner { visibleNodes().first(matches).boundsInWindow }
            }
            fun click(label: String, fraction: Float = 0.5f, matches: (SemanticsNode) -> Boolean) {
                val bounds = stableTarget(label, matches)
                nativeClick(Offset(bounds.left + bounds.width * fraction, bounds.center.y))
            }
            fun clickText(text: String) = click(text) { it.hasText(text) }
            fun clickTag(tag: String) = click(tag) { it.hasTag(tag) }
            fun clickToggle(label: String) = click(label) {
                (it.hasText(label) || it.hasDescription(label)) &&
                    it.config.getOrNull(SemanticsProperties.ToggleableState) != null
            }
            fun clickChip(label: String) = click("$label topbar chip") {
                it.hasDescription(label) && it.config.getOrNull(SemanticsProperties.StateDescription) != null
            }
            fun slider(node: SemanticsNode): Boolean =
                node.hasDescription("Brightness") &&
                    node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null
            fun toggleIs(label: String, state: ToggleableState): Boolean = visibleNodes().any {
                (it.hasText(label) || it.hasDescription(label)) &&
                    it.config.getOrNull(SemanticsProperties.ToggleableState) == state
            }
            fun dndIs(state: ToggleableState): Boolean =
                visibleNodes().singleOrNull { it.hasTag("dnd-toggle") }?.let {
                    it.hasDescription("Do not disturb") &&
                        it.config.getOrNull(SemanticsProperties.ToggleableState) == state
                } == true
            fun preserveCapture(record: ScreenCaptureRecord, fileName: String) {
                createdShots.add(record.path)
                val output = onOwner { backend.desktopBounds }
                assertPngDimensions(record.path, output.width, output.height)
                assertEquals(output.width, record.width)
                assertEquals(output.height, record.height)
                Files.copy(record.path, artifacts.resolve(fileName), StandardCopyOption.REPLACE_EXISTING)
            }
            fun composedFrame(): ByteArray {
                val capture = assertNotNull(captureComposed.get(), "Native graphics capture is required")
                return assertNotNull(encodePng(assertNotNull(capture(), "A real composed desktop frame is required")))
            }
            fun preserveComposed(fileName: String, capturedFrame: ByteArray? = null) {
                val bytes = capturedFrame ?: run {
                    repaint()
                    onOwner(::composedFrame)
                }
                val path = artifacts.resolve(fileName)
                Files.write(path, bytes)
                val output = onOwner { backend.desktopBounds }
                assertPngDimensions(path, output.width, output.height)
            }
            fun awaitIdle(label: String) {
                var previous = draws.get()
                var stableSince = System.nanoTime()
                await("settled native rendering: $label") {
                    val current = draws.get()
                    if (current != previous) {
                        previous = current
                        stableSince = System.nanoTime()
                    }
                    System.nanoTime() - stableSince >= TimeUnit.MILLISECONDS.toNanos(150)
                }
            }
            fun surfaceBounds(tag: String): Rect =
                assertNotNull(semanticNodes().singleOrNull { it.hasTag(tag) }, "Missing animated Surface: $tag")
                    .boundsInWindow

            fun openMorph(tag: String, openLabel: String, panelWidth: Float, filePrefix: String) {
                val closed = onOwner { surfaceBounds(tag) }
                preserveComposed("$filePrefix-closed.png")
                val expectedWidth = onOwner { panelWidth.coerceAtMost(backend.desktopBounds.width - 24f) }
                val minimumMidWidth = closed.width + (expectedWidth - closed.width) * 0.25f
                val maximumMidWidth = closed.width + (expectedWidth - closed.width) * 0.75f
                val before = draws.get()
                click(openLabel) { it.config.getOrNull(SemanticsActions.OnClick)?.label == openLabel }
                var midBounds: Rect? = null
                var midFrame: ByteArray? = null
                await("presented intermediate $tag geometry") {
                    val bounds = surfaceBounds(tag)
                    if (draws.get() > before && bounds.width in minimumMidWidth..maximumMidWidth) {
                        midBounds = bounds
                        // Snapshot the already-recorded native frame in this owner turn,
                        // rather than repainting and advancing past the intermediate geometry.
                        midFrame = composedFrame()
                        true
                    } else {
                        false
                    }
                }
                preserveComposed("$filePrefix-mid.png", assertNotNull(midFrame))
                awaitIdle(tag)
                val opened = onOwner { surfaceBounds(tag) }
                val intermediate = assertNotNull(midBounds)
                assertTrue(intermediate.width > closed.width && intermediate.width < opened.width)
                assertTrue(intermediate.height > closed.height && intermediate.height < opened.height)
                preserveComposed("$filePrefix-open.png")
            }

            fun closeMorph(tag: String, closeLabel: String, openLabel: String) {
                click("$closeLabel grip") {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == closeLabel &&
                        it.boundsInWindow.width <= 24f
                }
                await("closed $tag and restored edge input") {
                    surfaceBounds(tag).width <= 6f &&
                        visibleNodes().any { it.config.getOrNull(SemanticsActions.OnClick)?.label == openLabel }
                }
                awaitIdle(tag)
            }
            fun controlsHeight(): Float =
                (backend.desktopBounds.height - TopBarHeight.value - 20f).coerceAtLeast(0f)
            fun notificationsHeight(): Float = minOf(420f, controlsHeight() * 0.65f)
            fun assertShadeGeometry(bounds: Rect, expectedWidthDp: Float = 376f) {
                val width = minOf(expectedWidthDp, (backend.desktopBounds.width - 24f).coerceAtLeast(0f))
                assertTrue(abs(bounds.width - width) <= 1f, "Shade width must match expected $width: $bounds")
                assertTrue(
                    abs(bounds.left - (backend.desktopBounds.width - 12f - width)) <= 1f,
                    "Shade must remain right-aligned: $bounds",
                )
                assertTrue(abs(bounds.top - (TopBarHeight.value + 8f)) <= 1f, "Shade top must remain fixed: $bounds")
            }
            fun awaitClosedShade() {
                await("unplaced notification shade and available topbar trigger") {
                    semanticNodes().none { it.hasTag("notification-shade-surface") } &&
                        visibleNodes().any {
                            it.hasTag("topbar-notifications-button") &&
                                it.config.getOrNull(SemanticsActions.OnClick)?.label == "Open notifications" &&
                                it.config.getOrNull(SemanticsProperties.Disabled) == null
                        }
                }
            }
            fun awaitShadeHeight(height: Float, gripLabel: String, expectedWidthDp: Float = if (gripLabel == "Close notifications") 560f else 376f) {
                await("settled notification shade at $height with $gripLabel") {
                    val surface = semanticNodes().singleOrNull { it.hasTag("notification-shade-surface") }
                    val targetWidth = minOf(expectedWidthDp, (backend.desktopBounds.width - 24f).coerceAtLeast(0f))
                    surface != null && abs(surface.boundsInWindow.height - height) <= 1f &&
                        abs(surface.boundsInWindow.width - targetWidth) <= 1f &&
                        visibleNodes().any {
                            it.config.getOrNull(SemanticsActions.OnClick)?.label == gripLabel &&
                                it.config.getOrNull(SemanticsProperties.Disabled) == null
                        }
                }
                onOwner { assertShadeGeometry(surfaceBounds("notification-shade-surface"), expectedWidthDp) }
            }
            fun dragShade(
                start: Offset,
                fromHeight: Float,
                targetHeight: Float,
                intermediateFileName: String? = null,
                expectedWidthDp: Float = 376f,
            ) {
                val delta = targetHeight - fromHeight
                val intermediatePoint = start + Offset(0f, delta * 0.3f)
                val finalPoint = start + Offset(0f, delta * 0.9f)
                var pressed = false
                try {
                    onOwner {
                        nativeMove(start)
                        nativeButton(pressed = true)
                    }
                    pressed = true
                    onOwner { nativeMove(intermediatePoint) }
                    await("held native shade drag between $fromHeight and $targetHeight") {
                        semanticNodes().singleOrNull { it.hasTag("notification-shade-surface") }
                            ?.boundsInWindow?.height?.let {
                                it > minOf(fromHeight, targetHeight) + 1f &&
                                    it < maxOf(fromHeight, targetHeight) - 1f
                            } == true
                    }
                    repaint()
                    val intermediate = onOwner { surfaceBounds("notification-shade-surface") }
                    assertShadeGeometry(intermediate, expectedWidthDp)
                    if (intermediateFileName != null) {
                        // The pointer is still held: capture the presented intermediate height,
                        // not a frame sampled opportunistically from the release animation.
                        preserveComposed(intermediateFileName, onOwner(::composedFrame))
                    }
                    onOwner { nativeMove(finalPoint) }
                    repaint()
                    val moved = onOwner { surfaceBounds("notification-shade-surface") }
                    assertShadeGeometry(moved, expectedWidthDp)
                    assertEquals(intermediate.left, moved.left)
                    assertEquals(intermediate.width, moved.width)
                    assertTrue(
                        if (delta > 0f) moved.height > intermediate.height else moved.height < intermediate.height,
                        "The shade must keep following the held native pointer: $intermediate -> $moved",
                    )
                    // Clear movement velocity so this checks positional stage snapping.
                    Thread.sleep(200)
                    onOwner {
                        nativeMove(finalPoint)
                        nativeButton(pressed = false)
                    }
                    pressed = false
                } finally {
                    if (pressed) onOwner { nativeButton(pressed = false) }
                }
            }
            fun openNotificationsWithDrag(filePrefix: String? = null) {
                awaitClosedShade()
                if (filePrefix != null) preserveComposed("$filePrefix-closed.png")
                val trigger = stableTarget("notification topbar drag trigger") { it.hasTag("topbar-notifications-button") }
                assertEquals(64f, trigger.width)
                assertEquals(backend.desktopBounds.width.toFloat(), trigger.right)
                dragShade(
                    trigger.center,
                    fromHeight = 0f,
                    targetHeight = notificationsHeight(),
                    intermediateFileName = filePrefix?.let { "$it-opening-held.png" },
                )
                awaitShadeHeight(notificationsHeight(), "Expand controls")
                if (filePrefix != null) {
                    awaitIdle("$filePrefix notifications")
                    preserveComposed("$filePrefix-notifications.png")
                }
            }
            fun dragShadeGrip(
                targetHeight: Float,
                intermediateFileName: String? = null,
                expectedWidthDp: Float = 376f,
            ) {
                val start = stableTarget("notification shade drag grip") { it.hasTag("notification-shade-grip") }.center
                val fromHeight = onOwner { surfaceBounds("notification-shade-surface").height }
                dragShade(start, fromHeight, targetHeight, intermediateFileName, expectedWidthDp)
            }
            fun shadeScrollOffset(): Float {
                fun findScroller(node: SemanticsNode): SemanticsNode? =
                    if (node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null) node
                    else node.children.firstNotNullOfOrNull(::findScroller)
                val surface = semanticNodes().single { it.hasTag("notification-shade-surface") }
                return assertNotNull(
                    findScroller(surface)?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange),
                    "The notification shade must expose a vertical content scroller",
                ).value()
            }
            fun scrollShadeUntil(label: String, position: Offset, direction: Double, condition: () -> Boolean) {
                repeat(32) {
                    if (onOwner(condition)) return
                    // Compose wheel deltas are scroll units, not destination pixels. Small
                    // native steps must reveal a row instead of jumping past it to the end.
                    nativeScroll(position, direction * 4.0)
                    awaitIdle(label)
                }
                check(onOwner(condition)) { "Native wheel did not reach $label" }
            }
            fun closeNotifications() {
                val position = onOwner {
                    Offset(backend.desktopBounds.width * 0.2f, backend.desktopBounds.height * 0.8f)
                }
                nativeClick(position)
                awaitClosedShade()
            }

            await("initial output and Capture screen tile") {
                draws.get() > 0 && visibleNodes().any { it.hasTag("capture-screen-tile") }
            }
            clickTag("capture-screen-tile")
            await("screenshot PNG written into notification history without a shade toast") {
                val notification = session.notifications.items.singleOrNull { it.summary == "Screenshot saved" }
                session.screenCapture.lastCapture != null &&
                    !session.screenCapture.isCapturing &&
                    session.notificationHost.activePopups.any { it.summary == "Screenshot saved" } &&
                    notification != null &&
                    semanticNodes().let { nodes ->
                        nodes.any { it.hasTag("notification-card-${notification.id}") } &&
                            nodes.none { it.hasTag("notification-toast-overlay") }
                    }
            }
            val firstCapture = onOwner { assertNotNull(session.screenCapture.lastCapture) }
            val firstPopups = onOwner { session.notificationHost.activePopups }
            onOwner {
                val notification = session.notifications.items.single { it.summary == "Screenshot saved" }
                assertTrue(semanticNodes().any { it.hasTag("notification-card-${notification.id}") })
            }
            preserveComposed("control-center-capture.png")
            onOwner {
                assertEquals(firstPopups, session.notificationHost.activePopups, "The shade must only hide popup rendering")
            }
            closeNotifications()
            await("unexpired screenshot toast reappears on the normal desktop") {
                session.notificationHost.activePopups == firstPopups &&
                    visibleNodes().any { it.hasTag("notification-toast-overlay") } &&
                    visibleNodes().any { it.hasText("Screenshot saved") }
            }
            preserveComposed("desktop-capture-toast.png")
            preserveCapture(firstCapture, "capture-screen.png")
            await("desktop screenshot toast expiration") { session.notificationHost.activePopups.isEmpty() }
            openNotificationsWithDrag()
            dragShadeGrip(controlsHeight())
            awaitShadeHeight(controlsHeight(), "Collapse controls")
            await("full controls reopened after toast exclusion check") {
                visibleNodes().any { it.hasTag("capture-screen-tile") } && visibleNodes().any(::slider)
            }

            click("control center brightness slider", fraction = 0.3f, matches = ::slider)
            await("shared brightness lowered") { session.displayEffects.brightness in 0.35f..<0.9f }
            val firstBrightness = onOwner { session.displayEffects.brightness }
            clickText("Night light")
            await("night light enabled") { session.displayEffects.nightLight && toggleIs("Night light", ToggleableState.On) }
            click("Expand Screenshot") { it.hasDescription("Expand Screenshot") }
            await("expanded screenshot preview without embedded settings") {
                visibleNodes().any { it.hasDescription("Latest screenshot preview") } &&
                    visibleNodes().none { it.hasText("Notify after capture") }
            }
            onOwner { session.applets.preferences(ScreenshotApplet).update { it.copy(notifyOnCapture = false) } }
            clickTag("capture-screen-button")
            await("silent screenshot written") {
                session.screenCapture.lastCapture?.path != firstCapture.path && !session.screenCapture.isCapturing
            }
            onOwner {
                assertEquals(1, session.notifications.items.count { it.summary == "Screenshot saved" })
            }
            preserveComposed("control-center-effects.png")
            closeNotifications()

            clickChip("Brightness")
            await("brightness topbar popover") {
                visibleNodes().any { it.hasTag("applet-popover-surface") } &&
                    visibleNodes().filter(::slider).any {
                        it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current == firstBrightness
                    } && toggleIs("Night light", ToggleableState.On)
            }
            click("popover brightness slider", fraction = 0.7f, matches = ::slider)
            await("popover changes the session brightness") { session.displayEffects.brightness > firstBrightness }
            clickText("Night light")
            await("popover disables shared night light") { !session.displayEffects.nightLight }
            clickText("Night light")
            await("popover enables shared night light") { session.displayEffects.nightLight }
            val sharedBrightness = onOwner { session.displayEffects.brightness }
            preserveComposed("brightness-popover.png")
            clickChip("Brightness")
            await("brightness popover closed") { visibleNodes().none { it.hasTag("applet-popover-surface") } }

            onOwner { session.applets.preferences(ScreenshotApplet).update { it.copy(notifyOnCapture = true) } }
            clickChip("Screenshot")
            await("screenshot popover shares capture result without embedded settings") {
                visibleNodes().any { it.hasTag("applet-popover-surface") } &&
                    visibleNodes().none { it.hasText("Notify after capture") } &&
                    visibleNodes().any { it.hasDescription("Latest screenshot preview") }
            }
            val existingNotificationIds = onOwner { session.notifications.items.mapTo(hashSetOf()) { it.id } }
            clickTag("capture-screen-button")
            await("second native capture and notification") {
                session.screenCapture.lastCapture?.let { it.path != firstCapture.path } == true &&
                    !session.screenCapture.isCapturing &&
                    session.notifications.items.any { it.id !in existingNotificationIds && it.summary == "Screenshot saved" } &&
                    visibleNodes().any { it.hasTag("notification-toast-overlay") }
            }
            preserveCapture(onOwner { assertNotNull(session.screenCapture.lastCapture) }, "capture-popover.png")
            preserveComposed("screenshot-popover.png")
            await("second screenshot toast to leave the controls unobstructed") { session.notificationHost.activePopups.isEmpty() }
            clickChip("Screenshot")
            await("screenshot popover closed") { visibleNodes().none { it.hasTag("applet-popover-surface") } }

            clickTag("topbar-notifications-button")
            clickTag("open-settings-button")
            clickTag("nav-applets")
            clickTag("applet-settings-toggle-${BrightnessApplet.id}")
            val workspaceName = onOwner { session.wm.workspaces.first { it.id == session.wm.activeWorkspaceId }.name }
            clickText("Add to $workspaceName")
            await("brightness applet placed in active workspace") { session.wm.appletPlacements(BrightnessApplet).size == 1 }
            val placement = onOwner { session.wm.appletPlacements(BrightnessApplet).single() }
            val target = onOwner { session.wm.workspaces.first { it.id != placement.workspaceId } }
            closeNotifications()
            click("Brightness slot actions") { it.hasDescription("Brightness actions") }
            click("Move brightness to ${target.name}") { it.hasDescription("Move to ${target.name}") }
            await("same applet slot moved to another workspace") {
                session.wm.workspaceOf(placement.slotId) == target.id &&
                    session.wm.appletPlacements(BrightnessApplet).single().slotId == placement.slotId
            }
            clickTag("workspace-indicator-${target.id.value}")
            await("moved applet shown in selected workspace") {
                session.wm.activeWorkspaceId == target.id && visibleNodes().any { it.hasDescription("Move Brightness") }
            }
            onOwner {
                assertEquals(WorkspaceContent.Applet(BrightnessApplet), session.wm.entry(placement.slotId)?.content)
                assertEquals(sharedBrightness, session.displayEffects.brightness)
                assertTrue(session.displayEffects.nightLight)
                assertTrue(visibleNodes().filter(::slider).any {
                    it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current == sharedBrightness
                })
            }
            await("workspace transition completed and applet focus placed") {
                session.wm.animatingWorkspaceSwitch == null &&
                    session.wm.slotFocusRequest == null && session.wm.focusedSlot == placement.slotId
            }
            preserveComposed("workspace-applet-moved.png")
            onOwner {
                repeat(8) { index ->
                    session.notifications.post(
                        summary = "Native wheel notice $index",
                        body = "Notification history remains reachable through native wheel input while the shade stays in its first stage.",
                        expireTimeoutMs = 1,
                    )
                }
            }
            await("notification wheel fixture popups expired") { session.notificationHost.activePopups.isEmpty() }

            val originalSettings = onOwner { session.settings.state }
            val originalBrightnessPlacement = onOwner { session.applets.placement(BrightnessApplet) }
            val originalNightLight = onOwner { session.displayEffects.nightLight }
            try {
                onOwner {
                    // Keep palette evidence free of the intentionally shared display-effect tint.
                    session.displayEffects.setBrightness(1f)
                    session.displayEffects.setNightLight(false)
                }
                for (darkTheme in listOf(false, true)) {
                    for (reduceTransparency in listOf(false, true)) {
                        val variant = "${if (darkTheme) "dark" else "light"}-" +
                            if (reduceTransparency) "opaque" else "translucent"
                        onOwner {
                            session.settings.update(
                                originalSettings.copy(darkTheme = darkTheme, reduceTransparency = reduceTransparency),
                            )
                        }
                        repaint()
                        awaitIdle("$variant appearance")
                        openMorph("left-drawer-surface", "Open window list", 336f, "$variant-left")
                        closeMorph("left-drawer-surface", "Close window list", "Open window list")
                        openNotificationsWithDrag("$variant-shade")
                        await("interactive $variant compact controls without full capture controls") {
                            dndIs(ToggleableState.Off) &&
                                visibleNodes().any { it.hasTag("notification-shade-compact-controls") } &&
                                visibleNodes().none { it.hasTag("capture-screen-tile") }
                        }
                        clickTag("dnd-toggle")
                        await("$variant DND icon enabled") {
                            session.notificationHost.doNotDisturb && dndIs(ToggleableState.On)
                        }
                        clickTag("dnd-toggle")
                        await("$variant DND icon disabled") {
                            !session.notificationHost.doNotDisturb && dndIs(ToggleableState.Off)
                        }
                        val notificationScrollPosition = onOwner { surfaceBounds("notification-shade-surface").center }
                        val notificationScrollStart = onOwner { shadeScrollOffset() }
                        nativeScroll(notificationScrollPosition, 4.0)
                        await("$variant notifications scroll with native wheel") {
                            shadeScrollOffset() > notificationScrollStart
                        }
                        scrollShadeUntil("$variant older notifications", notificationScrollPosition, 1.0) {
                            visibleNodes().any { it.hasText("Native wheel notice 0") }
                        }
                        awaitShadeHeight(notificationsHeight(), "Expand controls")
                        preserveComposed("$variant-shade-notifications-scrolled.png")
                        scrollShadeUntil("$variant compact controls", notificationScrollPosition, -1.0) {
                            shadeScrollOffset() <= 1f && dndIs(ToggleableState.Off)
                        }

                        dragShadeGrip(controlsHeight(), "$variant-shade-between-held.png")
                        awaitShadeHeight(controlsHeight(), "Collapse controls")
                        awaitIdle("$variant restored full viewport")
                        scrollShadeUntil("$variant full controls top", notificationScrollPosition, -1.0) {
                            shadeScrollOffset() <= 1f && dndIs(ToggleableState.Off)
                        }
                        await("interactive $variant full quick controls") {
                            visibleNodes().any { it.hasTag("capture-screen-tile") } && dndIs(ToggleableState.Off)
                        }
                        awaitIdle("$variant full controls")
                        preserveComposed("$variant-shade-controls.png")
                        dragShadeGrip(notificationsHeight())
                        awaitShadeHeight(notificationsHeight(), "Expand controls")
                        await("$variant upward native drag restores the notification stage") {
                            visibleNodes().none { it.hasTag("capture-screen-tile") } && dndIs(ToggleableState.Off)
                        }
                        dragShadeGrip(controlsHeight())
                        awaitShadeHeight(controlsHeight(), "Collapse controls")
                        click("Expand Screenshot") { it.hasDescription("Expand Screenshot") }
                        await("$variant screenshot detail and actual PNG preview") {
                            visibleNodes().any { it.hasDescription("Latest screenshot preview") } &&
                                visibleNodes().any { it.hasDescription("Collapse Screenshot") }
                        }
                        awaitIdle("$variant screenshot detail")
                        preserveComposed("$variant-quick-controls-expanded.png")

                        clickTag("open-settings-button")
                        clickTag("nav-applets")
                        await("$variant enabled configuration card header") {
                            toggleIs("Brightness enabled", ToggleableState.On)
                        }
                        awaitIdle("$variant applet settings")
                        preserveComposed("$variant-settings-enabled-header.png")
                        clickToggle("Brightness enabled")
                        await("$variant disabled configuration card header") {
                            toggleIs("Brightness enabled", ToggleableState.Off) &&
                                visibleNodes().any { it.hasText("Disabled") }
                        }
                        awaitIdle("$variant disabled applet")
                        preserveComposed("$variant-settings-mixed-headers.png")
                        clickToggle("Brightness enabled")
                        await("$variant Brightness restored") { toggleIs("Brightness enabled", ToggleableState.On) }
                        clickTag("applet-settings-toggle-${ScreenshotApplet.id}")
                        val scrollPosition = onOwner { surfaceBounds("notification-shade-surface").center }
                        scrollShadeUntil("$variant settings bottom", scrollPosition, 1.0) {
                            visibleNodes().any { it.hasText("Notify after capture") }
                        }
                        awaitShadeHeight(controlsHeight(), "Close notifications")
                        awaitIdle("$variant settings scroll")
                        preserveComposed("$variant-settings-scrolled.png")
                        dragShadeGrip(0f, expectedWidthDp = 560f)
                        awaitClosedShade()
                    }
                }
            } finally {
                onOwner {
                    session.applets.setPlacement(BrightnessApplet, originalBrightnessPlacement)
                    session.settings.update(originalSettings)
                    session.displayEffects.setBrightness(sharedBrightness)
                    session.displayEffects.setNightLight(originalNightLight)
                }
            }
            repaint()
            failure.get()?.let { throw AssertionError("Native applet scenario failed", it) }
            backend.failure?.let { throw AssertionError("Native rendering failed", it) }
            println("Native applet visual evidence: $artifacts")
        } finally {
            backendRef?.let { backend ->
                try {
                    val cleared = CompletableFuture<Unit>()
                    backend.dispatcher.dispatch(EmptyCoroutineContext, Runnable {
                        try {
                            val composeHost = reflectCall(backend.events, "getHost") as ComposeSceneHost
                            composeHost.scene.setContent {}
                            cleared.complete(Unit)
                        } catch (error: Throwable) {
                            cleared.completeExceptionally(error)
                        }
                    })
                    cleared.get(3, TimeUnit.SECONDS)
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    backend.requestStop()
                }
            }
            owner.join(5000)
            if (owner.isAlive) {
                owner.interrupt()
                owner.join(1000)
            }
            if (owner.isAlive) failure.compareAndSet(null, AssertionError("Native compositor did not stop"))
            createdShots.forEach { path ->
                try {
                    Files.deleteIfExists(path)
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
            backendRef?.failure?.let { failure.compareAndSet(null, it) }
        }
        failure.get()?.let { throw AssertionError("Native applet scenario or teardown failed", it) }
    }

    companion object {
        private fun assertPngDimensions(path: Path, width: Int, height: Int) {
            Image.makeFromEncoded(Files.readAllBytes(path)).use { image ->
                Bitmap.makeFromImage(image).use { decoded ->
                    assertEquals(width, decoded.width, "Decoded PNG width: $path")
                    assertEquals(height, decoded.height, "Decoded PNG height: $path")
                }
            }
        }

        private fun reflectField(target: Any, name: String): Any? =
            target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

        private fun reflectCall(target: Any, name: String, vararg args: Any?): Any? {
            val method = target.javaClass.declaredMethods.firstOrNull { it.name == name && it.parameterCount == args.size }
                ?: target.javaClass.methods.single { it.name == name && it.parameterCount == args.size }
            method.isAccessible = true
            return try {
                method.invoke(target, *args)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
    }
}

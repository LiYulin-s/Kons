package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.navigation3.runtime.NavBackStack
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodUiState
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.fcitx.FcitxConfigOperation
import uk.yurin.kons.inputmethod.fcitx.FcitxConfigValue
import uk.yurin.kons.inputmethod.fcitx.InputAddonInfo
import uk.yurin.kons.scope.AudioDeviceSummary
import uk.yurin.kons.scope.AudioState
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.shell.launcher.LauncherKind
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.lyrics.host.LyricsCacheStore
import uk.yurin.kons.lyrics.host.LyricsHost
import uk.yurin.kons.lyrics.host.LyricsHostConfig
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.shell.inputmethod.InputMethodPreferenceState
import uk.yurin.kons.scope.MediaPlaybackStatus
import uk.yurin.kons.scope.MediaPlayerSummary
import uk.yurin.kons.scope.MediaSessionState
import uk.yurin.kons.scope.MediaTrack
import uk.yurin.kons.scope.NetworkKind
import uk.yurin.kons.scope.NetworkState
import uk.yurin.kons.scope.PowerState
import uk.yurin.kons.scope.WifiNetworkSummary
import uk.yurin.kons.shell.appearance.KonsTheme
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.audio.AudioApplet
import uk.yurin.kons.shell.applets.bluetooth.BluetoothApplet
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.applets.media.LocalLyricsHost
import uk.yurin.kons.shell.applets.media.MediaApplet
import uk.yurin.kons.shell.applets.media.MediaPreferences
import uk.yurin.kons.shell.applets.power.LocalShellExit
import uk.yurin.kons.shell.applets.power.PowerApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotApplet
import uk.yurin.kons.shell.applets.wifi.WifiApplet
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.BindNotificationShadeMotion
import uk.yurin.kons.shell.chrome.ControlCenter
import uk.yurin.kons.shell.chrome.LeftDrawer
import uk.yurin.kons.shell.chrome.NotificationShade
import uk.yurin.kons.shell.chrome.ShadeStage
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.inputmethod.InputMethodSettings
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.shell.keybind.ShortcutCheatSheetModal
import uk.yurin.kons.shell.launcher.AppBrowser
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.SettingsPanel
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.ui.ControlGrid
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class, ExperimentalMaterial3ExpressiveApi::class)
class UxOverhaulTest {
    @TempDir
    lateinit var tempDir: Path

    private var time = 0L
    private val scope = CoroutineScope(SceneDispatcher + SupervisorJob())

    @AfterEach
    fun tearDown() {
        scope.cancel()
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(deltaMs: Long = 16) {
        Snapshot.sendApplyNotifications()
        time += deltaMs
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.awaitFrame(label: String, predicate: () -> Boolean) {
        repeat(120) {
            frame()
            if (predicate()) return
        }
        throw AssertionError("Timed out waiting for $label after 120 frames")
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, at: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type,
            at,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
    }

    private fun ImageComposeScene.click(at: Offset) {
        pointer(PointerEventType.Press, at, true)
        frame()
        pointer(PointerEventType.Release, at, false)
        frame()
    }

    private fun ImageComposeScene.pressKey(
        key: Key,
        ctrl: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
        meta: Boolean = false,
    ) {
        sendKeyEvent(
            KeyEvent(
                key = key,
                type = KeyEventType.KeyDown,
                isCtrlPressed = ctrl,
                isShiftPressed = shift,
                isAltPressed = alt,
                isMetaPressed = meta,
            ),
        )
        frame()
        sendKeyEvent(
            KeyEvent(
                key = key,
                type = KeyEventType.KeyUp,
                isCtrlPressed = ctrl,
                isShiftPressed = shift,
                isAltPressed = alt,
                isMetaPressed = meta,
            ),
        )
        frame()
    }

    private fun ImageComposeScene.root(): SemanticsNode =
        semanticsOwners.first().rootSemanticsNode

    private fun findAll(
        node: SemanticsNode,
        out: MutableList<SemanticsNode> = mutableListOf(),
        predicate: (SemanticsNode) -> Boolean,
    ): List<SemanticsNode> {
        if (predicate(node)) out += node
        node.children.forEach { findAll(it, out, predicate) }
        return out
    }

    private fun findTag(node: SemanticsNode, tag: String): SemanticsNode? =
        findAll(node) { it.config.getOrNull(SemanticsProperties.TestTag) == tag }.firstOrNull()

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? =
        findAll(node) {
            it.config.getOrNull(SemanticsProperties.Text)?.any { run -> run.text == text } == true ||
                it.config.getOrNull(SemanticsProperties.EditableText)?.text == text
        }.firstOrNull()

    private fun findAllText(node: SemanticsNode, text: String): List<SemanticsNode> =
        findAll(node) {
            it.config.getOrNull(SemanticsProperties.Text)?.any { run -> run.text == text } == true
        }

    private fun findDescription(node: SemanticsNode, description: String): SemanticsNode? =
        findAll(node) {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
        }.firstOrNull()

    private fun ImageComposeScene.focusedNode(): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { owner ->
            findAll(owner.rootSemanticsNode) { it.config.getOrNull(SemanticsProperties.Focused) == true }.firstOrNull()
        }

    private fun dumpPng(scene: ImageComposeScene, fileName: String) {
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val outDir = Files.createDirectories(repo.resolve("build/offscreen-smoke/ux"))
        scene.render(time * 1_000_000).use { image ->
            image.encodeToData()!!.use { data ->
                Files.write(outDir.resolve(fileName), data.bytes)
            }
        }
    }

    @Test
    fun controlGridExpandsInlineBeneathAnchorRowRestoresFocusOnEscapeAndKeepsSliderArrows() {
        val applets = AppletHost(BuiltInApplets)
        val system = TestSystemControls(
            network = TestNetworkControls(NetworkState(available = true, wifiEnabled = true)),
            bluetooth = TestBluetoothControls(),
            audio = TestAudioControls(
                AudioState(
                    available = true,
                    outputVolume = 0.65f,
                    outputMuted = false,
                    defaultSinkId = 1,
                    sinks = listOf(AudioDeviceSummary(1, "speakers", "Speakers", 0.65f, false, true)),
                    inputVolume = 0.8f,
                    defaultSourceId = 2,
                    sources = listOf(AudioDeviceSummary(2, "mic", "Built-in Mic", 0.8f, false, true)),
                ),
            ),
            power = TestPowerControls(PowerState(available = true, hasBattery = true, batteryPercentage = 80.0)),
        )
        val shell = TestShellScope(scope, system = system)
        val scene = testShellScene(420, 900, shell) {
            KonsTheme(Wallpaper, SettingsState().wallpaperKind, SettingsState(darkTheme = true)) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    ControlCenter(
                        applets = applets,
                        notifications = NotificationHost(scope),
                        iconLoader = null,
                        controlsExpansion = 1f,
                        controlsInteractive = true,
                    )
                }
            }
        }
        try {
            repeat(10) { scene.frame() }

            // Input method applet renders two side-by-side Half tiles via grid DSL.
            val imEngine = requireNotNull(findText(scene.root(), "Input method"))
            val imOsk = requireNotNull(findText(scene.root(), "On-screen keyboard"))
            assertTrue(abs(imEngine.boundsInRoot.top - imOsk.boundsInRoot.top) <= 2f)
            assertTrue(imEngine.boundsInRoot.right < imOsk.boundsInRoot.left)

            // Expanding Screenshot (Row 1: Screenshot + Power) morphs Row 1 in place
            // between Row 0 (Brightness) and Row 2 (Wifi / Bluetooth) with no duplicate tile.
            val nightLightRow = requireNotNull(findText(scene.root(), "Night light")).boundsInRoot
            val captureTile = requireNotNull(findTag(scene.root(), "capture-screen-tile"))
            val captureTileBoundsBefore = captureTile.boundsInRoot
            val wifiTileBefore = requireNotNull(findText(scene.root(), "Wi-Fi"))
            assertTrue(wifiTileBefore.boundsInRoot.top >= captureTileBoundsBefore.bottom)

            scene.click(requireNotNull(findDescription(scene.root(), "Expand Screenshot")).boundsInRoot.center)
            scene.awaitFrame("Screenshot inline detail settles") {
                findTag(scene.root(), "capture-screen-button") != null &&
                    findTag(scene.root(), "capture-screen-tile") == null &&
                    findText(scene.root(), "Wi-Fi")!!.boundsInRoot.top >
                    findTag(scene.root(), "applet-detail-${ScreenshotApplet.id}")!!.boundsInRoot.bottom
            }
            repeat(20) { scene.frame() }
            dumpPng(scene, "control-grid-inline-expanded.png")

            assertNull(findTag(scene.root(), "capture-screen-tile"), "Expanded row replaces collapsed tile in place")
            val detailBounds = requireNotNull(findTag(scene.root(), "applet-detail-${ScreenshotApplet.id}")).boundsInRoot
            val wifiAfter = requireNotNull(findText(scene.root(), "Wi-Fi")).boundsInRoot
            assertTrue(
                detailBounds.top >= nightLightRow.bottom - 1f,
                "detail must sit below Row 0: detail=$detailBounds row0=$nightLightRow",
            )
            assertTrue(
                detailBounds.bottom <= wifiAfter.top + 1f,
                "detail must sit above Row 2: detail=$detailBounds nextRow=$wifiAfter",
            )

            // Escape morphs back to collapsed row and restores keyboard focus to Screenshot anchor tile.
            scene.pressKey(Key.Escape)
            scene.awaitFrame("Screenshot detail collapses") {
                findTag(scene.root(), "applet-detail-${ScreenshotApplet.id}") == null &&
                    findTag(scene.root(), "capture-screen-tile") != null
            }
            repeat(15) { scene.frame() }
            val captureRowTile = requireNotNull(findTag(scene.root(), "capture-screen-tile")).boundsInRoot
            val focusedAfterCollapse = requireNotNull(scene.focusedNode())
            assertTrue(
                findAll(requireNotNull(findTag(scene.root(), "capture-screen-tile"))) { it.id == focusedAfterCollapse.id }.isNotEmpty() ||
                    focusedAfterCollapse.boundsInRoot.overlaps(captureRowTile),
                "Escape must return focus to anchor Screenshot tile, got ${focusedAfterCollapse.boundsInRoot}",
            )

            // 2D Arrow navigation moves right to Power tile and up to Brightness, while Slider keeps Left/Right.
            scene.pressKey(Key.DirectionRight)
            val focusedPower = requireNotNull(scene.focusedNode())
            val powerTileBounds = requireNotNull(findText(scene.root(), "80%")).boundsInRoot
            assertTrue(
                focusedPower.boundsInRoot.left >= captureRowTile.right - 2f &&
                    abs(focusedPower.boundsInRoot.center.y - powerTileBounds.center.y) < 40f,
                "Right arrow moves across row to Power tile",
            )

            shell.displayEffects.setBrightness(0.6f)
            scene.frame()
            var sliderFocused = false
            repeat(20) {
                if (sliderFocused) return@repeat
                scene.pressKey(Key.Tab, shift = true)
                val desc = scene.focusedNode()?.config?.getOrNull(SemanticsProperties.ContentDescription)
                if (desc?.contains("Brightness") == true) sliderFocused = true
            }
            assertTrue(sliderFocused, "Keyboard traversal reaches Brightness slider")
            val initialBrightness = shell.displayEffects.brightness
            scene.pressKey(Key.DirectionRight)
            assertTrue(
                shell.displayEffects.brightness > initialBrightness,
                "Brightness slider consumes Right arrow instead of grid navigation: before=$initialBrightness after=${shell.displayEffects.brightness}",
            )

            // Audio collapsed tile is a single compact bar and expanding it transitions in place
            // so only one Output volume slider is present in the tree.
            val audioCompactSlider = requireNotNull(findDescription(scene.root(), "Output volume"))
            assertTrue(
                audioCompactSlider.boundsInRoot.height <= 72f,
                "Audio quick slider must fit a single compact bar, got height=${audioCompactSlider.boundsInRoot.height}",
            )
            scene.click(requireNotNull(findDescription(scene.root(), "Audio devices")).boundsInRoot.center)
            scene.awaitFrame("Audio detail replaces quick slider in place") {
                findTag(scene.root(), "applet-detail-${AudioApplet.id}") != null &&
                    findText(scene.root(), "Speakers") != null &&
                    findAll(scene.root()) {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Output volume") == true
                    }.size == 1 &&
                    findDescription(scene.root(), "Mute output") != null
            }
            repeat(20) { scene.frame() }
            dumpPng(scene, "control-center-audio-expanded-dark.png")
            assertEquals(
                1,
                findAll(scene.root()) {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Output volume") == true
                }.size,
                "Expanded Audio detail must not duplicate the Output volume slider",
            )
            scene.pressKey(Key.Escape)
            scene.awaitFrame("Audio collapses back to compact slider") {
                findTag(scene.root(), "applet-detail-${AudioApplet.id}") == null &&
                    findDescription(scene.root(), "Output volume") != null
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun topBarRelocatesExpandButtonOmitsShortcutsAndRemovesGridParameterHole() {
        val wm = WindowManagerState(2)
        wm.updateViewport(DpSize(900.dp, 656.dp))
        val applets = AppletHost(BuiltInApplets)
        val shell = TestShellScope(scope, wm)
        var expanded by mutableStateOf(false)
        val scene = testShellScene(900, 700, shell) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            assertNull(findTag(scene.root(), "topbar-shortcuts-button"))
            val launcher = requireNotNull(findDescription(scene.root(), "Launcher")).boundsInRoot
            val expandBtn = requireNotNull(findDescription(scene.root(), "Expand workspaces")).boundsInRoot
            val ws1 = requireNotNull(findDescription(scene.root(), "Workspace 1: Workspace 1")).boundsInRoot
            assertTrue(
                launcher.right <= expandBtn.left + 1f && expandBtn.right <= ws1.left + 1f,
                "Expand button sits on left adjacent to strip: launcher=$launcher expand=$expandBtn ws1=$ws1",
            )

            // Dynamic Brightness label is empty at 100%, shows % when dimmed; Screenshot never prints text.
            assertNull(findText(requireNotNull(findTag(scene.root(), "topbar-applet-${ScreenshotApplet.id}")), "Screenshot"))
            assertNull(findText(requireNotNull(findTag(scene.root(), "topbar-applet-${BrightnessApplet.id}")), "100%"))
            shell.displayEffects.setBrightness(0.5f)
            scene.frame()
            assertNotNull(findText(requireNotNull(findTag(scene.root(), "topbar-applet-${BrightnessApplet.id}")), "50%"))

            // Expand workspace sheet: N creates and activates a new workspace; 1..6 + Space closes it.
            expanded = true
            repeat(30) { scene.frame() }
            scene.pressKey(Key.N)
            repeat(15) { scene.frame() }
            assertEquals(3, wm.workspaces.size)
            assertEquals(WorkspaceId(3), wm.activeWorkspaceId)

            scene.pressKey(Key.Two)
            scene.pressKey(Key.Spacebar)
            assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
            assertFalse(expanded, "Space on workspace indicator activates and closes expanded sheet")

            // Switching to Grid layout shows full Grid parameter controls alongside Window gap inside the sheet.
            wm.selectLayout(LayoutKind.Grid)
            expanded = true
            repeat(30) { scene.frame() }
            val gapSlider = requireNotNull(findDescription(scene.root(), "Window gap")).boundsInRoot
            val sheet = requireNotNull(findTag(scene.root(), "topbar-surface")).boundsInRoot
            assertTrue(
                gapSlider.left >= sheet.left && gapSlider.right <= sheet.right,
                "Window gap stays inside expanded sheet alongside Grid parameters: slider=$gapSlider sheet=$sheet",
            )
            assertNotNull(findText(scene.root(), "Auto"), "Grid configurator exposes Auto column mode")
            assertNotNull(findText(scene.root(), "Fill"), "Grid configurator exposes Fill last row toggle")
            // Inline keyboard cheat-sheet footer must be absent from expanded TopBar.
            assertTrue(
                findAll(scene.root()) {
                    it.config.getOrNull(SemanticsProperties.Text)
                        ?.any { run -> "Navigate" in run.text && "Close" in run.text } == true
                }.isEmpty(),
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun notificationShadeCollapsesCompactRowInControlsUsesOneHeaderDndAndRemovesDuplicateHeading() {
        val wm = WindowManagerState(2)
        val navigation = ShellNavigationState(ShellPreview.None, wm, ShellDragState())
        val applets = AppletHost(BuiltInApplets)
        val notifications = NotificationHost(scope)
        NotificationsAdapter(notifications).post(summary = "Sync complete")
        val shell = TestShellScope(scope, wm, notificationHost = notifications)
        val keybinds = keybindHost()

        val scene = testShellScene(900, 760, shell) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                BindNotificationShadeMotion(navigation)
                Box(Modifier.fillMaxSize()) {
                    NotificationShade(
                        state = navigation.notificationShade,
                        settings = SettingsState(),
                        onSettingsChange = {},
                        applets = applets,
                        onAppletPlacement = applets::setPlacement,
                        keybinds = keybinds,
                        notifications = notifications,
                        windowGap = 8.dp,
                        onWindowGapChange = {},
                        onExit = {},
                        reduceTransparency = false,
                        onClose = { navigation.closeDrawer(ActiveDrawer.Right) },
                        onExpandControls = navigation::expandNotificationControls,
                        onCollapseControls = navigation::collapseNotificationControls,
                        launcherConfigurator = {},
                        settingsBackStack = navigation.settingsBackStack,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            navigation.openNotifications()
            scene.awaitFrame("Stage 1 settled") {
                navigation.notificationShade.draggableState.settledValue == ShadeStage.Notifications &&
                    navigation.notificationShade.isSettled &&
                    findTag(scene.root(), "notification-shade-compact-controls") != null
            }
            assertNotNull(findTag(scene.root(), "notification-shade-compact-controls"))
            assertEquals(1, findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.TestTag) == "dnd-toggle" }.size)
            assertEquals(
                1,
                findAllText(scene.root(), "Notifications").size,
                "Stage 1 must not duplicate Notifications heading below header",
            )

            navigation.expandNotificationControls()
            scene.awaitFrame("Stage 2 settled") {
                navigation.notificationShade.draggableState.settledValue == ShadeStage.Controls &&
                    navigation.notificationShade.isSettled
            }
            assertNull(findTag(scene.root(), "notification-shade-compact-controls"), "Stage 2 collapses compact bar to 0dp")
            assertEquals(1, findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.TestTag) == "dnd-toggle" }.size)
            assertEquals(2, findAllText(scene.root(), "Notifications").size, "Stage 2 header is Controls so Notifications section keeps its heading")
        } finally {
            scene.close()
        }
    }

    @Test
    fun appBrowserSupports2DGridNavigationCtrlTabCategoriesAndShiftF10Menu() {
        val apps = (0 until 8).map { i ->
            DesktopApp(
                id = "app$i.desktop",
                name = "App $i",
                genericName = null,
                comment = null,
                icon = null,
                exec = "app$i",
                workingDirectory = null,
                terminal = false,
                keywords = emptyList(),
                categories = when {
                    i < 4 -> listOf("Network")
                    else -> listOf("Development")
                },
                source = Path.of("/usr/share/applications/app$i.desktop"),
            )
        }
        val searchFocus = FocusRequester()
        var pinned = emptyList<DesktopApp>()
        var dismissed = 0
        val scene = testShellScene(500, 700, TestShellScope(scope)) {
            MaterialTheme {
                AppBrowser(
                    apps = apps,
                    pinnedApps = pinned,
                    iconLoader = null,
                    state = LauncherState(kind = LauncherKind.Grid, gridMinCellWidthDp = 112),
                    searchFocusRequester = searchFocus,
                    onSelect = {},
                    onDismiss = { dismissed++ },
                    onPinned = { pinned = pinned + it },
                )
            }
        }
        try {
            scene.frame()
            // Move focus out of search bar past category bar into grid items.
            var focusedApp0 = false
            repeat(10) {
                if (focusedApp0) return@repeat
                scene.pressKey(Key.Tab)
                val focused = scene.focusedNode()
                if (focused != null && findText(focused, "App 0") != null) focusedApp0 = true
            }
            assertTrue(focusedApp0, "Tab reaches grid items")

            // True 2D navigation across 4 columns.
            scene.pressKey(Key.DirectionDown)
            assertTrue(findText(requireNotNull(scene.focusedNode()), "App 4") != null, "Down jumps by column count (0 -> 4)")
            scene.pressKey(Key.DirectionRight)
            assertTrue(findText(requireNotNull(scene.focusedNode()), "App 5") != null, "Right moves 4 -> 5")
            scene.pressKey(Key.DirectionUp)
            assertTrue(findText(requireNotNull(scene.focusedNode()), "App 1") != null, "Up jumps by -column count (5 -> 1)")
            scene.pressKey(Key.DirectionLeft)
            assertTrue(findText(requireNotNull(scene.focusedNode()), "App 0") != null, "Left moves 1 -> 0")

            // Shift+F10 opens context menu on focused app; Escape closes menu before dismissing launcher.
            scene.pressKey(Key.F10, shift = true)
            scene.awaitFrame("Pin menu visible") {
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Pin") } != null
            }
            scene.pressKey(Key.Escape)
            scene.awaitFrame("Pin menu dismissed") {
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Pin") } == null
            }
            assertEquals(0, dismissed)

            // Ctrl+Tab cycles category filter chips to next category.
            scene.pressKey(Key.Tab, ctrl = true)
            scene.awaitFrame("Filtered to Internet category") {
                findText(scene.root(), "App 4") == null && findText(scene.root(), "App 0") != null
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun leftDrawerNavigatesGalleryAndWindowsShowsEmptyStateAndSupportsDeleteAndMoveKeys() {
        val wm = WindowManagerState(3)
        val applets = AppletHost(BuiltInApplets)
        var closeCount1 = 0
        val handles = listOf(
            object : WindowHandle {
                override val id = WindowId(1)
                override val title = "Editor"
                override val appId = "editor"
                override val decoration = DecorationMode.None
                override val isFocused = true
                override val isMapped = true
                override val isAlive = true
                override val minSize = IntSize.Zero
                override val maxSize = IntSize.Zero
                override val contentGeometry = IntRect(0, 0, 400, 300)
                override val surfaces = emptyList<WindowSurface>()
                override fun requestFocus() = true
                override fun requestClose(): Boolean {
                    closeCount1++
                    return true
                }
            },
            object : WindowHandle {
                override val id = WindowId(2)
                override val title = "Browser"
                override val appId = "browser"
                override val decoration = DecorationMode.None
                override val isFocused = false
                override val isMapped = true
                override val isAlive = true
                override val minSize = IntSize.Zero
                override val maxSize = IntSize.Zero
                override val contentGeometry = IntRect(0, 0, 400, 300)
                override val surfaces = emptyList<WindowSurface>()
                override fun requestFocus() = true
                override fun requestClose() = true
            },
        )
        wm.sync(handles.map { it.id })
        var slots by mutableStateOf(handles.map(::windowSlot))
        var open by mutableStateOf(true)

        val scene = testShellScene(900, 700, TestShellScope(scope, wm, { slots })) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    LeftDrawer(
                        open = open,
                        wm = wm,
                        windows = slots,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onOpen = { open = true },
                        onClose = { open = false },
                        onMoveSlotToWorkspace = { slotId, ws -> wm.moveSlotToWorkspace(slotId, ws) },
                        applets = applets,
                    )
                }
            }
        }
        try {
            scene.awaitFrame("Drawer settled with windows") {
                findText(scene.root(), "Windows") != null &&
                    findText(scene.root(), "Editor") != null &&
                    scene.focusedNode()?.let { findText(it, "Editor") != null } == true
            }
            // Arrow Up from first window moves into Applet Gallery chips; Arrow Down returns to Editor.
            scene.pressKey(Key.DirectionUp)
            val focusedInGallery = requireNotNull(scene.focusedNode())
            assertNull(findText(focusedInGallery, "Editor"))
            scene.pressKey(Key.DirectionDown)
            assertTrue(findText(requireNotNull(scene.focusedNode()), "Editor") != null)

            // Pressing 2 sends Editor slot to Workspace 2; pressing Delete closes it.
            val slot1 = requireNotNull(wm.slotId(WindowId(1)))
            scene.pressKey(Key.Two)
            assertEquals(WorkspaceId(2), wm.workspaceOf(slot1))
            scene.pressKey(Key.Delete)
            assertEquals(1, closeCount1)

            // Inline keyboard cheat-sheet footer must be absent from LeftDrawer.
            assertTrue(
                findAll(scene.root()) {
                    it.config.getOrNull(SemanticsProperties.Text)
                        ?.any { run -> "Enter Place" in run.text || "Enter Open" in run.text } == true
                }.isEmpty(),
            )
            // When no windows remain, LeftDrawer renders clear empty state under Windows section.
            slots = emptyList()
            scene.awaitFrame("Empty window list state") { findText(scene.root(), "No open windows") != null }
        } finally {
            scene.close()
        }
    }

    @Test
    fun shortcutCheatSheetFiltersScrollsByKeyboardAndClosesInTwoEscapes() {
        val host = keybindHost()
        var modalOpen by mutableStateOf(true)
        var closes = 0
        val scene = testShellScene(760, 420, TestShellScope(scope)) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    ShortcutCheatSheetModal(
                        open = modalOpen,
                        keybinds = host,
                        onOpenSettings = {},
                        onClose = {
                            closes++
                            modalOpen = false
                        },
                    )
                }
            }
        }
        try {
            scene.awaitFrame("Cheat sheet modal ready") {
                findTag(scene.root(), "shortcut-sheet-filter") != null
            }
            // PageDown scrolls the cheat sheet via keyboardScrollable.
            scene.pressKey(Key.PageDown)
            repeat(15) { scene.frame() }
            val scrollRange = requireNotNull(
                findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                    .firstOrNull()
                    ?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange),
            )
            assertTrue(scrollRange.value() > 0f, "PageDown scrolls the shortcut cheat sheet")

            // Filtering narrows displayed shortcuts; first Escape clears filter, second Escape closes modal.
            val filterNode = requireNotNull(findTag(scene.root(), "shortcut-sheet-filter"))
            requireNotNull(filterNode.config.getOrNull(SemanticsActions.SetText)).action?.invoke(
                AnnotatedString("workspace"),
            )
            scene.awaitFrame("Filtered list") {
                findText(scene.root(), "Toggle launcher") == null &&
                    findText(scene.root(), "Switch to workspace 1") != null
            }

            scene.pressKey(Key.Escape)
            assertEquals(0, closes, "First Escape clears active search filter without closing")
            assertTrue(modalOpen)
            scene.awaitFrame("Filter cleared") { findText(scene.root(), "Toggle launcher") != null }

            scene.pressKey(Key.Escape)
            assertEquals(1, closes, "Second Escape closes the cheat sheet")
            assertFalse(modalOpen)
        } finally {
            scene.close()
        }
    }

    @Test
    fun nestedDialogsAndKeybindsSupportEscapeEnterAltLeftAndNewShortcuts() = runBlocking {
        // 1. ShellKeybinds: Mod+Shift+C (ToggleControlCenter) & Mod+I (OpenSettings).
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets)
        val navigation = ShellNavigationState(ShellPreview.None, wm, ShellDragState())
        val binds = ShellKeybinds(
            wm = wm,
            windows = { emptyList() },
            toggleDrawer = navigation::toggleDrawer,
            launcher = {},
            closeDrawers = navigation::closePanels,
            onCloseSlot = {},
            onMoveSlotToWorkspace = { _, _ -> false },
            toggleInputMethod = {},
            nextInputMethod = {},
            toggleOnScreenKeyboard = {},
            applets = applets,
            settings = SettingsHost(null),
            store = null,
            toggleShortcutSheet = navigation::toggleShortcuts,
            toggleControlCenter = navigation::toggleControlCenter,
            openSettings = navigation::toggleSettings,
        )
        val shellScope = TestShellScope(scope, wm, shortcuts = binds.host)
        val controlsAction = requireNotNull(binds.matchActionId(KeyEvent(Key.C, KeyEventType.KeyDown, isMetaPressed = true, isShiftPressed = true)))
        assertEquals(ShellAction.ToggleControlCenter.id, controlsAction)
        assertTrue(binds.dispatchMatched(controlsAction, shellScope))
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(ShadeStage.Controls, navigation.notificationShade.requestedStage)

        val settingsAction = requireNotNull(binds.matchActionId(KeyEvent(Key.I, KeyEventType.KeyDown, isMetaPressed = true)))
        assertEquals(ShellAction.OpenSettings.id, settingsAction)
        assertTrue(binds.dispatchMatched(settingsAction, shellScope))
        assertEquals(SettingsRoute.Home, navigation.settingsBackStack.last())

        // 2. PowerApplet: Exit Kons confirmation + Escape cancel + Confirm.
        val system = TestSystemControls(
            network = TestNetworkControls(
                NetworkState(
                    available = true,
                    wifiEnabled = true,
                    primaryType = NetworkKind.Wifi,
                    networks = listOf(WifiNetworkSummary("Office5G", 85, secured = true, connected = false, saved = false)),
                ),
            ),
            power = TestPowerControls(PowerState(available = false)),
        )
        val panelShell = TestShellScope(scope, system = system)
        var exitCalls = 0
        val powerScene = testShellScene(360, 420, panelShell) {
            MaterialTheme {
                CompositionLocalProvider(LocalShellExit provides { exitCalls++ }) {
                    PowerApplet.FullView(testPreferences({ Unit }) {}, Modifier.fillMaxSize(), panelShell)
                }
            }
        }
        try {
            powerScene.frame()
            powerScene.click(requireNotNull(findText(powerScene.root(), "Sign out")).boundsInRoot.center)
            powerScene.awaitFrame("Power confirmation card") { findText(powerScene.root(), "Sign out of Kons?") != null }
            powerScene.pressKey(Key.Escape)
            powerScene.awaitFrame("Confirmation canceled on Escape") { findText(powerScene.root(), "Sign out of Kons?") == null }
            assertEquals(0, exitCalls)
            powerScene.click(requireNotNull(findText(powerScene.root(), "Sign out")).boundsInRoot.center)
            powerScene.awaitFrame("Reopened confirmation") { findText(powerScene.root(), "Sign out of Kons?") != null }
            powerScene.click(requireNotNull(findTag(powerScene.root(), "power-confirm-button")).boundsInRoot.center)
            assertEquals(1, exitCalls)
        } finally {
            powerScene.close()
        }

        // 3. WifiApplet: Escape cancels password prompt, Enter submits password.
        val wifiScene = testShellScene(360, 440, panelShell) {
            MaterialTheme {
                WifiApplet.FullView(testPreferences({ Unit }) {}, Modifier.fillMaxSize(), panelShell)
            }
        }
        try {
            wifiScene.frame()
            wifiScene.click(requireNotNull(findText(wifiScene.root(), "Office5G")).boundsInRoot.center)
            wifiScene.awaitFrame("Password prompt open") { findText(wifiScene.root(), "Password") != null }
            wifiScene.pressKey(Key.Escape)
            wifiScene.awaitFrame("Password prompt dismissed") { findText(wifiScene.root(), "Password") == null }

            wifiScene.click(requireNotNull(findText(wifiScene.root(), "Office5G")).boundsInRoot.center)
            wifiScene.awaitFrame("Password field visible") { findTag(wifiScene.root(), "wifi-password-field") != null || findText(wifiScene.root(), "Password") != null }
            val pwdField = findAll(wifiScene.root()) { it.config.getOrNull(SemanticsActions.SetText) != null }.first()
            pwdField.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("supersecret"))
            wifiScene.frame()
            wifiScene.click(pwdField.boundsInRoot.center)
            wifiScene.pressKey(Key.Enter)
            assertTrue(system.network.actions.contains("connect:Office5G:true"))
        } finally {
            wifiScene.close()
        }

        // 4. MediaApplet LyricsSearchView: Enter starts search, Escape closes search.
        val searchHits = AtomicInteger(0)
        val mockHttp = HttpClient(MockEngine) {
            engine {
                addHandler {
                    searchHits.incrementAndGet()
                    respond("[]", status = HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }
        val media = TestMediaControls(
            MediaSessionState(
                players = listOf(
                    MediaPlayerSummary(
                        busName = "org.mpris.MediaPlayer2.spotify",
                        identity = "Spotify",
                        desktopEntry = "spotify",
                        status = MediaPlaybackStatus.Playing,
                        track = MediaTrack(title = "Horizon", artists = listOf("Artist")),
                    ),
                ),
            ),
        )
        val lyricsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lyricsHost = LyricsHost(
            parentScope = lyricsScope,
            media = media,
            httpClient = mockHttp,
            cacheStore = LyricsCacheStore(tempDir),
            ownsHttpClient = false,
            initialConfig = LyricsHostConfig(
                whitelist = setOf("spotify"),
                providerOrder = listOf(LyricsProvider.LRCLIB),
            ),
        )
        lyricsHost.start()
        withTimeout(5_000L) {
            lyricsHost.state.first { it.track != null }
        }
        lyricsHost.openManualSearch()
        val mediaScope = TestShellScope(scope, media = media)
        val mediaScene = testShellScene(400, 480, mediaScope) {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalShellScope provides mediaScope,
                    LocalLyricsHost provides lyricsHost,
                ) {
                    MediaApplet.FullView(
                        testPreferences({ MediaPreferences(playerWhitelist = setOf("spotify")) }) {},
                        Modifier.fillMaxSize(),
                        mediaScope,
                    )
                }
            }
        }
        try {
            mediaScene.awaitFrame("Search view shown") { findText(mediaScene.root(), "Search lyrics") != null }
            val titleField = findAll(mediaScene.root()) { it.config.getOrNull(SemanticsActions.SetText) != null }.first()
            mediaScene.click(titleField.boundsInRoot.center)
            mediaScene.pressKey(Key.Enter)
            withTimeout(5_000L) {
                while (searchHits.get() < 1) {
                    mediaScene.frame()
                    kotlinx.coroutines.yield()
                }
            }
            mediaScene.pressKey(Key.Escape)
            mediaScene.awaitFrame("Escape closed lyrics search") { findText(mediaScene.root(), "Search lyrics") == null }
        } finally {
            mediaScene.close()
            lyricsHost.close()
            lyricsHost.awaitClosed()
            mockHttp.close()
            lyricsScope.cancel()
        }

        // 5. InputMethodSettings: hides Ready status card, collapses system addons, Escape closes config screen.
        val imPlatform = TestInputMethodPlatform(
            state = MutableStateFlow(InputMethodUiState(availability = InputMethodAvailability.Ready)),
            command = { cmd ->
                when (cmd) {
                    is InputMethodCommand.Global -> when (cmd.operation) {
                        FcitxConfigOperation.ListAddons -> InputMethodResult.Success(
                            FcitxConfigValue.Addons(
                                listOf(
                                    InputAddonInfo("punct", "Punctuation", "Module", configurable = true, available = true),
                                    InputAddonInfo("core", "Core module", "System", configurable = false, available = true),
                                ),
                            ),
                        )
                        else -> InputMethodResult.Success(InputMethodValue.Empty)
                    }
                    else -> InputMethodResult.Success(InputMethodValue.Empty)
                }
            },
        )
        val imePrefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val imeDataStore = PreferenceDataStoreFactory.create(
            scope = imePrefsScope,
            produceFile = { tempDir.resolve("ime.preferences_pb").toFile() },
        )
        val imePrefs = InputMethodPreferenceState(PreferenceStore(imePrefsScope, imeDataStore), imePrefsScope)
        val imeScene = testShellScene(420, 760, panelShell, inputMethod = imPlatform, inputMethodPreferences = imePrefs) {
            MaterialTheme {
                InputMethodSettings(Modifier.fillMaxSize())
            }
        }
        try {
            imeScene.awaitFrame("IME settings addons loaded") { findTag(imeScene.root(), "ime-config-addon-punct") != null }
            assertNull(findText(imeScene.root(), "Input method status"), "Status card hidden when Ready without errors")
            assertNull(findTag(imeScene.root(), "ime-config-addon-core"), "System addons collapsed by default")
            imeScene.click(requireNotNull(findTag(imeScene.root(), "ime-toggle-system-addons")).boundsInRoot.center)
            imeScene.awaitFrame("System addons revealed") { findTag(imeScene.root(), "ime-config-addon-core") != null }

            imeScene.click(requireNotNull(findTag(imeScene.root(), "ime-config-global")).boundsInRoot.center)
            imeScene.awaitFrame("Global config screen opened") { findTag(imeScene.root(), "ime-config-screen") != null }
            imeScene.pressKey(Key.Escape)
            imeScene.awaitFrame("Escape closed IME config back to list") { findTag(imeScene.root(), "ime-config-screen") == null }
        } finally {
            imeScene.close()
            imePrefs.close()
            imePrefsScope.cancel()
        }
    }

    @Test
    fun settingsHomeHeroCreditsAndAltLeftNavigationRenderCrispLightAndDarkPngs() {
        val applets = AppletHost(BuiltInApplets)
        val keybinds = keybindHost()
        val backStack = NavBackStack<SettingsRoute>(SettingsRoute.Home)
        var settingsState by mutableStateOf(SettingsState(darkTheme = false))

        val scene = testShellScene(420, 820, TestShellScope(scope)) {
            KonsTheme(Wallpaper, settingsState.wallpaperKind, settingsState) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    SettingsPanel(
                        settings = settingsState,
                        onSettingsChange = { settingsState = it },
                        applets = applets,
                        onAppletPlacement = applets::setPlacement,
                        keybinds = keybinds,
                        windowGap = 8.dp,
                        onWindowGapChange = {},
                        onExit = {},
                        launcherConfigurator = {},
                        backStack = backStack,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.awaitFrame("Light Home ready") { findTag(scene.root(), "nav-displays") != null }
            repeat(5) { scene.frame() }
            assertNull(findTag(scene.root(), "kons-hero-card"))
            assertNull(findText(scene.root(), "Exit compositor"))
            dumpPng(scene, "settings-hero-light.png")

            settingsState = settingsState.copy(darkTheme = true)
            repeat(45) { scene.frame() }
            dumpPng(scene, "settings-hero-dark.png")

            // Navigate to Shortcuts: has Cheat sheet + filter, no duplicate "Shortcuts" body heading.
            scene.click(requireNotNull(findTag(scene.root(), "nav-keybinds")).boundsInRoot.center)
            repeat(20) { scene.frame() }
            assertNotNull(findTag(scene.root(), "keybind-settings-filter"))

            // Alt+Left pops back to Settings Home.
            scene.pressKey(Key.DirectionLeft, alt = true)
            repeat(20) { scene.frame() }
            assertEquals(listOf<SettingsRoute>(SettingsRoute.Home), backStack.toList())

            // Navigate to About & Credits and verify notices + Kons hero & mark.
            scene.click(requireNotNull(findTag(scene.root(), "nav-credits")).boundsInRoot.center)
            repeat(20) { scene.frame() }
            assertNotNull(findTag(scene.root(), "settings-credits-screen"))
            assertNotNull(findTag(scene.root(), "kons-hero-card"))
            assertNotNull(findText(scene.root(), "wlroots"))
            assertNotNull(findText(scene.root(), "Cons mark"))
            assertNotNull(findText(scene.root(), "Skiko"))
            assertNotNull(findText(scene.root(), "Fcitx5 for Android & fcitx5 / libime"))
            assertNotNull(findText(scene.root(), "Metrolist & YouLyPlus"))
            dumpPng(scene, "settings-credits-dark.png")
        } finally {
            scene.close()
        }
    }

    @Test
    fun controlCenterRendersMaterialTonalHierarchyInLightAndDarkPngs() {
        val wm = WindowManagerState(2)
        val navigation = ShellNavigationState(ShellPreview.None, wm, ShellDragState())
        val applets = AppletHost(BuiltInApplets)
        val notifications = NotificationHost(scope)
        NotificationsAdapter(notifications).post(summary = "Build completed", body = "All modules compiled")
        val system = TestSystemControls(
            network = TestNetworkControls(
                NetworkState(
                    available = true,
                    wifiEnabled = true,
                    networks = listOf(WifiNetworkSummary(ssid = "Home-5G", strength = 82, secured = true, connected = true, saved = true)),
                ),
            ),
            bluetooth = TestBluetoothControls(),
            power = TestPowerControls(PowerState(available = true, hasBattery = true, batteryPercentage = 86.0)),
        )
        val shell = TestShellScope(scope, wm, notificationHost = notifications, system = system)
        val keybinds = keybindHost()
        var settingsState by mutableStateOf(SettingsState(darkTheme = false))

        val scene = testShellScene(920, 900, shell) {
            KonsTheme(Wallpaper, settingsState.wallpaperKind, settingsState) {
                BindNotificationShadeMotion(navigation)
                Box(Modifier.fillMaxSize()) {
                    NotificationShade(
                        state = navigation.notificationShade,
                        settings = settingsState,
                        onSettingsChange = { settingsState = it },
                        applets = applets,
                        onAppletPlacement = applets::setPlacement,
                        keybinds = keybinds,
                        notifications = notifications,
                        windowGap = 8.dp,
                        onWindowGapChange = {},
                        onExit = {},
                        reduceTransparency = false,
                        onClose = { navigation.closeDrawer(ActiveDrawer.Right) },
                        onExpandControls = navigation::expandNotificationControls,
                        onCollapseControls = navigation::collapseNotificationControls,
                        launcherConfigurator = {},
                        settingsBackStack = navigation.settingsBackStack,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            navigation.openNotifications()
            scene.awaitFrame("Stage 1 settled") {
                navigation.notificationShade.draggableState.settledValue == ShadeStage.Notifications &&
                    navigation.notificationShade.isSettled
            }
            navigation.expandNotificationControls()
            scene.awaitFrame("Stage 2 settled") {
                navigation.notificationShade.draggableState.settledValue == ShadeStage.Controls &&
                    navigation.notificationShade.isSettled &&
                    findDescription(scene.root(), "Manage networks") != null
            }
            scene.click(requireNotNull(findDescription(scene.root(), "Manage networks")).boundsInRoot.center)
            scene.awaitFrame("Wifi expanded in ControlGrid") {
                findTag(scene.root(), "applet-detail-${WifiApplet.id}") != null
            }
            scene.awaitFrame("Wifi connected subtitle settled") {
                findText(scene.root(), "Connected · 82%") != null
            }
            assertNull(findText(scene.root(), "Connected · Tap to disconnect"))
            dumpPng(scene, "control-center-light.png")

            settingsState = settingsState.copy(darkTheme = true)
            repeat(45) { scene.frame() }
            dumpPng(scene, "control-center-dark.png")
        } finally {
            scene.close()
        }
    }

    @Test
    fun controlGridSingleCellSliderRowArrowRightMovesIntoSlider() {
        val applets = AppletHost(BuiltInApplets)
        applets.enabledApplets.forEach { spec ->
            applets.setPlacement(
                spec,
                AppletPlacementConfig(
                    enabled = spec == BrightnessApplet,
                    inTopbar = false,
                    inDrawer = spec == BrightnessApplet,
                ),
            )
        }
        val scene = testShellScene(360, 400, TestShellScope(scope)) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    ControlGrid(
                        applets = applets,
                        drawerApplets = applets.drawerApplets,
                        expandedCellId = null,
                        onExpandedCellChange = {},
                        controlsActive = true,
                        initialFocusToken = 1,
                    )
                }
            }
        }
        fun focusedSlider(): SemanticsNode? = findAll(scene.root()) {
            it.config.getOrNull(SemanticsProperties.Focused) == true &&
                it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null
        }.firstOrNull()
        try {
            scene.awaitFrame("initial quick tile focused") {
                findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.Focused) == true }.isNotEmpty()
            }
            assertNull(focusedSlider(), "initial focus lands on the QuickSliderTile toggle, not directly on Slider")
            scene.pressKey(Key.DirectionRight)
            scene.awaitFrame("slider receives intra-row focus") { focusedSlider() != null }
        } finally {
            scene.close()
        }
    }

    @Test
    fun shortcutCheatSheetFocusesFilterOnOpenRevealsClearButtonAndScrollsWhileFocused() {
        val host = keybindHost()
        var settingsState by mutableStateOf(SettingsState(darkTheme = false))
        val scene = testShellScene(760, 560, TestShellScope(scope)) {
            KonsTheme(Wallpaper, settingsState.wallpaperKind, settingsState) {
                Box(Modifier.fillMaxSize()) {
                    ShortcutCheatSheetModal(
                        open = true,
                        keybinds = host,
                        onOpenSettings = {},
                        onClose = {},
                    )
                }
            }
        }
        try {
            scene.awaitFrame("filter focused on open") {
                findTag(scene.root(), "shortcut-sheet-filter")
                    ?.config?.getOrNull(SemanticsProperties.Focused) == true
            }
            assertNull(findTag(scene.root(), "shortcut-sheet-filter-clear"))
            repeat(15) { scene.frame() }
            dumpPng(scene, "shortcut-cheat-sheet-light.png")

            settingsState = settingsState.copy(darkTheme = true)
            repeat(45) { scene.frame() }
            dumpPng(scene, "shortcut-cheat-sheet-dark.png")

            val filterNode = requireNotNull(findTag(scene.root(), "shortcut-sheet-filter"))
            requireNotNull(filterNode.config.getOrNull(SemanticsActions.SetText)).action?.invoke(
                AnnotatedString("workspace"),
            )
            scene.awaitFrame("clear button shown") {
                findTag(scene.root(), "shortcut-sheet-filter-clear") != null &&
                    findText(scene.root(), "Toggle launcher") == null
            }

            // Re-clear via clicking clear button, then verify PageDown scrolls while filter still has focus.
            scene.click(requireNotNull(findTag(scene.root(), "shortcut-sheet-filter-clear")).boundsInRoot.center)
            scene.awaitFrame("filter cleared by button") {
                findTag(scene.root(), "shortcut-sheet-filter-clear") == null &&
                    findText(scene.root(), "Toggle launcher") != null
            }

            scene.pressKey(Key.PageDown)
            repeat(15) { scene.frame() }
            val scrollRange = requireNotNull(
                findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                    .firstOrNull()
                    ?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange),
            )
            assertTrue(scrollRange.value() > 0f, "PageDown scrolls the shortcut cheat sheet while filter is focused")
        } finally {
            scene.close()
        }
    }
}

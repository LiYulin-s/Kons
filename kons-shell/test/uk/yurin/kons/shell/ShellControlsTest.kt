package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.materialkolor.PaletteStyle
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.jetbrains.skia.Image
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.keybind.KeyModifiers
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.applet
import uk.yurin.kons.apps.ApplicationRepository
import uk.yurin.kons.apps.ApplicationWatchPaths
import uk.yurin.kons.apps.createAppIconLoader
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.primaryHint
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import androidx.compose.ui.geometry.Rect
import androidx.navigation3.runtime.NavBackStack
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotPreferences
import uk.yurin.kons.shell.chrome.ControlCenter
import uk.yurin.kons.shell.chrome.BindNotificationShadeMotion
import uk.yurin.kons.shell.chrome.NotificationShade
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.interaction.ShellDragPayload
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.interaction.SlotActionsMenu
import uk.yurin.kons.shell.keybind.KeybindSettings
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.keybind.ShortcutCheatSheetModal
import uk.yurin.kons.shell.launcher.AppButton
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherKind
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.Keycap
import uk.yurin.kons.keybind.KeycapChord
import uk.yurin.kons.keybind.SpecialKey
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.ui.Kbd
import uk.yurin.kons.shell.ui.KbdChord
import uk.yurin.kons.shell.settings.SettingsPanel
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.settings.ShellStateStore
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ShellControlsTest {
    @TempDir
    lateinit var tmp: Path

    private var time = 0L
    private val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
    private val shell = TestShellScope(scope)

    @AfterEach
    fun resetClock() {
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

    private fun ImageComposeScene.pressKey(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        frame()
    }

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        if (node.config.getOrNull(SemanticsProperties.EditableText)?.text == text) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun findDescription(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == text } == true) return node
        return node.children.firstNotNullOfOrNull { findDescription(it, text) }
    }

    private fun findAll(node: SemanticsNode, predicate: (SemanticsNode) -> Boolean): List<SemanticsNode> {
        val out = mutableListOf<SemanticsNode>()
        fun visit(current: SemanticsNode) {
            if (predicate(current)) out += current
            current.children.forEach(::visit)
        }
        visit(node)
        return out
    }

    private fun findAllText(node: SemanticsNode, text: String): List<SemanticsNode> =
        findAll(node) { it.config.getOrNull(SemanticsProperties.Text)?.any { run -> run.text == text } == true }

    private fun findAllByRole(node: SemanticsNode, role: Role): List<SemanticsNode> =
        findAll(node) { it.config.getOrNull(SemanticsProperties.Role) == role }

    private fun findTag(node: SemanticsNode, tag: String): SemanticsNode? =
        findAll(node) { it.config.getOrNull(SemanticsProperties.TestTag) == tag }.firstOrNull()

    private fun ImageComposeScene.root(): SemanticsNode = semanticsOwners.first().rootSemanticsNode

    private fun ImageComposeScene.allRoots(): List<SemanticsNode> {
        val roots = mutableListOf<SemanticsNode>()
        val seen = mutableSetOf<Int>()
        for (owner in semanticsOwners) {
            val root = owner.rootSemanticsNode
            if (seen.add(root.id)) roots += root
        }
        return roots
    }

    private fun ImageComposeScene.findAnyText(text: String): SemanticsNode? =
        allRoots().firstNotNullOfOrNull { findText(it, text) }

    private fun ImageComposeScene.focusedNode(): SemanticsNode? =
        allRoots().firstNotNullOfOrNull { root ->
            findAll(root) { it.config.getOrNull(SemanticsProperties.Focused) == true }.firstOrNull()
        }

    private fun hydratedKeybinds(): KeybindHost = runBlocking {
        keybindHost().also { it.hydrate() }
    }

    @Test
    fun brightnessTileExpansionDoesNotToggleAndFullControlsShareTheEffect() {
        val applets = AppletHost(BuiltInApplets)
        var expanded by mutableStateOf(false)
        val scene = testShellScene(420, 700, shell) {
            MaterialTheme {
                Column {
                    applets.RenderTile(BrightnessApplet, onExpand = { expanded = !expanded })
                    if (expanded) {
                        applets.RenderFull(BrightnessApplet)
                    }
                }
            }
        }
        fun mainRoot() = scene.semanticsOwners.first().rootSemanticsNode
        try {
            scene.frame()
            scene.click(requireNotNull(findDescription(mainRoot(), "Expand Brightness")).boundsInRoot.center)
            assertTrue(expanded)
            assertFalse(shell.displayEffects.nightLight, "expansion must not invoke the adjacent toggle")
            val switches = findAllByRole(mainRoot(), Role.Switch)
            assertEquals(2, switches.size)
            scene.click(switches.first().boundsInRoot.center)
            assertTrue(shell.displayEffects.nightLight)
            assertTrue(findAllByRole(mainRoot(), Role.Switch).all {
                it.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
            })
            scene.click(findAllByRole(mainRoot(), Role.Switch).last().boundsInRoot.center)
            assertFalse(shell.displayEffects.nightLight)
        } finally {
            scene.close()
        }
    }

    @Test
    fun settingSwitchIsOneNamedToggleForPointerAndKeyboard() {
        var checked by mutableStateOf(false)
        var changes = 0
        val scene = testShellScene(420, 120, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize().padding(16.dp)) {
                    SettingSwitch("Night light", checked) {
                        changes++
                        checked = it
                    }
                }
            }
        }
        try {
            scene.frame()
            val toggles = findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.ToggleableState) != null }
            assertEquals(1, toggles.size, "label and switch are a single toggle")
            val toggle = toggles.single()
            assertTrue(toggle.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Night light" } == true)
            assertEquals(ToggleableState.Off, toggle.config.getOrNull(SemanticsProperties.ToggleableState))
            assertEquals(Role.Switch, toggle.config.getOrNull(SemanticsProperties.Role))

            scene.click(requireNotNull(findText(scene.root(), "Night light")).boundsInRoot.center)
            assertEquals(1, changes)
            assertTrue(checked)
            assertEquals(ToggleableState.On, findAll(scene.root()) {
                it.config.getOrNull(SemanticsProperties.ToggleableState) != null
            }.single().config.getOrNull(SemanticsProperties.ToggleableState))

            scene.click(requireNotNull(findText(scene.root(), "Night light")).boundsInRoot.center)
            assertEquals(2, changes)
            assertFalse(checked)

            scene.pressKey(Key.Tab)
            scene.pressKey(Key.Spacebar)
            assertEquals(3, changes)
            assertTrue(checked, "Space toggles the same single control")
        } finally {
            scene.close()
        }
    }

    @Test
    fun wallpaperPresetsAreOneRadioGroupThatNeverClearsSelection() {
        var kind by mutableStateOf(WallpaperPreferences())
        var sets = mutableListOf<WallpaperPreferences>()
        val scene = testShellScene(420, 240, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize().padding(12.dp)) {
                    Wallpaper.Configurator(kind, onSet = {
                        sets += it
                        kind = it
                    })
                }
            }
        }
        try {
            scene.frame()
            val radios = findAllByRole(scene.root(), Role.RadioButton)
            assertEquals(4, radios.size)
            assertEquals(
                1,
                radios.count { it.config.getOrNull(SemanticsProperties.Selected) == true },
                "exactly one preset is selected",
            )

            val ember = requireNotNull(findText(scene.root(), "Ember"))
            scene.click(ember.boundsInRoot.center)
            assertEquals(WallpaperPreferences(WallpaperKind.Ember), kind)
            val after = findAllByRole(scene.root(), Role.RadioButton)
            val selected = after.filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
            assertEquals(1, selected.size)
            assertTrue(
                selected.single().config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Ember" } == true,
            )

            scene.click(requireNotNull(findText(scene.root(), "Ember")).boundsInRoot.center)
            assertEquals(WallpaperPreferences(WallpaperKind.Ember), kind, "clicking the selected preset keeps it selected")
            assertEquals(listOf(WallpaperPreferences(WallpaperKind.Ember), WallpaperPreferences(WallpaperKind.Ember)), sets)
        } finally {
            scene.close()
        }
    }

    private fun notificationShadeScene(
        navigation: ShellNavigationState,
        settings: () -> SettingsState,
        onSettingsChange: (SettingsState) -> Unit,
        notifications: NotificationHost? = null,
    ): ImageComposeScene {
        val applets = AppletHost(BuiltInApplets)
        val keybinds = keybindHost()
        return testShellScene(900, 760, shell) {
            MaterialTheme {
                BindNotificationShadeMotion(navigation)
                NotificationShade(
                    state = navigation.notificationShade,
                    settings = settings(),
                    onSettingsChange = onSettingsChange,
                    applets = applets,
                    onAppletPlacement = { _, _ -> },
                    keybinds = keybinds,
                    notifications = notifications,
                    windowGap = 8.dp,
                    onWindowGapChange = {},
                    onExit = {},
                    reduceTransparency = false,
                    onClose = navigation::closePanels,
                    onExpandControls = navigation::expandNotificationControls,
                    onCollapseControls = navigation::collapseNotificationControls,
                    launcherConfigurator = {},
                    settingsBackStack = navigation.settingsBackStack,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    private fun controlCenterScene(
        applets: AppletHost,
        notifications: NotificationHost? = null,
        backStack: NavBackStack<SettingsRoute> = NavBackStack(SettingsRoute.ControlCenter),
        onClose: (() -> Unit)? = {},
        width: Int = 420,
        height: Int = 1100,
        shellScope: TestShellScope = shell,
    ): ImageComposeScene {
        val keybinds = keybindHost()
        return testShellScene(width, height, shellScope) {
            MaterialTheme {
                SettingsPanel(
                    settings = SettingsState(),
                    onSettingsChange = {},
                    applets = applets,
                    onAppletPlacement = applets::setPlacement,
                    keybinds = keybinds,
                    windowGap = 8.dp,
                    onWindowGapChange = {},
                    onExit = {},
                    launcherConfigurator = {},
                    notifications = notifications,
                    onClose = onClose,
                    backStack = backStack,
                    controlsExpansion = 1f,
                    controlsInteractive = true,
                )
            }
        }
    }

    @Test
    fun controlCenterAndAppletSettingsEntryPointsKeepDistinctRoutes() {
        val navigation = ShellNavigationState(ShellPreview.None, WindowManagerState(), ShellDragState())
        navigation.openAppletSettings()
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(
            listOf(SettingsRoute.ControlCenter, SettingsRoute.Home, SettingsRoute.Applets),
            navigation.settingsBackStack.toList(),
        )

        navigation.toggleDrawer(ActiveDrawer.Right)
        assertEquals(ActiveDrawer.None, navigation.activeDrawer)
        navigation.toggleDrawer(ActiveDrawer.Right)
        assertEquals(SettingsRoute.ControlCenter, navigation.settingsBackStack.last(), "notification entry resets the route")

        navigation.openNotifications()
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())
    }

    @Test
    fun quickControlsUseResponsiveSpansWithoutChangingTheirRoles() {
        for (width in listOf(332, 331)) {
            val applets = AppletHost(BuiltInApplets)
            val notifications = NotificationHost(scope)
            val scene = testShellScene(width, 760, shell) {
                MaterialTheme {
                    ControlCenter(applets, notifications, iconLoader = null, controlsExpansion = 1f, controlsInteractive = true)
                }
            }
            try {
                scene.frame()
                val controls = requireNotNull(findTag(scene.root(), "control-center-quick-controls"))
                val screenshot = requireNotNull(findTag(scene.root(), "capture-screen-tile"))
                val availableWidth = controls.boundsInRoot.width
                val expectedWidth = if (width == 332) (availableWidth - 8f) / 2f else availableWidth
                assertEquals(expectedWidth, screenshot.boundsInRoot.width, 1f)
                val brightness = requireNotNull(findDescription(scene.root(), "Brightness"))
                assertTrue(brightness.boundsInRoot.bottom <= screenshot.boundsInRoot.top, "drawer order keeps Brightness first")
                assertEquals(1, findAllByRole(screenshot, Role.Button).count {
                    it.config.getOrNull(SemanticsProperties.Disabled) == null &&
                        findText(it, "Capture screen") != null
                })
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun controlCenterHasOneDndControlAndKeepsNotificationActions() {
        val notifications = NotificationHost(scope)
        NotificationsAdapter(notifications).post(summary = "Control center reminder")
        val scene = controlCenterScene(AppletHost(emptyList()), notifications = notifications)
        try {
            scene.frame()
            assertEquals(1, findAll(scene.root()) {
                it.config.getOrNull(SemanticsProperties.TestTag) == "dnd-toggle"
            }.size, "DND has exactly one operation node")
            val toggle = requireNotNull(findTag(scene.root(), "dnd-toggle"))
            assertEquals(ToggleableState.Off, toggle.config.getOrNull(SemanticsProperties.ToggleableState))
            scene.click(toggle.boundsInRoot.center)
            assertTrue(notifications.doNotDisturb)
            assertEquals(
                ToggleableState.On,
                findTag(scene.root(), "dnd-toggle")?.config?.getOrNull(SemanticsProperties.ToggleableState),
            )
            scene.click(requireNotNull(findTag(scene.root(), "clear-notifications-button")).boundsInRoot.center)
            assertTrue(notifications.notifications.isEmpty())
        } finally {
            scene.close()
        }
    }

    @Test
    fun controlCenterSupportsLegacyFullControlsAndEmptyStateStillOpensSettings() {
        var actions = 0
        val legacy = applet(label = "Legacy control", id = "test.legacy-control") {
            compact { _, modifier -> Text("L", modifier) }
            full { _, modifier ->
                Column(modifier) {
                    Button(onClick = { actions++ }) {
                        Text("Run legacy control")
                    }
                }
            }
        }
        val applets = AppletHost(listOf(legacy, BrightnessApplet, ScreenshotApplet))
        applets.setPlacement(BrightnessApplet, applets.placement(BrightnessApplet).copy(enabled = false))
        applets.setPlacement(ScreenshotApplet, applets.placement(ScreenshotApplet).copy(inDrawer = false))
        val backStack = NavBackStack<SettingsRoute>(SettingsRoute.ControlCenter)
        val scene = controlCenterScene(applets, backStack = backStack)
        try {
            scene.frame()
            assertFalse(legacy.hasTile)
            assertNotNull(findTag(scene.root(), "applet-control-${legacy.id}"))
            assertNull(findText(scene.root(), "Night light"), "disabled definitions do not render controls")
            assertNull(findTag(scene.root(), "capture-screen-tile"), "definitions excluded from the drawer do not render controls")
            assertNull(findTag(scene.root(), "dnd-toggle"))
            assertNull(findText(scene.root(), "Notifications"), "a missing notification host omits the whole section")
            scene.click(requireNotNull(findText(scene.root(), "Run legacy control")).boundsInRoot.center)
            assertEquals(1, actions, "an existing full renderer remains usable without a tile")

            applets.setPlacement(legacy, applets.placement(legacy).copy(inDrawer = false))
            scene.awaitFrame("empty control center") { findText(scene.root(), "No controls enabled") != null }
            assertNull(findTag(scene.root(), "applet-control-${legacy.id}"))
            scene.click(requireNotNull(findTag(scene.root(), "open-settings-button")).boundsInRoot.center)
            scene.awaitFrame("Settings home") { findTag(scene.root(), "nav-applets") != null }
            assertEquals(listOf(SettingsRoute.ControlCenter, SettingsRoute.Home), backStack.toList())
        } finally {
            scene.close()
        }
    }

    @Test
    fun controlCenterSelectsOneDetailAndEscapeCollapsesBeforeClosing() {
        val applets = AppletHost(BuiltInApplets)
        val backStack = NavBackStack<SettingsRoute>(SettingsRoute.ControlCenter)
        var closes = 0
        val scene = controlCenterScene(applets, backStack = backStack, onClose = { closes++ })
        try {
            scene.frame()
            scene.click(requireNotNull(findDescription(scene.root(), "Expand Brightness")).boundsInRoot.center)
            scene.awaitFrame("visible Brightness full control") {
                val detail = findTag(scene.root(), "applet-detail-${BrightnessApplet.id}")
                val toggle = detail?.let { findAllByRole(it, Role.Switch).singleOrNull() }
                toggle != null && toggle.boundsInRoot.height >= 48f
            }
            assertFalse(shell.displayEffects.nightLight, "the chevron does not activate the tile")
            val brightness = requireNotNull(findTag(scene.root(), "applet-detail-${BrightnessApplet.id}"))
            scene.click(requireNotNull(findText(brightness, "Night light")).boundsInRoot.center)
            assertTrue(shell.displayEffects.nightLight)

            scene.click(requireNotNull(findDescription(scene.root(), "Expand Screenshot")).boundsInRoot.center)
            scene.awaitFrame("Screenshot detail replacing Brightness") {
                findTag(scene.root(), "capture-screen-button") != null &&
                    findTag(scene.root(), "applet-detail-${BrightnessApplet.id}") == null
            }
            assertNotNull(findDescription(scene.root(), "Collapse Screenshot"))
            assertNull(findDescription(scene.root(), "Collapse Brightness"))
            assertNull(shell.screenCapture.lastCapture, "expansion must not capture")
            assertEquals(1, findAll(scene.root()) {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("applet-detail-") == true
            }.size)

            scene.pressKey(Key.Escape)
            assertEquals(0, closes, "the detail consumes the first Escape before SettingsPanel can close")
            assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), backStack.toList())
            scene.awaitFrame("detail collapsed") { findTag(scene.root(), "capture-screen-button") == null }
            scene.pressKey(Key.Escape)
            assertEquals(1, closes, "an unconsumed Escape bubbles to SettingsPanel")
        } finally {
            scene.close()
        }
    }

    @Test
    fun disablingOrRemovingADrawerAppletClearsItsDetailAndCancelsItsPressWithoutResettingEffects() {
        val applets = AppletHost(listOf(BrightnessApplet))
        val scene = controlCenterScene(applets)
        try {
            scene.frame()
            scene.click(requireNotNull(findText(scene.root(), "Night light")).boundsInRoot.center)
            assertTrue(shell.displayEffects.nightLight)

            for (disable in listOf(true, false)) {
                scene.click(requireNotNull(findDescription(scene.root(), "Expand Brightness")).boundsInRoot.center)
                scene.awaitFrame("visible Brightness full control") {
                    val detail = findTag(scene.root(), "applet-detail-${BrightnessApplet.id}")
                    val toggle = detail?.let { findAllByRole(it, Role.Switch).singleOrNull() }
                    toggle != null && toggle.boundsInRoot.height >= 48f
                }
                val detail = requireNotNull(findTag(scene.root(), "applet-detail-${BrightnessApplet.id}"))
                val nightLight = requireNotNull(findText(detail, "Night light")).boundsInRoot.center
                scene.pointer(PointerEventType.Press, nightLight, true)
                val placement = applets.placement(BrightnessApplet)
                applets.setPlacement(
                    BrightnessApplet,
                    if (disable) placement.copy(enabled = false) else placement.copy(inDrawer = false),
                )
                scene.frame()
                scene.pointer(PointerEventType.Release, nightLight, false)
                scene.frame()
                assertTrue(shell.displayEffects.nightLight, "closing intent gates the pending full-control press")
                scene.awaitFrame("removed applet detail exits") {
                    findTag(scene.root(), "applet-detail-${BrightnessApplet.id}") == null
                }
                assertNotNull(findText(scene.root(), "No controls enabled"))

                applets.setPlacement(BrightnessApplet, placement)
                scene.awaitFrame("Brightness tile restored") { findDescription(scene.root(), "Expand Brightness") != null }
                assertNull(findDescription(scene.root(), "Collapse Brightness"), "restoring placement does not restore a stale selection")
                assertTrue(shell.displayEffects.nightLight, "placement changes do not clear session effects")
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun screenshotTileDisablesWhileRealCaptureRunsAndReadsTheManagedNotificationPreference() {
        // Hold capture continuations, not capture state, while the real host writes its PNG on IO.
        val pending = ConcurrentLinkedQueue<Runnable>()
        val captureDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                pending.add(block)
            }
        }
        val captureScope = CoroutineScope(captureDispatcher + SupervisorJob())
        val notifications = NotificationHost(scope)
        var captureFrames = 0
        var timestamp = 1_700_000_000_123L
        val capture = ScreenCaptureHost(
            outputDir = tmp.resolve("tile-screenshots"),
            captureFrame = {
                captureFrames++
                ImageBitmap(24, 16)
            },
            notifications = NotificationsAdapter(notifications),
            clock = { timestamp++ },
        )
        val captureShell = TestShellScope(captureScope, notificationHost = notifications, screenCapture = capture)
        val applets = AppletHost(listOf(ScreenshotApplet))
        val backStack = NavBackStack<SettingsRoute>(SettingsRoute.ControlCenter)
        val scene = controlCenterScene(applets, notifications, backStack, shellScope = captureShell)
        fun finishCapture() {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (capture.isCapturing || pending.isNotEmpty()) {
                pending.poll()?.run()
                scene.frame()
                check(System.nanoTime() < deadline) { "Timed out waiting for the real screenshot PNG write" }
                Thread.sleep(1)
            }
        }
        fun assertPng(path: Path) {
            Image.makeFromEncoded(Files.readAllBytes(path)).use { image ->
                assertEquals(24, image.width)
                assertEquals(16, image.height)
            }
        }
        try {
            scene.frame()
            scene.click(requireNotNull(findText(scene.root(), "Capture screen")).boundsInRoot.center)
            requireNotNull(pending.poll()).run()
            assertTrue(capture.isCapturing)
            scene.frame()
            val tile = requireNotNull(findTag(scene.root(), "capture-screen-tile"))
            assertEquals(1, findAllByRole(tile, Role.Button).count {
                it.config.getOrNull(SemanticsProperties.Disabled) != null
            })
            scene.click(requireNotNull(findText(tile, "Capturing…")).boundsInRoot.center)
            scene.click(requireNotNull(findDescription(scene.root(), "Expand Screenshot")).boundsInRoot.center)
            scene.awaitFrame("busy Screenshot detail") { findTag(scene.root(), "capture-screen-button") != null }
            assertNotNull(
                requireNotNull(findTag(scene.root(), "capture-screen-button")).config.getOrNull(SemanticsProperties.Disabled),
                "the independent chevron remains usable while both capture actions are disabled",
            )
            finishCapture()
            assertEquals(1, captureFrames, "a disabled main tile cannot start another capture")
            val first = assertNotNull(capture.lastCapture)
            assertPng(first.path)
            assertEquals(1, notifications.notifications.size)

            scene.click(requireNotNull(findTag(scene.root(), "open-settings-button")).boundsInRoot.center)
            scene.awaitFrame("Settings home") { findTag(scene.root(), "nav-applets") != null }
            scene.click(requireNotNull(findTag(scene.root(), "nav-applets")).boundsInRoot.center)
            repeat(20) { scene.frame() }
            scene.awaitFrame("Screenshot accordion") { findTag(scene.root(), "applet-settings-toggle-${ScreenshotApplet.id}") != null }
            scene.click(requireNotNull(findTag(scene.root(), "applet-settings-toggle-${ScreenshotApplet.id}")).boundsInRoot.center)
            repeat(20) { scene.frame() }
            scene.awaitFrame("Screenshot preferences") { findText(scene.root(), "Notify after capture") != null }
            scene.click(requireNotNull(findText(scene.root(), "Notify after capture")).boundsInRoot.center)
            scene.pressKey(Key.Escape)
            repeat(20) { scene.frame() }
            scene.awaitFrame("Settings home after preferences") { findTag(scene.root(), "nav-applets") != null }
            scene.pressKey(Key.Escape)
            repeat(20) { scene.frame() }
            scene.awaitFrame("control center after preferences") { findTag(scene.root(), "capture-screen-tile") != null }

            val captureTile = requireNotNull(findTag(scene.root(), "capture-screen-tile"))
            scene.click(requireNotNull(findText(captureTile, "Capture screen")).boundsInRoot.center)
            requireNotNull(pending.poll()).run()
            finishCapture()
            val second = assertNotNull(capture.lastCapture)
            assertTrue(second.path != first.path)
            assertPng(second.path)
            assertEquals(2, captureFrames)
            assertEquals(1, notifications.notifications.size, "the tile uses the notification preference edited in Settings")
        } finally {
            scene.close()
            captureScope.cancel()
        }
    }

    @Test
    fun paletteStyleIsASingleChoiceAndAppearanceOmitsLegacyWindowGap() {
        var settings by mutableStateOf(SettingsState())
        val applets = AppletHost(BuiltInApplets)
        val keybinds = keybindHost()
        val scene = testShellScene(900, 1400, shell) {
            MaterialTheme {
                SettingsPanel(
                    settings = settings,
                    onSettingsChange = { settings = it },
                    applets = applets,
                    onAppletPlacement = { _, _ -> },
                    keybinds = keybinds,
                    windowGap = 8.dp,
                    onWindowGapChange = {},
                    onExit = {},
                    launcherConfigurator = {},
                )
            }
        }
        try {
            scene.frame()
            val root = scene.root()
            assertNotNull(findTag(root, "kons-hero-card"), "Settings home renders the Kons hero card")
            val appearanceTile = requireNotNull(
                findAll(root) { it.config.getOrNull(SemanticsProperties.TestTag) == "nav-appearance" }.firstOrNull(),
            )
            scene.click(appearanceTile.boundsInRoot.center)
            repeat(20) { scene.frame() }
            val vibrant = requireNotNull(findText(scene.root(), "Vibrant"))
            scene.click(vibrant.boundsInRoot.center)
            assertEquals(PaletteStyle.Vibrant, settings.paletteStyle)
            scene.click(requireNotNull(findText(root, "Vibrant")).boundsInRoot.center)
            assertEquals(PaletteStyle.Vibrant, settings.paletteStyle, "a radio choice never clears itself")
            assertNull(findDescription(scene.root(), "Window gap"), "Appearance omits redundant Window gap slider")
        } finally {
            scene.close()
        }
    }

    @Test
    fun keybindEditorUsesCheckboxesForModifiersAndOnlyPublishesOnApply() {
        val host = hydratedKeybinds()
        val action = ShellAction.FocusLeft
        val scene = testShellScene(720, 1400, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    KeybindSettings(host)
                }
            }
        }
        try {
            scene.frame()
            val root = scene.root()
            scene.click(requireNotNull(findText(root, action.label)).boundsInRoot.center)
            scene.frame()
            assertTrue(findText(scene.root(), "Apply") != null)

            val checkboxes = findAllByRole(scene.root(), Role.Checkbox)
            assertTrue(checkboxes.size >= 4, "Ctrl/Alt/Super/Shift are checkboxes")
            val initialOn = checkboxes.count { it.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On }
            assertTrue(initialOn > 0, "the default Super/Alt chords show their checked state")
            assertEquals(
                1,
                findAll(scene.root()) {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.any { description -> description == "Remove binding" } == true
                }.size / 4,
                "one modifier row per default chord",
            )

            scene.click(requireNotNull(findText(scene.root(), "Ctrl")).boundsInRoot.center)
            scene.frame()
            val edited = findAllByRole(scene.root(), Role.Checkbox)
            assertEquals(initialOn + 1, edited.count { it.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On })
            assertEquals(
                1,
                edited.count {
                    it.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On &&
                        it.config.getOrNull(SemanticsProperties.Text)?.any { run -> run.text == "Ctrl" } == true
                },
            )
            assertTrue(
                host.chords(action.id).none { it.modifiers and KeyModifiers.Ctrl != 0 },
                "editing only changes the draft",
            )

            scene.click(requireNotNull(findText(scene.root(), "Cancel")).boundsInRoot.center)
            scene.frame()
            assertTrue(host.chords(action.id).none { it.modifiers and KeyModifiers.Ctrl != 0 })

            scene.click(requireNotNull(findText(scene.root(), action.label)).boundsInRoot.center)
            scene.frame()
            scene.click(requireNotNull(findText(scene.root(), "Ctrl")).boundsInRoot.center)
            scene.frame()
            scene.click(requireNotNull(findText(scene.root(), "Apply")).boundsInRoot.center)
            scene.frame()
            assertTrue(host.chords(action.id).any { it.modifiers and KeyModifiers.Ctrl != 0 }, "Apply publishes the draft")
        } finally {
            scene.close()
        }
    }

    @Test
    fun disabledShortcutEditorCannotExpandAndClosesAnOpenKeyMenu() {
        var host by mutableStateOf(keybindHost())
        val action = ShellAction.FocusLeft
        val scene = testShellScene(720, 1400, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    KeybindSettings(host)
                }
            }
        }
        try {
            scene.frame()
            scene.click(requireNotNull(findText(scene.root(), action.label)).boundsInRoot.center)
            scene.frame()
            assertNull(findText(scene.root(), "Apply"), "a host that is not ready cannot expand")

            host = hydratedKeybinds()
            scene.frame()
            scene.click(requireNotNull(findText(scene.root(), action.label)).boundsInRoot.center)
            scene.frame()
            val picker = requireNotNull(findDescription(scene.root(), "Key: DirectionLeft"))
            scene.click(picker.boundsInRoot.center)
            scene.frame()
            assertNotNull(scene.findAnyText("F"), "the key menu lists BindingKey members")

            host = keybindHost()
            repeat(20) { scene.frame() }
            assertNull(scene.findAnyText("F"), "disabling the editor closes the open key menu")
            assertTrue(
                findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.Disabled) != null }.isNotEmpty(),
                "the open editor reports its controls as disabled",
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun closedNotificationShadeHidesActionsAndCannotCompleteAPress() {
        val navigation = ShellNavigationState(ShellPreview.Applets, WindowManagerState(), ShellDragState())
        var settings by mutableStateOf(SettingsState(darkTheme = false))
        val backStack = navigation.settingsBackStack
        val scene = notificationShadeScene(
            navigation = navigation,
            settings = { settings },
            onSettingsChange = { settings = it },
        )
        try {
            scene.awaitFrame("full shade controls become interactive") {
                navigation.notificationShade.isSettled && findText(scene.root(), "Night light") != null
            }
            assertNotNull(findText(scene.root(), "Night light"), "Control center root shows applets directly")
            val openSettings = requireNotNull(
                findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.TestTag) == "open-settings-button" }.firstOrNull(),
            )
            scene.click(openSettings.boundsInRoot.center)
            scene.awaitFrame("shade settings home") { findTag(scene.root(), "nav-appearance") != null }
            assertEquals(listOf(SettingsRoute.ControlCenter, SettingsRoute.Home), backStack.toList())
            val appearanceTile = requireNotNull(
                findAll(scene.root()) { it.config.getOrNull(SemanticsProperties.TestTag) == "nav-appearance" }.firstOrNull(),
            )
            scene.click(appearanceTile.boundsInRoot.center)
            scene.awaitFrame("shade appearance settings") { findText(scene.root(), "Dark theme") != null }
            assertNotNull(findText(scene.root(), "Dark theme"))
            assertNull(findText(scene.root(), "Night light"))

            navigation.closePanels()
            scene.frame()
            assertNull(findText(scene.root(), "Dark theme"), "closed content leaves the semantics tree")
            repeat(6) { scene.pressKey(Key.Tab) }
            assertNull(scene.focusedNode()?.let { findText(it, "Dark theme") })
            assertNull(findTag(scene.root(), "kons-hero-card"), "closed settings hero leaves semantics tree")

            scene.awaitFrame("closed shade removes its hit target") {
                !navigation.notificationShade.isVisible && findTag(scene.root(), "notification-shade-surface") == null
            }
            navigation.expandNotificationControls()
            scene.awaitFrame("reopened shade controls become interactive") {
                findText(scene.root(), "Dark theme") != null
            }
            val darkTheme = requireNotNull(findText(scene.root(), "Dark theme"))
            scene.pointer(PointerEventType.Press, darkTheme.boundsInRoot.center, true)
            navigation.closePanels()
            scene.frame()
            scene.pointer(PointerEventType.Release, darkTheme.boundsInRoot.center, false)
            scene.frame()
            assertFalse(settings.darkTheme, "a press completed after closing must not activate the control")
        } finally {
            scene.close()
        }
    }

    @Test
    fun dragTargetFollowsBoundsOwnership() {
        val drag = ShellDragState()
        val wm = WindowManagerState()
        val first = requireNotNull(wm.addApplet(BrightnessApplet))
        val second = requireNotNull(wm.placeLauncher())
        drag.startSlot(first, Offset(50f, 50f))
        assertEquals(ShellDragPayload.Slot(first), drag.payload)
        drag.setWorkspaceBounds(
            mapOf(
                WorkspaceId(1) to Rect(0f, 0f, 100f, 100f),
                WorkspaceId(2) to Rect(200f, 0f, 300f, 100f),
            ),
        )
        assertEquals(WorkspaceId(1), drag.target)
        drag.removeWorkspaceBounds(WorkspaceId(1))
        assertNull(drag.target, "removing a bound retargets without waiting for a move")
        assertNull(drag.end())

        drag.startSlot(second, Offset(250f, 50f))
        drag.update(Offset(250f, 50f))
        assertEquals(WorkspaceId(2), drag.target)
        drag.clearWorkspaceBounds()
        assertNull(drag.target)
        assertNull(drag.end())

        drag.update(Offset(250f, 50f))
        assertNull(drag.target, "an inactive drag never invents a target")
        drag.setWorkspaceBounds(mapOf(WorkspaceId(2) to Rect(200f, 0f, 300f, 100f)))
        assertNull(drag.target)
    }

    @Test
    fun galleryDragsCreateContentWhileExistingDragsKeepTheirSlotIdentity() {
        val wm = WindowManagerState(2)
        val id = requireNotNull(wm.addApplet(BrightnessApplet))
        val drag = ShellDragState()
        val target = wm.workspaces.last().id
        val point = Offset(30f, 40f)
        drag.setWorkspaceBounds(mapOf(target to Rect(0f, 0f, 100f, 100f)))

        drag.startApplet(BrightnessApplet, point)
        assertEquals(ShellDragPayload.NewApplet(BrightnessApplet), drag.payload)
        assertEquals(target, drag.end())
        assertNull(drag.payload)
        assertFalse(drag.isActive)

        drag.startSlot(id, point)
        assertTrue(wm.replaceContent(id, WorkspaceContent.Launcher))
        assertEquals(ShellDragPayload.Slot(id), drag.payload, "content changes cannot change the item being carried")
        assertEquals(target, drag.target)
        drag.cancel()
        assertNull(drag.payload)
        assertNull(drag.target)
        assertEquals(Offset.Zero, drag.rootPosition)
    }

    @Test
    fun appletSettingsKeepEachInstanceBoundToItsControlsAfterReordering() {
        val applets = AppletHost(BuiltInApplets)
        val wm = WindowManagerState(2)
        val first = requireNotNull(wm.addApplet(BrightnessApplet))
        val second = requireNotNull(wm.addApplet(BrightnessApplet))
        val remote = requireNotNull(wm.addApplet(BrightnessApplet, wm.workspaces.last().id))
        val keybinds = keybindHost()
        val backStack = NavBackStack<SettingsRoute>(SettingsRoute.ControlCenter, SettingsRoute.Home, SettingsRoute.Applets)
        val scene = testShellScene(600, 1800, shell) {
            MaterialTheme {
                SettingsPanel(
                    settings = SettingsState(),
                    onSettingsChange = {},
                    applets = applets,
                    onAppletPlacement = applets::setPlacement,
                    keybinds = keybinds,
                    windowGap = 8.dp,
                    onWindowGapChange = {},
                    onExit = {},
                    launcherConfigurator = {},
                    appletPlacements = wm::appletPlacements,
                    onAddApplet = { kind -> wm.addApplet(kind) },
                    onRemoveApplet = { id -> wm.removeSlot(id) },
                    onMoveAppletSlot = { id, delta -> wm.moveSlotInOrder(id, delta) },
                    backStack = backStack,
                )
            }
        }
        try {
            scene.frame()
            val toggle = requireNotNull(findTag(scene.root(), "applet-settings-toggle-${BrightnessApplet.id}"))
            scene.click(toggle.boundsInRoot.center)
            repeat(20) { scene.frame() }
            val workspaceName = wm.workspaces.first().name
            val later = requireNotNull(findDescription(scene.root(), "Move ${BrightnessApplet.label} instance in $workspaceName later"))
            scene.click(later.boundsInRoot.center)
            scene.frame()
            assertEquals(listOf(second, first), wm.activeSlots())

            val placements = wm.appletPlacements(BrightnessApplet).filter { it.activeWorkspace }
            val label = "Remove ${BrightnessApplet.label} from $workspaceName"
            val buttons = scene.allRoots().flatMap { root ->
                findAll(root) { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
            }
            val remove = buttons[placements.indexOfFirst { it.slotId == first }]
            scene.click(remove.boundsInRoot.center)
            scene.frame()
            assertNull(wm.entry(first))
            assertNotNull(wm.entry(second))
            assertNotNull(wm.entry(remote), "the same kind in another workspace has independent controls")
        } finally {
            scene.close()
        }
    }

    @Test
    fun appButtonMenuUsesTheLatestCallbackWithoutRestartingTheGesture() {
        var sink by mutableStateOf<(Boolean) -> Unit>({})
        var first = 0
        var second = 0
        var menuOpen by mutableStateOf(false)
        val app = uk.yurin.kons.apps.DesktopApp(
            id = "app.desktop",
            name = "App",
            genericName = null,
            comment = null,
            icon = null,
            exec = "true",
            workingDirectory = null,
            terminal = false,
            keywords = emptyList(),
            categories = emptyList(),
            source = java.nio.file.Path.of("/tmp/app.desktop"),
        )
        sink = { first++ }
        val scene = testShellScene(240, 200, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize().padding(16.dp)) {
                    AppButton(
                        app = app,
                        loader = null,
                        iconSize = 48.dp,
                        showLabel = true,
                        pinned = true,
                        menuOpen = menuOpen,
                        onMenuOpenChange = { menuOpen = it; sink(it) },
                        onUnpinned = {},
                        onMovePinned = { _, _ -> },
                        onClick = {},
                    )
                }
            }
        }
        try {
            scene.frame()
            val center = requireNotNull(findText(scene.root(), "App")).boundsInRoot.center
            fun rightClick() {
                time += 10
                scene.sendPointerEvent(
                    PointerEventType.Press,
                    center,
                    timeMillis = time,
                    buttons = PointerButtons(isSecondaryPressed = true),
                    button = PointerButton.Secondary,
                )
                time += 10
                scene.sendPointerEvent(
                    PointerEventType.Release,
                    center,
                    timeMillis = time,
                    buttons = PointerButtons(),
                    button = PointerButton.Secondary,
                )
                scene.frame()
            }
            rightClick()
            assertEquals(1, first)
            menuOpen = false
            repeat(30) { scene.frame() }
            sink = { second++ }
            scene.frame()
            rightClick()
            assertEquals(1, first, "the old callback is no longer used")
            assertEquals(1, second, "the latest callback opens the menu")
        } finally {
            scene.close()
        }
    }

    @Test
    fun closingARepositoryKeepsItsParentScopeAlive() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val repo = ApplicationRepository(
            parentScope = scope,
            scanner = { emptyList() },
            defaultPins = { emptyList() },
            iconLoaderFactory = { createAppIconLoader() },
            watchPaths = ApplicationWatchPaths(emptyList(), emptyList(), emptyList()),
        )
        try {
            repo.start()
            repo.close()
            repo.close()
            assertTrue(scope.isActive, "a repository must not cancel the scope it was given")
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun hydratedShortcutHostCancellationDoesNotPublishReady() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = ShellStateStore(scope = scope, file = createTempStateFile())
            val host = keybindHost(store.preferences)
            var cancelled = false
            try {
                withTimeout(0) { host.hydrate() }
            } catch (_: kotlinx.coroutines.CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled, "hydrate must propagate cancellation")
            assertFalse(host.ready, "a cancelled hydrate must not mark the host ready")
            host.hydrate()
            assertTrue(host.ready)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun nav3SettingsNavigatesSubpagesAndAppletsPlacementAndLauncherSelectorWork() {
        var settings by mutableStateOf(SettingsState())
        val applets = AppletHost(BuiltInApplets)
        val keybinds = keybindHost()
        val wm = WindowManagerState(2)
        val backStack = NavBackStack<SettingsRoute>(SettingsRoute.Home)

        val scene = testShellScene(420, 960, shell) {
            MaterialTheme {
                SettingsPanel(
                    settings = settings,
                    onSettingsChange = { settings = it },
                    applets = applets,
                    onAppletPlacement = applets::setPlacement,
                    keybinds = keybinds,
                    currentWorkspaceName = wm.workspaces.first().name,
                    appletPlacements = wm::appletPlacements,
                    onAddApplet = { kind -> wm.addApplet(kind) },
                    onRemoveApplet = { slot -> wm.removeSlot(slot) },
                    onMoveAppletSlot = { slot, delta -> wm.moveSlotInOrder(slot, delta) },
                    windowGap = 8.dp,
                    onWindowGapChange = {},
                    onExit = {},
                    launcherConfigurator = {
                        Launcher.Configurator(
                            state = settings.launcher,
                            onSet = { next -> settings = settings.copy(launcher = next) },
                        )
                    },
                    backStack = backStack,
                )
            }
        }
        try {
            scene.frame()
            assertEquals(listOf<SettingsRoute>(SettingsRoute.Home), backStack.toList())

            fun mainRoot() = scene.semanticsOwners.first().rootSemanticsNode

            // Navigate to Launcher subpage via Nav3 hub card
            val navLauncher = requireNotNull(
                findAll(mainRoot()) { it.config.getOrNull(SemanticsProperties.TestTag) == "nav-launcher" }.firstOrNull(),
            )
            scene.click(navLauncher.boundsInRoot.center)
            repeat(20) { scene.frame() }
            assertEquals(listOf(SettingsRoute.Home, SettingsRoute.Launcher), backStack.toList())
            assertNotNull(findDescription(mainRoot(), "Back to settings"))

            // Switch Launcher kind to List via the segmented selector
            scene.click(requireNotNull(findText(mainRoot(), "List")).boundsInRoot.center)
            scene.frame()
            assertEquals(LauncherKind.List, settings.launcher.kind)

            // Escape pops Nav3 backstack back to Home
            scene.pressKey(Key.Escape)
            repeat(20) { scene.frame() }
            assertEquals(listOf<SettingsRoute>(SettingsRoute.Home), backStack.toList())

            // Navigate to Applets subpage (collapsed accordion by default, no empty filler)
            val navApplets = requireNotNull(
                findAll(mainRoot()) { it.config.getOrNull(SemanticsProperties.TestTag) == "nav-applets" }.firstOrNull(),
            )
            scene.click(navApplets.boundsInRoot.center)
            repeat(20) { scene.frame() }
            assertEquals(listOf(SettingsRoute.Home, SettingsRoute.Applets), backStack.toList())
            assertFalse(BrightnessApplet.hasConfigurator)
            assertNull(findText(mainRoot(), "Night light"), "display controls are not persistent applet preferences")
            assertNull(findText(mainRoot(), "Not placed in any workspace yet."))
            assertNull(findText(mainRoot(), "Add to Workspace 1"), "accordion starts collapsed")

            val brightnessToggle = requireNotNull(findTag(mainRoot(), "applet-settings-toggle-${BrightnessApplet.id}"))
            scene.click(brightnessToggle.boundsInRoot.center)
            repeat(20) { scene.frame() }

            // Place two instances in the active workspace plus one in workspace 2.
            wm.addApplet(BrightnessApplet, WorkspaceId(2))
            scene.frame()
            scene.click(requireNotNull(findText(mainRoot(), "Add to Workspace 1")).boundsInRoot.center)
            repeat(15) { scene.frame() }
            scene.click(requireNotNull(findText(mainRoot(), "Add to Workspace 1")).boundsInRoot.center)
            repeat(15) { scene.frame() }
            assertEquals(3, wm.appletCount(BrightnessApplet))
            assertEquals(2, wm.appletPlacements(BrightnessApplet).count { it.activeWorkspace })
            assertNotNull(findText(mainRoot(), "Workspace 2"), "placements list every workspace instance")

            // Reorder the first active instance later and verify the slot order changed.
            val before = wm.appletPlacements(BrightnessApplet)
            val firstActive = before.first { it.activeWorkspace }
            val moveLater = requireNotNull(
                findDescription(
                    mainRoot(),
                    "Move Brightness instance in ${firstActive.workspaceName} later",
                ),
            )
            scene.click(moveLater.boundsInRoot.center)
            scene.frame()
            val after = wm.appletPlacements(BrightnessApplet)
            assertTrue(
                after.indexOfFirst { it.slotId == firstActive.slotId } >
                    before.indexOfFirst { it.slotId == firstActive.slotId },
                "slot ordering moves the chosen instance",
            )

            // Remove that same identity after its row has moved.
            val removeLabel = "Remove Brightness from ${firstActive.workspaceName}"
            val removers = findAll(mainRoot()) {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(removeLabel) == true
            }
            val remove = removers[after.filter { it.activeWorkspace }.indexOfFirst { it.slotId == firstActive.slotId }]
            scene.click(remove.boundsInRoot.center)
            scene.frame()
            assertEquals(2, wm.appletCount(BrightnessApplet))
            assertNull(wm.entry(firstActive.slotId))
            assertEquals(
                after.map { it.slotId }.toSet() - firstActive.slotId,
                wm.appletPlacements(BrightnessApplet).map { it.slotId }.toSet(),
                "other instances keep their identities",
            )

            // Toggle control center visibility
            assertTrue(applets.placement(BrightnessApplet).inDrawer)
            val controlCenterText = requireNotNull(findText(mainRoot(), "Brightness in control center"))
            val controlCenterToggle = requireNotNull(
                findAll(mainRoot()) {
                    it.config.getOrNull(SemanticsProperties.ToggleableState) != null &&
                        it.boundsInRoot.contains(controlCenterText.boundsInRoot.center)
                }.firstOrNull(),
            )
            requireNotNull(controlCenterToggle.config.getOrNull(SemanticsActions.OnClick)).action?.invoke()
            scene.frame()
            assertFalse(applets.placement(BrightnessApplet).inDrawer)

            // Pop back via header button
            scene.click(requireNotNull(findDescription(mainRoot(), "Back to settings")).boundsInRoot.center)
            repeat(20) { scene.frame() }
            assertEquals(listOf<SettingsRoute>(SettingsRoute.Home), backStack.toList())
        } finally {
            scene.close()
        }
    }


    @Test
    fun screenshotConfiguratorOnlyEditsTheNotificationPreference() {
        var value by mutableStateOf(ScreenshotPreferences())
        var changes = 0
        val preferences = testPreferences({ value }) {
            changes++
            value = it
        }
        val scene = testShellScene(420, 160, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize().padding(16.dp)) {
                    ScreenshotApplet.Configurator(preferences)
                }
            }
        }
        try {
            scene.frame()
            assertTrue(ScreenshotApplet.hasConfigurator)
            assertNotNull(findText(scene.root(), "Notify after capture"))
            assertNull(findText(scene.root(), "Capture screen"))
            assertNull(findDescription(scene.root(), "Latest screenshot preview"))
            scene.click(requireNotNull(findText(scene.root(), "Notify after capture")).boundsInRoot.center)
            assertFalse(value.notifyOnCapture)
            assertEquals(1, changes)
            assertNull(shell.screenCapture.lastCapture)
            assertFalse(shell.screenCapture.isCapturing)
        } finally {
            scene.close()
        }
    }

    @Test
    fun shortcutCheatSheetAndInlineMenuBadgesReflectCustomizedShortcuts() {
        val host = hydratedKeybinds()
        assertEquals("Mod+Space", host.primaryHint(ShellAction.ToggleLauncher.id))
        runBlocking {
            assertTrue(
                host.replace(
                    ShellAction.ToggleMaximized.id,
                    listOf(uk.yurin.kons.keybind.KeyChord(uk.yurin.kons.keybind.BindingKey.F10, KeyModifiers.Super)),
                ),
            )
        }
        assertEquals("Super+F10", host.primaryHint(ShellAction.ToggleMaximized.id))

        var modalOpen by mutableStateOf(false)
        var openedSettings by mutableStateOf(false)
        val wm = WindowManagerState(2)
        val scene = testShellScene(900, 700, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    SlotActionsMenu(
                        title = "Editor",
                        maximized = false,
                        fullscreen = false,
                        workspaceId = WorkspaceId(1),
                        workspaces = wm.workspaces,
                        onMaximizedChange = {},
                        onFullscreenChange = {},
                        onMoveToWorkspace = {},
                        keybinds = host,
                    )
                    ShortcutCheatSheetModal(
                        open = modalOpen,
                        keybinds = host,
                        onOpenSettings = { openedSettings = true },
                        onClose = { modalOpen = false },
                    )
                }
            }
        }
        try {
            scene.frame()
            fun mainRoot() = scene.semanticsOwners.first().rootSemanticsNode
            scene.click(requireNotNull(findDescription(mainRoot(), "Editor actions")).boundsInRoot.center)
            repeat(15) { scene.frame() }
            assertNotNull(
                scene.allRoots().firstNotNullOfOrNull { findText(it, "Super+F10") },
                "SlotActionsMenu displays the live customized shortcut badge",
            )
            scene.click(requireNotNull(scene.allRoots().firstNotNullOfOrNull { findText(it, "Maximize") }).boundsInRoot.center)
            repeat(15) { scene.frame() }

            modalOpen = true
            repeat(20) { scene.frame() }
            assertNotNull(findText(mainRoot(), "Keyboard shortcuts"))
            val customizeBtn = requireNotNull(
                findAll(mainRoot()) { it.config.getOrNull(SemanticsProperties.TestTag) == "edit-shortcuts-in-settings" }.firstOrNull(),
            )
            scene.click(customizeBtn.boundsInRoot.center)
            assertTrue(openedSettings)
        } finally {
            scene.close()
        }
    }

    @Test
    fun kbdAndKbdChordRenderTypedSpecialKeysWithAccessibleSemantics() {
        val modArrow = KeycapChord(listOf(Keycap.Special(SpecialKey.Mod), Keycap.Special(SpecialKey.ArrowLeft)))
        val superF10 = KeyChord(BindingKey.F10, KeyModifiers.Super)
        val scene = testShellScene(360, 160, shell) {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    KbdChord(chord = superF10)
                    KbdChord(chord = modArrow)
                    Kbd(key = SpecialKey.ArrowRight)
                }
            }
        }
        try {
            scene.frame()
            val root = scene.root()
            assertNotNull(findText(root, "Super+F10"))
            assertNotNull(findDescription(root, "Super + F10"))
            assertNotNull(findText(root, "Mod+←"))
            assertNotNull(findDescription(root, "Mod + Left arrow"))
            assertNotNull(findDescription(root, "Right arrow"))
            assertNull(findText(root, "Super"), "Merged KbdChord semantics must not leak standalone modifier keycaps")
            assertNull(findText(root, "F10"))
            assertNull(findText(root, "←"), "Arrow keys render vector icons rather than raw Unicode arrow text")
            assertNull(findText(root, "→"))
        } finally {
            scene.close()
        }
    }
    private fun createTempStateFile(): java.io.File {
        val dir = java.nio.file.Files.createTempDirectory("kons-controls-test")
        dir.toFile().deleteOnExit()
        return dir.resolve("state.preferences_pb").toFile()
    }
}

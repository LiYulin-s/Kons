@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skiko.SceneDispatcher
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.PowerState
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.clock.ClockCalendarApplet
import uk.yurin.kons.shell.applets.clock.ClockPreferences
import uk.yurin.kons.shell.applets.media.MediaApplet
import uk.yurin.kons.shell.applets.media.MediaPreferences
import uk.yurin.kons.shell.applets.power.PowerApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotPreferences
import uk.yurin.kons.shell.chrome.BindNotificationShadeMotion
import uk.yurin.kons.shell.chrome.NotificationShade
import uk.yurin.kons.shell.chrome.ShadeStage
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.shell.lock.LocalLockSession
import uk.yurin.kons.shell.lock.LockScreenController
import uk.yurin.kons.shell.lock.LockScreenOverlay
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.settings.DisplayOutputPreference
import uk.yurin.kons.shell.settings.InputPreferences
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.system.AuthResult
import uk.yurin.wlroots.TouchpadClickMethod
import uk.yurin.wlroots.TouchpadScrollMethod
import uk.yurin.wlroots.WlrootsOutput

class UpgradeVerificationTest {
    private var clockMs = 0L

    @AfterTest
    fun resetClock() {
        SceneDispatcher.reset()
        clockMs = 0L
    }

    private fun ImageComposeScene.pump(frames: Int = 4, stepMs: Long = 16L) {
        repeat(frames) {
            Snapshot.sendApplyNotifications()
            clockMs += stepMs
            SceneDispatcher.advanceTo(clockMs)
            render(clockMs * 1_000_000L).close()
        }
    }

    private fun ImageComposeScene.root(): SemanticsNode = semanticsOwners.first().rootSemanticsNode

    private fun ImageComposeScene.click(node: SemanticsNode) {
        val center = node.boundsInRoot.center
        clockMs += 10L
        sendPointerEvent(PointerEventType.Press, center, timeMillis = clockMs, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
        pump(2)
        clockMs += 10L
        sendPointerEvent(PointerEventType.Release, center, timeMillis = clockMs, buttons = PointerButtons(isPrimaryPressed = false), button = PointerButton.Primary)
        pump(4)
    }

    private fun collectText(node: SemanticsNode, out: MutableList<String> = mutableListOf()): List<String> {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.children.forEach { collectText(it, out) }
        return out
    }

    private fun findTag(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        return node.children.firstNotNullOfOrNull { findTag(it, tag) }
    }

    private fun findText(node: SemanticsNode, substring: String): SemanticsNode? {
        val label = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
        if (label.contains(substring)) return node
        return node.children.firstNotNullOfOrNull { findText(it, substring) }
    }

    @Test
    fun lockScreenControllerAuthenticatesRejectsBadPasswordAndUnlocksOnValidPassword() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var lockSignal = false
        val controller = LockScreenController(
            scope = scope,
            authenticator = { _, pwd ->
                if (String(pwd) == "correct-horse") AuthResult.Success else AuthResult.Failure("Incorrect password")
            },
            username = "yurin",
            onLockStateChanged = { lockSignal = it },
        )
        try {
            assertFalse(controller.locked)
            controller.lock()
            assertTrue(controller.locked)
            assertTrue(lockSignal)

            controller.submitPassword("wrong")
            assertTrue(controller.locked)
            assertEquals("Incorrect password", controller.errorMessage)
            assertEquals(1, controller.failedAttemptTick)

            controller.submitPassword("correct-horse")
            assertFalse(controller.locked)
            assertFalse(lockSignal)
            assertNull(controller.errorMessage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lockScreenOverlayRendersClockUserAndPasswordInput() {
        val scope = CoroutineScope(SupervisorJob() + SceneDispatcher)
        val system = TestSystemControls(power = TestPowerControls(PowerState(available = true, hasBattery = true, batteryPercentage = 91.0, canSuspend = true, canReboot = true, canPowerOff = true)))
        val controller = LockScreenController(
            scope = scope,
            authenticator = { _, _ -> AuthResult.Success },
            username = "yurin",
        )
        controller.lock()
        val scene = ImageComposeScene(width = 960, height = 640) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                LockScreenOverlay(
                    controller = controller,
                    use24Hour = true,
                    system = system,
                    reduceTransparency = false,
                )
            }
        }
        try {
            scene.pump()
            assertNotNull(findTag(scene.root(), "lock-screen-overlay"))
            assertNotNull(findTag(scene.root(), "lock-password-input"))
            assertNotNull(findTag(scene.root(), "lock-submit-button"))
            val texts = collectText(scene.root()).joinToString("\n")
            assertTrue(texts.contains("yurin"))
            assertTrue(texts.contains("91%"))
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @Test
    fun powerAppletExecutesLockAndSuspendImmediatelyAndReplacesGridInPlaceOnRestart() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val system = TestSystemControls(
            power = TestPowerControls(PowerState(available = true, canSuspend = true, canReboot = true, canPowerOff = true)),
        )
        val testScope = TestShellScope(coroutineScope = scope, system = system)
        var locked = 0
        val scene = ImageComposeScene(width = 320, height = 400) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(
                    LocalShellScope provides testScope,
                    LocalLockSession provides { locked++ },
                ) {
                    PowerApplet.FullView(testPreferences({ Unit }) {}, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            scene.pump()
            // Lock executes immediately without confirmation.
            scene.click(requireNotNull(findTag(scene.root(), "power-action-lock")))
            assertEquals(1, locked)
            assertNull(findTag(scene.root(), "power-confirm-card"))

            // Suspend executes immediately without confirmation.
            scene.click(requireNotNull(findTag(scene.root(), "power-action-suspend")))
            assertTrue("suspend" in system.power.actions)
            assertNull(findTag(scene.root(), "power-confirm-card"))

            // Restart replaces action grid IN PLACE (power-action-lock disappears while confirm is shown).
            scene.click(requireNotNull(findTag(scene.root(), "power-action-reboot")))
            scene.pump(12)
            assertNotNull(findTag(scene.root(), "power-confirm-card"))
            assertNull(findTag(scene.root(), "power-action-lock"), "Action grid must be replaced in place during confirmation")
            assertFalse("reboot" in system.power.actions)
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @Test
    fun appletsExposePersistedPreferencesInConfiguratorOnlyNotInPopovers() {
        val scope = CoroutineScope(SupervisorJob() + SceneDispatcher)
        val testScope = TestShellScope(coroutineScope = scope)
        val screenshotPrefs = testPreferences({ ScreenshotPreferences() }) {}
        val clockPrefs = testPreferences({ ClockPreferences() }) {}
        val mediaPrefs = testPreferences({ MediaPreferences() }) {}

        assertTrue(ScreenshotApplet.hasConfigurator)
        assertTrue(ClockCalendarApplet.hasConfigurator)
        assertTrue(MediaApplet.hasConfigurator)

        val popoverScene = ImageComposeScene(width = 360, height = 480) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    Box(Modifier.fillMaxSize()) {
                        ScreenshotApplet.FullView(screenshotPrefs, Modifier.fillMaxSize(), testScope)
                    }
                }
            }
        }
        try {
            popoverScene.pump()
            val text = collectText(popoverScene.root()).joinToString("\n")
            assertFalse(text.contains("Notify after capture"), "Screenshot popover must not embed persistent config switches")
        } finally {
            popoverScene.close()
        }

        val clockConfigScene = ImageComposeScene(width = 360, height = 300) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    ClockCalendarApplet.Configurator(clockPrefs, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            clockConfigScene.pump()
            val text = collectText(clockConfigScene.root()).joinToString("\n")
            assertTrue(text.contains("24-hour clock"))
            assertTrue(text.contains("Show seconds"))
            assertTrue(text.contains("Show date in top bar"))
        } finally {
            clockConfigScene.close()
        }

        val mediaConfigScene = ImageComposeScene(width = 480, height = 600) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    MediaApplet.Configurator(mediaPrefs, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            mediaConfigScene.pump()
            val text = collectText(mediaConfigScene.root()).joinToString("\n")
            assertTrue(text.contains("Fetch lyrics for allowed players"))
            assertTrue(text.contains("Allowed players"))
        } finally {
            mediaConfigScene.close()
            scope.cancel()
        }
    }

    @Test
    fun notificationShadeWidensSmoothlyWhenNavigatingIntoSettingsAndRendersNewSystemRoutes() {
        val scope = CoroutineScope(SupervisorJob() + SceneDispatcher)
        val wm = WindowManagerState(1)
        val navigation = ShellNavigationState(ShellPreview.None, wm, ShellDragState())
        val applets = AppletHost(BuiltInApplets)
        val keybinds = ShellKeybinds(
            wm = wm,
            windows = { emptyList() },
            toggleDrawer = {},
            launcher = {},
            closeDrawers = {},
            onCloseSlot = {},
            onMoveSlotToWorkspace = { _, _ -> false },
            toggleInputMethod = {},
            nextInputMethod = {},
            toggleOnScreenKeyboard = {},
            applets = applets,
            settings = SettingsHost(null),
            store = null,
        ).host
        val shell = TestShellScope(scope, wm)
        var settings by mutableStateOf(SettingsState())

        val scene = testShellScene(width = 1000, height = 800, scope = shell) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                BindNotificationShadeMotion(navigation)
                Box(Modifier.fillMaxSize()) {
                    NotificationShade(
                        state = navigation.notificationShade,
                        settings = settings,
                        onSettingsChange = { settings = it },
                        applets = applets,
                        onAppletPlacement = applets::setPlacement,
                        keybinds = keybinds,
                        windowGap = 8.dp,
                        onWindowGapChange = {},
                        onExit = {},
                        reduceTransparency = false,
                        onClose = {},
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
            navigation.toggleControlCenter()
            scene.pump(40)
            val ccWidth = requireNotNull(findTag(scene.root(), "notification-shade-surface")).boundsInRoot.width
            assertTrue(ccWidth in 360f..390f, "Control center should stay compact (~376dp), got $ccWidth")

            navigation.toggleSettings()
            scene.pump(45)
            val settingsWidth = requireNotNull(findTag(scene.root(), "notification-shade-surface")).boundsInRoot.width
            assertTrue(settingsWidth > ccWidth + 100f, "Settings drawer should widen to ~560dp, got $settingsWidth")

            // Navigate to each of the 4 new system settings pages.
            for ((navTag, screenTag) in listOf(
                "nav-displays" to "settings-displays-screen",
                "nav-sound" to "settings-sound-screen",
                "nav-input-devices" to "settings-input-screen",
                "nav-lock-security" to "settings-lock-screen",
            )) {
                scene.click(requireNotNull(findTag(scene.root(), navTag)))
                scene.pump(25)
                assertNotNull(findTag(scene.root(), screenTag), "Expected $screenTag after clicking $navTag")
                navigation.settingsBackStack.removeLastOrNull()
                scene.pump(25)
            }
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @Test
    fun hiDpiScaleSnappingAndInputPreferencesProjectionWorkAccurately() {
        assertEquals(1.25f, WlrootsOutput.snapFractionalScale(1.25f))
        assertEquals(1.5f, WlrootsOutput.snapFractionalScale(1.5f))
        assertEquals(4.0f, WlrootsOutput.snapFractionalScale(10f))
        assertEquals(0.5f, WlrootsOutput.snapFractionalScale(0.1f))

        val outPref = DisplayOutputPreference(scale = 1.75f, modeWidth = 3840, modeHeight = 2160, transform = 1)
        val req = outPref.toOutputConfigRequest()
        assertEquals(1.75f, req.scale)
        assertEquals(3840, req.modeWidth)
        assertEquals(2160, req.modeHeight)
        assertEquals(1, req.transform)

        val inputPref = InputPreferences(
            mouseNaturalScroll = true,
            mouseFlatAccel = true,
            touchpadNaturalScroll = false,
            touchpadScrollMethod = "edge",
            touchpadClickMethod = "button_areas",
        )
        val config = inputPref.toInputDeviceConfig()
        assertTrue(config.mouse.naturalScroll)
        assertTrue(config.mouse.flatAccel)
        assertFalse(config.touchpad.naturalScroll)
        assertEquals(TouchpadScrollMethod.Edge, config.touchpad.scrollMethod)
        assertEquals(TouchpadClickMethod.ButtonAreas, config.touchpad.clickMethod)
    }
}

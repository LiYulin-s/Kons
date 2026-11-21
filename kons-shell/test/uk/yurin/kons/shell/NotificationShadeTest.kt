package uk.yurin.kons.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.applet
import uk.yurin.kons.scope.ShellNotificationAction
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotApplet
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.notification.NotificationEvent
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.BindNotificationShadeMotion
import uk.yurin.kons.shell.chrome.NotificationShade
import uk.yurin.kons.shell.chrome.ShadeStage
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.chrome.notificationShadeDragModifier
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.workspace.WindowManagerState

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class NotificationShadeTest {
    private var time = 0L
    private val owner = CoroutineScope(SceneDispatcher + SupervisorJob())
    private val wm = WindowManagerState()
    private val drag = ShellDragState()
    private val navigation = ShellNavigationState(ShellPreview.None, wm, drag)
    private val state get() = navigation.notificationShade
    private val host = NotificationHost(owner)
    private var captureRequests = 0
    private var desktopClicks = 0
    private val shell = TestShellScope(owner, wm, notificationHost = host, captureFrame = { captureRequests++; null })
    private var viewport by mutableStateOf(IntSize(900, 760))
    private var consumeNative by mutableStateOf(false)

    @AfterEach
    fun dispose() {
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun scene(applets: AppletHost = AppletHost(BuiltInApplets), notifications: NotificationHost? = host): ImageComposeScene {
        val keybinds = keybindHost()
        return testShellScene(viewport.width, viewport.height, shell) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                BindNotificationShadeMotion(navigation)
                Box(
                    Modifier.size(viewport.width.dp, viewport.height.dp).pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (consumeNative) event.changes.forEach { it.consume() }
                            }
                        }
                    },
                ) {
                    Box(Modifier.fillMaxSize().clickable { desktopClicks++ })
                    TopBar(
                        expanded = navigation.activeDrawer == ActiveDrawer.Top,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = {
                            if (it) navigation.openDrawer(ActiveDrawer.Top) else navigation.closeDrawer(ActiveDrawer.Top)
                        },
                        onLauncher = {},
                        selectedApplet = navigation.selectedTopbarApplet,
                        onSelectApplet = navigation::selectTopbarApplet,
                        notifications = notifications,
                        onOpenNotifications = navigation::openNotifications,
                        notificationDragModifier = notificationShadeDragModifier(state, !drag.isActive),
                    )
                    NotificationShade(
                        state = state,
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
    }

    private fun ImageComposeScene.frame(delta: Long = 16) {
        Snapshot.sendApplyNotifications()
        time += delta
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.await(label: String, condition: () -> Boolean) {
        repeat(120) {
            frame()
            if (condition()) return
        }
        error("Timed out: $label; requested=${state.requestedStage}, settled=${state.draggableState.settledValue}, offset=${state.draggableState.offset}, ready=${state.isSettled}")
    }

    private fun ImageComposeScene.settleVisuals() {
        await("settled rendered surface") {
            !Snapshot.current.hasPendingChanges() &&
                !Snapshot.isApplyObserverNotificationPending && !hasInvalidations()
        }
    }

    private fun SemanticsNode.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun ImageComposeScene.tag(value: String): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { owner ->
            owner.rootSemanticsNode.find { it.config.getOrNull(SemanticsProperties.TestTag) == value }
        }

    private fun ImageComposeScene.pointer(type: PointerEventType, point: Offset, pressed: Boolean) {
        time += 16
        sendPointerEvent(
            type, point, timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
        frame()
    }

    private fun ImageComposeScene.release(point: Offset) {
        // A stationary sample separates positional settling from deliberate velocity flings.
        frame(200)
        pointer(PointerEventType.Move, point, true)
        pointer(PointerEventType.Release, point, false)
    }

    private fun ImageComposeScene.stage(stage: ShadeStage) {
        await("settled $stage") { state.isSettled && state.requestedStage == stage }
    }

    private fun ImageComposeScene.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.find(predicate) }

    private fun ImageComposeScene.text(value: String): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }

    private fun ImageComposeScene.description(value: String): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true }

    private fun ImageComposeScene.click(node: SemanticsNode) {
        val point = node.boundsInRoot.center
        pointer(PointerEventType.Press, point, true)
        pointer(PointerEventType.Release, point, false)
    }

    private fun ImageComposeScene.escape() {
        sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
        frame()
        sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
        frame()
    }

    private fun ImageComposeScene.scrollValue(): Float = requireNotNull(
        find { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
            ?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange),
    ).value()

    @Test
    fun rightTriggerTracksPointerAndSettlesBothStagesWithoutMovingHorizontally() {
        val scene = scene()
        try {
            scene.frame()
            assertNull(scene.tag("notification-shade-surface"))
            val trigger = assertNotNull(scene.tag("topbar-notifications-button")).boundsInRoot
            assertEquals(64f, trigger.width)
            assertEquals(900f, trigger.right)
            val start = trigger.center
            scene.pointer(PointerEventType.Press, start, true)
            assertEquals(ActiveDrawer.None, navigation.activeDrawer)
            scene.pointer(PointerEventType.Move, start + Offset(0f, 80f), true)
            scene.await("placed shade while pointer is still held") {
                scene.tag("notification-shade-surface") != null
            }
            val partial = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot
            scene.pointer(PointerEventType.Move, start + Offset(0f, 330f), true)
            val taller = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot
            assertTrue(taller.height > partial.height)
            assertEquals(partial.left, taller.left)
            assertEquals(376f, taller.width)
            assertEquals(52f, taller.top)
            assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
            scene.release(start + Offset(0f, 330f))
            scene.stage(ShadeStage.Notifications)
            assertEquals(420f, assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.height)

            val grip = assertNotNull(scene.tag("notification-shade-grip")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, grip, true)
            scene.pointer(PointerEventType.Move, grip + Offset(0f, 80f), true)
            scene.pointer(PointerEventType.Move, grip + Offset(0f, 240f), true)
            scene.release(grip + Offset(0f, 240f))
            scene.stage(ShadeStage.Controls)
            assertEquals(696f, assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.height)

            val fullGrip = assertNotNull(scene.tag("notification-shade-grip")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, fullGrip, true)
            scene.pointer(PointerEventType.Move, fullGrip - Offset(0f, 80f), true)
            scene.pointer(PointerEventType.Move, fullGrip - Offset(0f, 280f), true)
            scene.release(fullGrip - Offset(0f, 280f))
            scene.stage(ShadeStage.Notifications)
        } finally { scene.close() }
    }

    @Test
    fun returningToClosedBeforeReleaseDoesNotReadNotifications() {
        NotificationsAdapter(host).post(summary = "Still unread")
        val scene = scene()
        try {
            scene.frame()
            val start = assertNotNull(scene.tag("topbar-notifications-button")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, start, true)
            assertEquals(1, host.unreadCount)
            scene.pointer(PointerEventType.Move, start + Offset(0f, 130f), true)
            scene.pointer(PointerEventType.Move, start, true)
            scene.release(start)
            scene.stage(ShadeStage.Closed)
            assertEquals(1, host.unreadCount)
            assertEquals(ActiveDrawer.None, navigation.activeDrawer)
            assertNull(scene.tag("notification-shade-surface"))
        } finally { scene.close() }
    }

    @Test
    fun workspaceAndConsumedNativeSequencesNeverOpenShade() {
        val scene = scene()
        try {
            scene.frame()
            consumeNative = true
            scene.frame()
            val start = assertNotNull(scene.tag("topbar-notifications-button")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, start, true)
            scene.pointer(PointerEventType.Move, start + Offset(0f, 250f), true)
            scene.release(start + Offset(0f, 250f))
            assertEquals(ActiveDrawer.None, navigation.activeDrawer)
            assertFalse(state.isVisible)
            consumeNative = false
            scene.frame()
            scene.pointer(PointerEventType.Press, Offset(450f, 4f), true)
            scene.pointer(PointerEventType.Move, Offset(450f, 36f), true)
            scene.pointer(PointerEventType.Move, Offset(450f, 95f), true)
            scene.release(Offset(450f, 95f))
            assertEquals(ActiveDrawer.Top, navigation.activeDrawer)
            assertEquals(ShadeStage.Closed, state.requestedStage)
            assertFalse(state.isVisible)
        } finally { scene.close() }
    }

    @Test
    fun externalCloseDuringHeldDragCannotBeUndoneByLateRelease() {
        val scene = scene()
        try {
            scene.frame()
            val start = assertNotNull(scene.tag("topbar-notifications-button")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, start, true)
            scene.pointer(PointerEventType.Move, start + Offset(0f, 300f), true)
            assertTrue(state.isVisible)
            navigation.closePanels()
            scene.stage(ShadeStage.Closed)
            scene.release(start + Offset(0f, 300f))
            scene.stage(ShadeStage.Closed)
            assertEquals(ActiveDrawer.None, navigation.activeDrawer)
            assertNull(scene.tag("notification-shade-surface"))
        } finally { scene.close() }
    }

    @Test
    fun resizingAndZeroSizeRecoveryPreserveLogicalStage() {
        val scene = scene()
        try {
            scene.frame()
            navigation.expandNotificationControls()
            scene.stage(ShadeStage.Controls)
            viewport = IntSize(360, 360)
            scene.stage(ShadeStage.Controls)
            val small = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot
            assertEquals(336f, small.width)
            assertEquals(296f, small.height)
            viewport = IntSize.Zero
            scene.await("zero-sized shade leaves input and semantics") {
                scene.tag("notification-shade-surface") == null
            }
            assertTrue(state.draggableState.offset.isFinite())
            viewport = IntSize(900, 760)
            scene.stage(ShadeStage.Controls)
            scene.await("restored shade surface") { scene.tag("notification-shade-surface") != null }
            assertEquals(696f, assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.height)
        } finally { scene.close() }
    }

    @Test
    fun notificationEntryRemainsAvailableWithoutNotificationHost() {
        val scene = scene(AppletHost(emptyList()), notifications = null)
        try {
            scene.frame()
            val trigger = assertNotNull(scene.tag("topbar-notifications-button"))
            assertEquals("Open notifications", trigger.config.getOrNull(SemanticsActions.OnClick)?.label)
            assertTrue(trigger.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            scene.stage(ShadeStage.Notifications)
            assertNotNull(scene.tag("notification-shade-surface"))
        } finally { scene.close() }
    }
    @Test
    fun firstStageKeepsNotificationActionsAndCompactEntriesDoNotRunAppletActions() {
        val adapter = NotificationsAdapter(host)
        val other = adapter.post(summary = "Keep until clear")
        val actionable = adapter.post(summary = "Review", actions = listOf(ShellNotificationAction("inspect", "Inspect")))
        val actions = mutableListOf<Pair<UInt, String>>()
        host.subscribe { event ->
            if (event is NotificationEvent.ActionInvoked) actions += event.item.id to event.actionKey
        }
        val scene = scene()
        try {
            scene.frame()
            scene.click(assertNotNull(scene.tag("topbar-notifications-button")))
            scene.stage(ShadeStage.Notifications)
            scene.await("interactive notification row") { scene.tag("dnd-toggle") != null }
            assertNull(scene.tag("capture-screen-tile"))
            assertNull(scene.find { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null })
            scene.await("stable visible notifications become read") { host.unreadCount == 0 }
            scene.click(assertNotNull(scene.tag("dnd-toggle")))
            assertTrue(host.doNotDisturb)
            scene.click(assertNotNull(scene.text("Inspect")))
            assertEquals(listOf(actionable to "inspect"), actions)
            assertEquals(listOf(other), host.notifications.map { it.id })
            scene.click(assertNotNull(scene.tag("clear-notifications-button")))
            assertTrue(host.notifications.isEmpty())
            scene.click(assertNotNull(scene.description("Open Screenshot controls")))
            scene.stage(ShadeStage.Controls)
            scene.await("compact entry opens full detail") { scene.tag("capture-screen-button") != null }
            assertEquals(0, captureRequests)
            assertFalse(shell.displayEffects.nightLight)
            assertNull(scene.description("Open Screenshot controls"))
            scene.escape()
            scene.await("detail consumes Escape") { scene.tag("capture-screen-button") == null }
            assertEquals(ShadeStage.Controls, state.requestedStage)
            scene.escape()
            scene.stage(ShadeStage.Notifications)
            scene.await("collapsed controls are gated") { scene.tag("capture-screen-tile") == null }
            assertNull(scene.tag("applet-detail-${ScreenshotApplet.id}"))
            scene.await("collapsed root focus") {
                scene.find { it.config.getOrNull(SemanticsProperties.Focused) == true } != null
            }
            scene.escape()
            scene.stage(ShadeStage.Closed)
        } finally { scene.close() }
    }

    @Test
    fun notificationAndControlStagesKeepSeparateScrollPositions() {
        repeat(12) { NotificationsAdapter(host).post(summary = "Notice $it", body = "Notification body $it") }
        val scene = scene()
        try {
            scene.frame()
            navigation.openNotifications()
            scene.stage(ShadeStage.Notifications)
            scene.await("notification scroller") {
                scene.find { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null } != null
            }
            val point = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Scroll, point, scrollDelta = Offset(0f, 5f), timeMillis = time)
            scene.await("notification wheel scroll") { scene.scrollValue() > 0f }
            scene.frame(300)
            val notificationScroll = scene.scrollValue()
            assertEquals(ShadeStage.Notifications, state.requestedStage)
            assertEquals(420f, assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.height)
            navigation.expandNotificationControls()
            scene.stage(ShadeStage.Controls)
            scene.await("full stage starts at its own offset") { scene.scrollValue() == 0f }
            scene.sendPointerEvent(PointerEventType.Scroll, point, scrollDelta = Offset(0f, 8f), timeMillis = time)
            scene.await("controls wheel scroll") { scene.scrollValue() > 0f }
            scene.frame(300)
            val controlsScroll = scene.scrollValue()
            navigation.collapseNotificationControls()
            scene.stage(ShadeStage.Notifications)
            scene.await("notification scroll restored") { scene.scrollValue() == notificationScroll }
            navigation.expandNotificationControls()
            scene.stage(ShadeStage.Controls)
            scene.await("control scroll restored") { scene.scrollValue() == controlsScroll }
        } finally { scene.close() }
    }

    @Test
    fun directSettingsDoNotReadHistoryAndEscapeReturnsThroughBothShadeStages() {
        NotificationsAdapter(host).post(summary = "Unread in settings")
        val scene = scene()
        try {
            scene.frame()
            navigation.openAppletSettings()
            scene.stage(ShadeStage.Controls)
            scene.await("settings route focused") { scene.text("Applets") != null }
            assertEquals(1, host.unreadCount)
            scene.escape()
            scene.await("settings home") { navigation.settingsBackStack.last() == SettingsRoute.Home }
            assertEquals(ShadeStage.Controls, state.requestedStage)
            scene.escape()
            scene.await("control root") { navigation.settingsBackStack.last() == SettingsRoute.ControlCenter }
            scene.stage(ShadeStage.Controls)
            scene.await("notification area becomes read") { host.unreadCount == 0 }
            scene.escape()
            scene.stage(ShadeStage.Notifications)
            scene.await("notification focus restored") { scene.description("Open Brightness controls") != null }
            scene.escape()
            scene.stage(ShadeStage.Closed)
            navigation.openShortcutSettings()
            scene.stage(ShadeStage.Controls)
            navigation.toggleDrawer(ActiveDrawer.Right)
            scene.stage(ShadeStage.Closed)
            navigation.toggleDrawer(ActiveDrawer.Right)
            scene.stage(ShadeStage.Notifications)
            assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())
        } finally { scene.close() }
    }

    @Test
    fun thirdPartyCompactEntryOpensFullControlsWithoutInventingAToggle() {
        var operations = 0
        val legacy = applet(label = "Legacy", id = "test.shade.legacy") {
            compact { _, modifier -> Text("L", modifier) }
            full { _, modifier ->
                Column(modifier) {
                    Button(onClick = { operations++ }) { Text("Run legacy operation") }
                }
            }
        }
        val scene = scene(AppletHost(listOf(legacy)), notifications = null)
        try {
            scene.frame()
            navigation.openNotifications()
            scene.stage(ShadeStage.Notifications)
            scene.await("legacy compact entry") { scene.description("Open Legacy controls") != null }
            assertNull(scene.text("Run legacy operation"))
            assertNull(scene.tag("dnd-toggle"))
            scene.click(assertNotNull(scene.description("Open Legacy controls")))
            scene.stage(ShadeStage.Controls)
            scene.await("legacy full detail is interactive and brought into view") {
                scene.tag("applet-detail-${legacy.id}") != null && scene.text("Run legacy operation") != null
            }
            assertEquals(0, operations)
            val detail = assertNotNull(scene.tag("applet-detail-${legacy.id}"))
            val button = assertNotNull(detail.find {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Run legacy operation" } == true
            })
            scene.click(button)
            assertEquals(1, operations)
        } finally { scene.close() }
    }

    @Test
    fun smallAndDesktopStagesRemainBoundedAndScrollable() {
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val output = Files.createDirectories(repo.resolve("build/offscreen-smoke/notifications"))
        NotificationsAdapter(host).post(
            summary = "Notification shade",
            body = "A notification remains reachable while quick controls expand above it.",
        )
        for (size in listOf(IntSize(360, 360), IntSize(900, 760))) {
            viewport = size
            navigation.closePanels()
            val scene = scene()
            try {
                scene.frame()
                navigation.openNotifications()
                scene.stage(ShadeStage.Notifications)
                scene.await("first-stage content") { scene.tag("notification-shade-compact-controls") != null }
                for ((stage, name) in listOf(ShadeStage.Notifications to "notifications", ShadeStage.Controls to "controls")) {
                    if (stage == ShadeStage.Controls) navigation.expandNotificationControls()
                    scene.stage(stage)
                    scene.settleVisuals()
                    val bounds = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot
                    assertTrue(bounds.left >= 0f && bounds.right <= size.width)
                    assertTrue(bounds.top >= 44f && bounds.bottom <= size.height)
                    scene.render(time * 1_000_000).use { image ->
                        image.encodeToData()!!.use { data ->
                            Files.write(output.resolve("${size.width}x${size.height}-$name.png"), data.bytes)
                        }
                    }
                    if (stage == ShadeStage.Notifications && size.width == 360) {
                        scene.sendPointerEvent(
                            PointerEventType.Scroll, bounds.center,
                            scrollDelta = Offset(0f, 40f), timeMillis = time,
                        )
                        scene.await("small notification content scrolls") { scene.scrollValue() > 0f }
                        scene.settleVisuals()
                        assertEquals(ShadeStage.Notifications, state.requestedStage)
                        scene.render(time * 1_000_000).use { image ->
                            image.encodeToData()!!.use { data ->
                                Files.write(output.resolve("360x360-notifications-scrolled.png"), data.bytes)
                            }
                        }
                    }
                }
                navigation.openAppletSettings()
                scene.stage(ShadeStage.Controls)
                scene.await("settings content") { scene.description("Brightness enabled") != null }
                scene.settleVisuals()
                scene.render(time * 1_000_000).use { image ->
                    image.encodeToData()!!.use { data ->
                        Files.write(output.resolve("${size.width}x${size.height}-settings.png"), data.bytes)
                    }
                }
            } finally { scene.close() }
        }
    }

    @Test
    fun tinyPositiveHeightKeepsControlsScrollableWithoutOffscreenMinimum() {
        viewport = IntSize(360, 80)
        val scene = scene()
        try {
            scene.frame()
            navigation.expandNotificationControls()
            scene.stage(ShadeStage.Controls)
            scene.await("tiny content scroller") {
                scene.find { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null } != null
            }
            val surface = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot
            assertEquals(16f, surface.height)
            assertTrue(surface.bottom <= viewport.height)
            scene.sendPointerEvent(
                PointerEventType.Scroll, surface.center,
                scrollDelta = Offset(0f, 10f), timeMillis = time,
            )
            scene.await("tiny content can scroll") { scene.scrollValue() > 0f }
            assertEquals(ShadeStage.Controls, state.requestedStage)
            navigation.collapseNotificationControls()
            scene.stage(ShadeStage.Notifications)
            assertTrue(assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.height < surface.height)
        } finally { scene.close() }
    }

    @Test
    fun nativeConsumedPressCannotCatchAnOpeningAnimation() {
        val scene = scene()
        try {
            scene.frame()
            navigation.openNotifications()
            scene.await("opening motion") { state.draggableState.isAnimationRunning }
            consumeNative = true
            scene.frame()
            val point = assertNotNull(scene.tag("topbar-notifications-button")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, point, true)
            assertFalse(state.isDragging, "a native-consumed down must not catch the opening spring")
            scene.pointer(PointerEventType.Move, point + Offset(0f, 600f), true)
            scene.release(point + Offset(0f, 600f))
            scene.stage(ShadeStage.Notifications)
        } finally { scene.close() }
    }

    @Test
    fun realShortcutDispatcherClosesInOneCommandAndReopensAtNotifications() {
        val applets = AppletHost(BuiltInApplets)
        val bindings = ShellKeybinds(
            wm = wm,
            windows = { emptyList() },
            toggleDrawer = navigation::toggleDrawer,
            launcher = navigation::closePanels,
            closeDrawers = navigation::closePanels,
            onCloseSlot = {},
            onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
            toggleInputMethod = {},
            nextInputMethod = {},
            toggleOnScreenKeyboard = {},
            applets = applets,
            settings = SettingsHost(null),
            store = null,
            toggleShortcutSheet = navigation::toggleShortcuts,
        )
        val scene = scene(applets)
        fun mod(key: Key) {
            val action = assertNotNull(bindings.matchActionId(KeyEvent(key, KeyEventType.KeyDown, isMetaPressed = true)))
            assertTrue(bindings.dispatchMatched(action, shell))
            scene.frame()
            assertNull(bindings.matchActionId(KeyEvent(key, KeyEventType.KeyUp, isMetaPressed = true)))
            scene.frame()
        }
        try {
            scene.frame()
            mod(Key.C)
            scene.stage(ShadeStage.Notifications)
            navigation.openAppletSettings()
            scene.stage(ShadeStage.Controls)
            mod(Key.C)
            scene.stage(ShadeStage.Closed)
            mod(Key.C)
            scene.stage(ShadeStage.Notifications)
            assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())
            navigation.expandNotificationControls()
            scene.stage(ShadeStage.Controls)
            mod(Key.Escape)
            scene.stage(ShadeStage.Closed)
            mod(Key.C)
            scene.stage(ShadeStage.Notifications)
            mod(Key.Slash)
            scene.stage(ShadeStage.Closed)
            assertTrue(navigation.shortcutSheetOpen)
        } finally { scene.close() }
    }

    @Test
    fun headerDragAndResizeKeepTheSharedPointerTransaction() {
        val scene = scene()
        try {
            scene.frame()
            navigation.openNotifications()
            scene.stage(ShadeStage.Notifications)
            scene.settleVisuals()
            val header = assertNotNull(scene.text("Notifications")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, header, true)
            scene.pointer(PointerEventType.Move, header + Offset(0f, 100f), true)
            assertTrue(state.isDragging)
            viewport = IntSize(360, 360)
            scene.frame()
            assertTrue(state.isDragging, "resize must restart anchors, not detach the held handle")
            scene.pointer(PointerEventType.Move, header + Offset(0f, 250f), true)
            val bounds = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot
            assertTrue(bounds.right <= 360f && bounds.bottom <= 360f)
            scene.release(header + Offset(0f, 250f))
            scene.stage(ShadeStage.Controls)
            navigation.collapseNotificationControls()
            scene.await("collapsing motion") { state.draggableState.isAnimationRunning }
            navigation.expandNotificationControls()
            viewport = IntSize(900, 760)
            scene.stage(ShadeStage.Controls)
            assertEquals(696f, assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.height)
        } finally { scene.close() }
    }

    @Test
    fun consumedMidGestureRollsBackAndClosedShadeLeavesDesktopClickable() {
        val scene = scene()
        try {
            scene.frame()
            navigation.openNotifications()
            scene.stage(ShadeStage.Notifications)
            scene.settleVisuals()
            val point = assertNotNull(scene.tag("notification-shade-grip")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, point, true)
            scene.pointer(PointerEventType.Move, point + Offset(0f, 100f), true)
            assertTrue(state.isDragging)
            consumeNative = true
            scene.frame()
            scene.pointer(PointerEventType.Move, point + Offset(0f, 180f), true)
            scene.release(point + Offset(0f, 180f))
            scene.stage(ShadeStage.Notifications)
            assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
            consumeNative = false
            scene.frame()
            scene.click(assertNotNull(scene.tag("topbar-applet-${BrightnessApplet.id}")))
            scene.stage(ShadeStage.Closed)
            assertEquals(BrightnessApplet, navigation.selectedTopbarApplet, "the scrim must leave topbar switching available")
            navigation.closePanels()
            scene.settleVisuals()
            scene.pointer(PointerEventType.Press, Offset(700f, 300f), true)
            scene.pointer(PointerEventType.Release, Offset(700f, 300f), false)
            assertEquals(1, desktopClicks)
            assertNull(scene.tag("notification-shade-surface"))
        } finally { scene.close() }
    }

    @Test
    fun settingsReentryDoesNotRestoreControlsScrollIntoTheNotificationStage() {
        repeat(8) { NotificationsAdapter(host).post(summary = "Notice $it", body = "History $it") }
        val scene = scene()
        try {
            scene.frame()
            navigation.openNotifications()
            scene.stage(ShadeStage.Notifications)
            scene.settleVisuals()
            assertEquals(0f, scene.scrollValue())
            navigation.expandNotificationControls()
            scene.stage(ShadeStage.Controls)
            scene.settleVisuals()
            val center = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Scroll, center, scrollDelta = Offset(0f, 8f), timeMillis = time)
            scene.await("full controls scroll") { scene.scrollValue() > 0f }
            scene.settleVisuals()
            navigation.openAppletSettings()
            scene.stage(ShadeStage.Controls)
            scene.settleVisuals()
            navigation.closePanels()
            scene.stage(ShadeStage.Closed)
            navigation.openNotifications()
            scene.stage(ShadeStage.Notifications)
            scene.settleVisuals()
            assertEquals(0f, scene.scrollValue(), "recreated root must restore the Notifications offset, not the last full viewport")
            val compact = assertNotNull(scene.description("Open Screenshot controls")).boundsInRoot
            val surface = assertNotNull(scene.tag("notification-shade-surface")).boundsInRoot
            assertTrue(compact.top >= surface.top && compact.bottom <= surface.bottom)
        } finally { scene.close() }
    }

}

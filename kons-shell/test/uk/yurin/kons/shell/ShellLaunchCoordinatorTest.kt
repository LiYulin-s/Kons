package uk.yurin.kons.shell

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.launcher.LaunchReplacement
import uk.yurin.kons.shell.launcher.ShellLaunchCoordinator
import uk.yurin.kons.shell.launcher.ShellLaunchPhase
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.workspace.ShellFocusController
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId

class ShellLaunchCoordinatorTest {
    private lateinit var scope: CoroutineScope

    @BeforeEach
    fun setUp() {
        SceneDispatcher.reset()
        scope = CoroutineScope(SceneDispatcher + Job())
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        SceneDispatcher.reset()
    }

    private fun app(id: String = "org.kde.konsole.desktop", name: String = "Konsole") = DesktopApp(
        id = id,
        name = name,
        genericName = "Terminal",
        comment = null,
        icon = "utilities-terminal",
        exec = "konsole",
        workingDirectory = null,
        terminal = false,
        keywords = emptyList(),
        categories = emptyList(),
        source = Path.of("/usr/share/applications/$id"),
    )

    private class FocusWindow(override val id: WindowId) : WindowHandle {
        override val title = "Window ${id.value}"
        override val appId: String? = null
        override val decoration = DecorationMode.None
        override var isFocused = false
        override var isMapped = true
        override var isAlive = true
        override val minSize = IntSize.Zero
        override val maxSize = IntSize.Zero
        override val contentGeometry = IntRect(0, 0, 640, 480)
        override val surfaces: List<WindowSurface> = emptyList()
        var focusRequests = 0
        var closeRequests = 0
        val slot = windowSlot(this)

        override fun requestFocus(): Boolean {
            if (!isAlive || !isMapped) return false
            isFocused = true
            focusRequests++
            return true
        }

        override fun requestClose(): Boolean {
            if (!isAlive) return false
            closeRequests++
            return true
        }
    }

    private fun commitFocus(wm: WindowManagerState, windows: List<WindowSlot>): SlotId? {
        val available = wm.activeSlots()
        val exclusive = wm.fullscreenSlot?.takeIf { it in available } ?: wm.maximizedSlot?.takeIf { it in available }
        val placed = if (exclusive == null) available else listOf(exclusive)
        val id = wm.consumeSlotFocusRequest(placed) ?: return null
        val content = wm.entry(id)?.content
        if (content is WorkspaceContent.Window) windows.first { it.id == content.windowId }.requestFocus()
        return id
    }

    @Test
    fun toggleAndNativeReplacementKeepTheSameSlotAndDoNotAllocateDuplicateAssignments() {
        val wm = WindowManagerState(2)
        val existing = WindowId(1)
        val launched = WindowId(7)
        wm.sync(listOf(existing))
        val existingSlot = assertNotNull(wm.slotId(existing))
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        assertTrue(coordinator.onWindows(listOf(existing)).isEmpty())

        val launcher = assertNotNull(coordinator.toggle())
        assertEquals(launcher, wm.activeLauncher())
        assertEquals(ShellLaunchPhase.Browsing, coordinator.states[launcher])
        coordinator.start(launcher, app())
        assertIs<ShellLaunchPhase.Launching>(coordinator.states[launcher])
        val replacements = coordinator.onWindows(listOf(existing, launched))
        wm.sync(listOf(existing, launched))
        assertEquals(listOf(LaunchReplacement(launcher, launched)), replacements)
        assertEquals(listOf(existingSlot, launcher), wm.activeSlots())
        assertEquals(launcher, wm.slotId(launched))
        assertEquals(WorkspaceContent.Window(launched), wm.entry(launcher)?.content)
        assertTrue(coordinator.states.isEmpty())
        assertTrue(coordinator.onWindows(listOf(existing, launched)).isEmpty())

        val next = assertNotNull(coordinator.toggle())
        assertNotEquals(launcher, next)
        assertNull(coordinator.toggle())
        assertNull(wm.activeLauncher())
        assertTrue(coordinator.states.isEmpty())
        assertEquals(launcher, wm.slotId(launched))
    }

    @Test
    fun startOnlyRunsOnceAndDismissedRequestsCannotResurrectTheirContent() {
        val wm = WindowManagerState(1)
        val gate = CompletableDeferred<Result<Unit>>()
        var launches = 0
        var cancelled = false
        val coordinator = ShellLaunchCoordinator(wm, scope, {
            launches++
            try {
                gate.await()
            } finally {
                cancelled = true
            }
        })
        val id = assertNotNull(coordinator.toggle())
        val selected = app("first.desktop", "First")
        coordinator.start(id, selected)
        coordinator.start(id, app("second.desktop", "Second"))
        SceneDispatcher.advanceTo(10)
        assertEquals(1, launches)
        assertEquals(selected, assertIs<ShellLaunchPhase.Launching>(coordinator.states[id]).app)
        coordinator.dismiss(id)
        gate.complete(Result.failure(IllegalStateException("late failure")))
        SceneDispatcher.advanceTo(20)
        assertTrue(cancelled)
        assertTrue(coordinator.states.isEmpty())
        assertNull(wm.entry(id))
        assertNull(wm.activeLauncher())
        SceneDispatcher.advanceTo(20_000)
        assertTrue(coordinator.states.isEmpty())
    }

    @Test
    fun timeoutStartsImmediatelyAndLateWindowsNeverConsumeTheFailedSlot() {
        val wm = WindowManagerState(1)
        val gate = CompletableDeferred<Result<Unit>>()
        var cancelled = false
        val coordinator = ShellLaunchCoordinator(wm, scope, {
            try {
                gate.await()
            } finally {
                cancelled = true
            }
        })
        val focus = ShellFocusController(wm, coordinator)
        val id = assertNotNull(focus.toggleLauncher(emptyList()))
        assertEquals(id, commitFocus(wm, emptyList()))
        coordinator.start(id, app())
        SceneDispatcher.advanceTo(14_999)
        assertIs<ShellLaunchPhase.Launching>(coordinator.states[id])
        SceneDispatcher.advanceTo(15_000)
        val failure = assertIs<ShellLaunchPhase.Failed>(coordinator.states[id])
        assertTrue(failure.message.isNotBlank())
        assertTrue(cancelled)
        wm.setFullscreen(id, true)
        gate.complete(Result.failure(IllegalStateException("too late")))
        SceneDispatcher.advanceTo(15_100)
        assertEquals(failure, coordinator.states[id])

        val late = FocusWindow(WindowId(10))
        assertTrue(focus.onWindowsChanged(listOf(late.slot)).isEmpty())
        assertEquals(WorkspaceContent.Launcher, wm.entry(id)?.content)
        assertEquals(listOf(id, assertNotNull(wm.slotId(late.id))), wm.activeSlots())
        assertEquals(id, wm.fullscreenSlot)
        assertEquals(id, wm.focusedSlot)
        assertNull(wm.slotFocusRequest)
        assertEquals(0, late.focusRequests)
    }

    @Test
    fun launchErrorsRemainVisibleAndFailedSlotsDoNotRestartOrCaptureALateMap() {
        val wm = WindowManagerState(1)
        var launches = 0
        val coordinator = ShellLaunchCoordinator(wm, scope, {
            launches++
            throw IllegalStateException("process refused to start")
        })
        val id = assertNotNull(coordinator.toggle())
        coordinator.start(id, app())
        SceneDispatcher.advanceTo(1)
        val failed = assertIs<ShellLaunchPhase.Failed>(coordinator.states[id])
        assertTrue(failed.message.contains("process refused to start"))
        coordinator.start(id, app("retry.desktop"))
        SceneDispatcher.advanceTo(2)
        assertEquals(1, launches)
        val late = WindowId(8)
        assertTrue(coordinator.onWindows(listOf(late)).isEmpty())
        wm.sync(listOf(late))
        assertEquals(failed, coordinator.states[id])
        assertEquals(WorkspaceContent.Launcher, wm.entry(id)?.content)
        assertNotEquals(id, wm.slotId(late))
        coordinator.dismiss(id)
        assertNull(wm.entry(id))
    }

    @Test
    fun blankLaunchErrorsStillProduceAnActionableFailure() {
        val wm = WindowManagerState(1)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.failure(IllegalStateException("  ")) })
        val id = assertNotNull(coordinator.toggle())
        coordinator.start(id, app())
        SceneDispatcher.advanceTo(1)
        assertTrue(assertIs<ShellLaunchPhase.Failed>(coordinator.states[id]).message.isNotBlank())
    }

    @Test
    fun mapBeforeProcessReturnIgnoresLateFailureAndStaleLauncherCallbacks() {
        val wm = WindowManagerState(1)
        val gate = CompletableDeferred<Result<Unit>>()
        val coordinator = ShellLaunchCoordinator(wm, scope, { gate.await() })
        val id = assertNotNull(coordinator.toggle())
        coordinator.start(id, app())
        SceneDispatcher.advanceTo(100)
        val window = WindowId(11)
        assertEquals(listOf(LaunchReplacement(id, window)), coordinator.onWindows(listOf(window)))
        wm.sync(listOf(window))
        wm.focusSlot(id)
        wm.setFullscreen(id, true)
        val request = wm.slotFocusRequest
        gate.complete(Result.failure(IllegalStateException("ignored")))
        coordinator.dismiss(id)
        coordinator.start(id, app("stale.desktop"))
        SceneDispatcher.advanceTo(20_000)
        assertTrue(coordinator.states.isEmpty())
        assertEquals(listOf(id), wm.activeSlots())
        assertEquals(WorkspaceContent.Window(window), wm.entry(id)?.content)
        assertEquals(id, wm.fullscreenSlot)
        assertEquals(request, wm.slotFocusRequest)
    }

    @Test
    fun fifoUsesStartOrderAcrossWorkspacesAndRemapsNeverConsumePendingLaunches() {
        val wm = WindowManagerState(3)
        val existing = WindowId(1)
        wm.sync(listOf(existing))
        val existingSlot = assertNotNull(wm.slotId(existing))
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        coordinator.onWindows(listOf(existing))
        val firstCreated = assertNotNull(coordinator.toggle())
        wm.activate(WorkspaceId(2))
        val firstStarted = assertNotNull(coordinator.toggle())
        coordinator.start(firstStarted, app("ws2.desktop"))
        coordinator.start(firstCreated, app("ws1.desktop"))
        wm.activate(WorkspaceId(3))
        val removed = assertNotNull(coordinator.toggle())
        coordinator.start(removed, app("ws3.desktop"))
        assertTrue(wm.removeWorkspace(WorkspaceId(3)))
        coordinator.reconcileSlots()
        assertFalse(removed in coordinator.states)
        assertTrue(coordinator.onWindows(emptyList()).isEmpty())
        wm.sync(emptyList())
        assertTrue(coordinator.onWindows(listOf(existing)).isEmpty())
        wm.sync(listOf(existing))
        assertEquals(existingSlot, wm.slotId(existing))
        assertIs<ShellLaunchPhase.Launching>(coordinator.states[firstCreated])
        assertIs<ShellLaunchPhase.Launching>(coordinator.states[firstStarted])

        wm.activate(WorkspaceId(2))
        val a = WindowId(20)
        val b = WindowId(21)
        assertEquals(
            listOf(LaunchReplacement(firstStarted, a), LaunchReplacement(firstCreated, b)),
            coordinator.onWindows(listOf(existing, a, b)),
        )
        wm.sync(listOf(existing, a, b))
        assertEquals(WorkspaceId(2), wm.workspaceOf(firstStarted))
        assertEquals(WorkspaceId(1), wm.workspaceOf(firstCreated))
        assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
        assertEquals(firstStarted, wm.slotId(a))
        assertEquals(firstCreated, wm.slotId(b))
    }

    @Test
    fun deletingAWorkspaceCancelsItsLauncherAndNoLateProcessResultCanRestoreIt() {
        val wm = WindowManagerState(2)
        wm.activate(WorkspaceId(2))
        val gate = CompletableDeferred<Result<Unit>>()
        var cancelled = false
        val coordinator = ShellLaunchCoordinator(wm, scope, {
            try {
                gate.await()
            } finally {
                cancelled = true
            }
        })
        val id = assertNotNull(coordinator.toggle())
        coordinator.start(id, app())
        SceneDispatcher.advanceTo(10)
        wm.setMaximized(id, true)
        assertTrue(wm.removeWorkspace(WorkspaceId(2)))
        coordinator.reconcileSlots()
        gate.complete(Result.failure(IllegalStateException("late failure")))
        SceneDispatcher.advanceTo(20_000)
        assertTrue(cancelled)
        assertNull(wm.entry(id))
        assertNull(wm.maximizedSlot)
        assertTrue(coordinator.states.isEmpty())
    }

    @Test
    fun browsingLaunchingAndFailedPhasesAllKeepPublicModes() {
        for (fail in listOf(false, true)) {
            for (fullscreen in listOf(false, true)) {
                val wm = WindowManagerState(1)
                val gate = CompletableDeferred<Result<Unit>>()
                val coordinator = ShellLaunchCoordinator(wm, scope, { gate.await() })
                val id = assertNotNull(coordinator.toggle())
                wm.selectLayout(LayoutKind.Grid)
                wm.updateViewport(DpSize(1000.dp, 600.dp))
                wm.focusSlot(id)
                val request = wm.slotFocusRequest
                if (fullscreen) wm.setFullscreen(id, true) else wm.setMaximized(id, true)
                assertEquals(id, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                coordinator.start(id, app())
                assertIs<ShellLaunchPhase.Launching>(coordinator.states[id])
                assertEquals(id, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                assertEquals(request, wm.slotFocusRequest)
                if (fail) {
                    gate.complete(Result.failure(IllegalStateException("failure")))
                    SceneDispatcher.advanceTo(1)
                    assertIs<ShellLaunchPhase.Failed>(coordinator.states[id])
                    assertEquals(id, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                } else {
                    val mapped = WindowId(50)
                    assertEquals(listOf(LaunchReplacement(id, mapped)), coordinator.onWindows(listOf(mapped)))
                    wm.sync(listOf(mapped))
                    assertEquals(id, wm.slotId(mapped))
                    assertEquals(id, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                }
                if (fullscreen) wm.setFullscreen(id, false) else wm.setMaximized(id, false)
                assertEquals(request, wm.slotFocusRequest)
            }
        }
    }

    @Test
    fun foregroundReplacementWaitsForPlacementAndPreservesThePendingSerial() {
        val wm = WindowManagerState(1)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val launcher = assertNotNull(focus.toggleLauncher(emptyList()))
        val request = assertNotNull(wm.slotFocusRequest)
        coordinator.start(launcher, app())
        val mapped = FocusWindow(WindowId(40))
        assertEquals(listOf(LaunchReplacement(launcher, mapped.id)), focus.onWindowsChanged(listOf(mapped.slot)))
        assertEquals(request, wm.slotFocusRequest)
        assertEquals(launcher, wm.focusedSlot)
        assertEquals(0, mapped.focusRequests)
        assertNull(wm.consumeSlotFocusRequest(emptyList()))
        assertEquals(launcher, commitFocus(wm, listOf(mapped.slot)))
        assertEquals(1, mapped.focusRequests)
        assertNull(wm.slotFocusRequest)
    }

    @Test
    fun backgroundReplacementCannotActivateAWorkspaceOrStealAnotherSlotsFocus() {
        val wm = WindowManagerState(2)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val launcher = assertNotNull(focus.toggleLauncher(emptyList()))
        commitFocus(wm, emptyList())
        coordinator.start(launcher, app())
        wm.activate(WorkspaceId(2))
        focus.onWorkspaceChanged(wm.activeWorkspaceId, emptyList())
        val foreground = assertNotNull(wm.addApplet(BrightnessApplet))
        wm.focusSlot(foreground, requestFocus = false)
        val mapped = FocusWindow(WindowId(41))
        focus.onWindowsChanged(listOf(mapped.slot))
        assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
        assertEquals(foreground, wm.focusedSlot)
        assertNull(wm.slotFocusRequest)
        assertEquals(0, mapped.focusRequests)
        assertEquals(WorkspaceId(1), wm.workspaceOf(launcher))
        focus.dismissLauncher(launcher, listOf(mapped.slot))
        assertEquals(WorkspaceContent.Window(mapped.id), wm.entry(launcher)?.content)
    }

    @Test
    fun replacementAlsoRespectsAnotherSlotsFocusWithinTheSameWorkspace() {
        val wm = WindowManagerState(1)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(focus.toggleLauncher(emptyList()))
        coordinator.start(launcher, app())
        wm.focusSlot(applet, requestFocus = false)
        assertNull(wm.slotFocusRequest)
        val mapped = FocusWindow(WindowId(42))
        focus.onWindowsChanged(listOf(mapped.slot))
        assertEquals(applet, wm.focusedSlot)
        assertNull(wm.slotFocusRequest)
        assertEquals(0, mapped.focusRequests)
    }

    @Test
    fun overlayReturnOwnerIsTheSameSlotEvenWhenItsLauncherBecomesAWindow() {
        val wm = WindowManagerState(1)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val id = assertNotNull(focus.toggleLauncher(emptyList()))
        commitFocus(wm, emptyList())
        coordinator.start(id, app())
        wm.setFullscreen(id, true)
        focus.onOverlayStateChanged(true, emptyList())
        assertNull(wm.slotFocusRequest)
        assertEquals(id, wm.focusedSlot)
        val mapped = FocusWindow(WindowId(43))
        focus.onWindowsChanged(listOf(mapped.slot))
        assertEquals(id, wm.fullscreenSlot)
        assertNull(wm.slotFocusRequest)
        assertEquals(0, mapped.focusRequests)
        focus.onOverlayStateChanged(false, listOf(mapped.slot))
        assertEquals(id, wm.slotFocusRequest?.slotId)
        assertEquals(0, mapped.focusRequests)
        assertEquals(id, commitFocus(wm, listOf(mapped.slot)))
        assertEquals(1, mapped.focusRequests)
    }

    @Test
    fun overlayRestoresAppletOwnersWithoutFallingBackToAnOldNativeFocus() {
        val wm = WindowManagerState(1)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val native = FocusWindow(WindowId(44))
        native.isFocused = true
        focus.onWindowsChanged(listOf(native.slot))
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        wm.focusSlot(applet, requestFocus = false)
        focus.onOverlayStateChanged(true, listOf(native.slot))
        assertNull(wm.slotFocusRequest)
        assertEquals(applet, wm.focusedSlot)
        focus.onOverlayStateChanged(false, listOf(native.slot))
        assertEquals(applet, wm.slotFocusRequest?.slotId)
        assertEquals(applet, commitFocus(wm, listOf(native.slot)))
        assertEquals(0, native.focusRequests)
    }

    @Test
    fun dismissReturnsToThePreviousSlotButNeverOverridesAnExistingValidOwner() {
        val wm = WindowManagerState(1)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val first = assertNotNull(wm.addApplet(BrightnessApplet))
        val second = assertNotNull(wm.addApplet(BrightnessApplet))
        wm.focusSlot(first, requestFocus = false)
        val launcher = assertNotNull(focus.toggleLauncher(emptyList()))
        commitFocus(wm, emptyList())
        focus.dismissLauncher(launcher, emptyList())
        assertEquals(first, wm.slotFocusRequest?.slotId)
        commitFocus(wm, emptyList())
        val next = assertNotNull(focus.toggleLauncher(emptyList()))
        wm.focusSlot(second, requestFocus = false)
        focus.dismissLauncher(next, emptyList())
        assertEquals(second, wm.focusedSlot)
        assertNull(wm.slotFocusRequest)

        val fallbackLauncher = assertNotNull(focus.toggleLauncher(emptyList()))
        assertTrue(wm.removeSlot(second))
        focus.dismissLauncher(fallbackLauncher, emptyList())
        assertEquals(first, wm.slotFocusRequest?.slotId)
    }

    @Test
    fun workspaceSwitchKeepsExplicitActivationOtherwisePrefersItsLauncher() {
        val wm = WindowManagerState(2)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val first = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(focus.toggleLauncher(emptyList()))
        wm.activate(WorkspaceId(2))
        focus.onWorkspaceChanged(wm.activeWorkspaceId, emptyList())
        val second = assertNotNull(wm.addApplet(BrightnessApplet))
        assertTrue(wm.requestActivateSlot(first))
        val explicitRequest = wm.slotFocusRequest
        focus.onWorkspaceChanged(wm.activeWorkspaceId, emptyList())
        assertEquals(explicitRequest, wm.slotFocusRequest)
        assertEquals(first, wm.slotFocusRequest?.slotId)
        wm.activate(WorkspaceId(2))
        focus.onWorkspaceChanged(wm.activeWorkspaceId, emptyList())
        assertEquals(second, wm.slotFocusRequest?.slotId)
        wm.activate(WorkspaceId(1))
        focus.onWorkspaceChanged(wm.activeWorkspaceId, emptyList())
        assertEquals(launcher, wm.slotFocusRequest?.slotId)
    }

    @Test
    fun togglingFromAnOverlayClosesItAndRequestsOnlyTheNewLauncher() {
        val wm = WindowManagerState(1)
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val focus = ShellFocusController(wm, coordinator)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        wm.focusSlot(applet, requestFocus = false)
        focus.onOverlayStateChanged(true, emptyList())
        var closed = false
        val launcher = assertNotNull(focus.toggleLauncher(emptyList(), onCloseOverlays = { closed = true }))
        assertTrue(closed)
        assertEquals(launcher, wm.slotFocusRequest?.slotId)
        focus.onOverlayStateChanged(false, emptyList())
        assertEquals(launcher, wm.slotFocusRequest?.slotId)
        focus.dismissLauncher(launcher, emptyList())
        assertEquals(applet, wm.slotFocusRequest?.slotId)
    }
}

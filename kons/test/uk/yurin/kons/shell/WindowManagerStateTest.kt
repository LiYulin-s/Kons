package uk.yurin.kons.shell

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import uk.yurin.kons.window.WindowId

class WindowManagerStateTest {
    private val area = DpSize(1000.dp, 600.dp)
    private val first = WindowId(1)
    private val second = WindowId(2)
    private val third = WindowId(3)

    @Test
    fun newWindowsJoinTheActiveWorkspace() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second))
        assertEquals(listOf(first, second), wm.activeWindows())
        assertEquals(WorkspaceId(1), wm.workspaceOf(second))
        wm.activate(WorkspaceId(2))
        assertEquals(emptyList(), wm.activeWindows())
        wm.activate(WorkspaceId(1))
        assertEquals(listOf(first, second), wm.activeWindows())
    }

    @Test
    fun syncRetainsWorkspaceAssignmentsAndLayoutForAbsentWindows() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.moveToWorkspace(second, WorkspaceId(2))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Bsp)
        wm.toggleBspAxis()
        wm.setMaximized(second, true)
        wm.sync(emptyList())
        assertEquals(emptyList(), wm.activeWindows())
        assertNull(wm.maximizedWindow)
        assertEquals(WorkspaceId(2), wm.workspaceOf(second))
        assertEquals(Layout.Bsp(SplitAxis.Horizontal), wm.workspaces.first { it.id == WorkspaceId(2) }.layout)

        wm.sync(listOf(second))
        wm.activate(WorkspaceId(2))
        assertEquals(listOf(second), wm.activeWindows())
        assertEquals(Layout.Bsp(SplitAxis.Horizontal), wm.layout)
    }

    @Test
    fun moveToWorkspaceRemovesAndAppendsWithoutChangingLayouts() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second, third))
        wm.setMainRatio(0.7f)
        wm.moveToWorkspace(first, WorkspaceId(3))
        assertEquals(WorkspaceId(3), wm.workspaceOf(first))
        assertEquals(listOf(second, third), wm.activeWindows())
        assertEquals(Layout.MainSub(0.7f), wm.layout)
        assertEquals(Layout.MainSub(), wm.workspaces.first { it.id == WorkspaceId(3) }.layout)
        wm.moveToWorkspace(third, WorkspaceId(3))
        wm.activate(WorkspaceId(3))
        assertEquals(listOf(first, third), wm.activeWindows())
    }

    @Test
    fun removeWorkspaceMovesWindowsAndNeverRemovesTheLastOne() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first))
        wm.moveToWorkspace(first, WorkspaceId(2))
        assertTrue(wm.removeWorkspace(WorkspaceId(2)))
        assertEquals(WorkspaceId(1), wm.activeWorkspaceId)
        assertEquals(listOf(first), wm.activeWindows())
        assertEquals(1, wm.workspaces.size)

        val single = WindowManagerState(initialWorkspaceCount = 1)
        assertFalse(single.removeWorkspace(WorkspaceId(1)))
    }

    @Test
    fun addWorkspaceStopsAtSix() {
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        repeat(5) { assertTrue(wm.addWorkspace()) }
        assertEquals(6, wm.workspaces.size)
        assertFalse(wm.addWorkspace())
        assertEquals(
            listOf("Workspace 1", "Workspace 2", "Workspace 3", "Workspace 4", "Workspace 5", "Workspace 6"),
            wm.workspaces.map { it.name },
        )
    }

    @Test
    fun moveInOrderSwapsNeighbours() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second, third))
        assertTrue(wm.moveInOrder(first, 1))
        assertEquals(listOf(second, first, third), wm.activeWindows())
        assertTrue(wm.moveInOrder(first, -1))
        assertEquals(listOf(first, second, third), wm.activeWindows())
        assertFalse(wm.moveInOrder(first, -1))
        assertFalse(wm.moveInOrder(third, 1))
    }

    @Test
    fun minimizeAndRestoreRoundTrip() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second))
        wm.minimize(second)
        assertEquals(listOf(first), wm.activeWindows())
        assertEquals(setOf(second), wm.minimized)
        wm.restore(second)
        assertEquals(listOf(first, second), wm.activeWindows())
        assertEquals(emptySet(), wm.minimized)
    }

    @Test
    fun maximizingAndFullscreenAreMutuallyExclusiveAcrossWindows() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second))
        wm.setMaximized(first, true)
        assertEquals(first, wm.maximizedWindow)
        wm.setFullscreen(first, true)
        assertEquals(first, wm.fullscreenWindow)
        assertNull(wm.maximizedWindow)
        wm.setFullscreen(first, false)
        assertNull(wm.fullscreenWindow)
        wm.setMaximized(first, true)
        wm.setFullscreen(second, true)
        assertEquals(second, wm.fullscreenWindow)
        assertNull(wm.maximizedWindow)
        wm.setMaximized(first, true)
        assertEquals(first, wm.maximizedWindow)
        assertNull(wm.fullscreenWindow)
        wm.minimize(first)
        assertNull(wm.maximizedWindow)
        assertNull(wm.fullscreenWindow)
    }

    @Test
    fun onWindowFocusedRaisesInFloat() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second, third))
        wm.selectLayout(LayoutKind.Float)
        wm.onWindowFocused(first)
        assertEquals(listOf(second, third, first), wm.activeWindows())
    }

    @Test
    fun niriScrollsOnlyAsFarAsNeededAndNeverPastTheEnd() {
        val fourth = WindowId(4)
        val wm = WindowManagerState()
        wm.updateViewport(DpSize(1000.dp, 600.dp)) // two 0.5 columns per screen
        wm.sync(listOf(first, second, third, fourth))
        wm.selectLayout(LayoutKind.Niri)
        fun firstVisible() = (wm.layout as Layout.Niri).firstVisible

        wm.onWindowFocused(first)
        wm.onWindowFocused(second) // already fully visible: the strip stays put
        assertEquals(0, firstVisible())
        wm.onWindowFocused(third) // one column past the right edge: minimal scroll
        assertEquals(1, firstVisible())
        wm.onWindowFocused(first) // left of the view: it becomes the first column
        assertEquals(0, firstVisible())
        wm.onWindowFocused(fourth)
        assertEquals(2, firstVisible())
        wm.scrollNiri(5) // the last page stays full of columns
        assertEquals(2, firstVisible())
        wm.scrollNiri(-5)
        assertEquals(0, firstVisible())

        wm.setNiriFirstVisible(2)
        wm.setNiriColumnWidth(0.9f) // one column per screen: index 3 becomes reachable
        assertEquals(0.8f, (wm.layout as Layout.Niri).columnWidthFraction)
        wm.setNiriFirstVisible(3)
        assertEquals(3, firstVisible())
        wm.setNiriColumnWidth(0.5f) // two per screen again: re-clamped to the last page
        assertEquals(2, firstVisible())
    }

    @Test
    fun niriOpensNewWindowsRightOfTheFocusedColumn() {
        val fourth = WindowId(4)
        val wm = WindowManagerState()
        wm.sync(listOf(first, second, third))
        wm.selectLayout(LayoutKind.Niri)
        wm.onWindowFocused(first)
        wm.sync(listOf(first, second, third, fourth))
        assertEquals(listOf(first, fourth, second, third), wm.activeWindows())

        // Other layouts keep appending at the end.
        val five = WindowId(5)
        wm.selectLayout(LayoutKind.Grid)
        wm.sync(listOf(first, second, third, fourth, five))
        assertEquals(five, wm.activeWindows().last())
    }

    @Test
    fun floatRectsFollowTheShellPositions() {
        val wm = WindowManagerState()
        wm.sync(listOf(first))
        wm.selectLayout(LayoutKind.Float)
        assertEquals(defaultFloatRect(0, area), wm.floatRect(first, 0, area))
        wm.dragFloat(first, 40.dp, 24.dp, area)
        assertEquals(defaultFloatRect(0, area).translate(40.dp, 24.dp), wm.floatRect(first, 0, area))
        wm.dragFloat(first, (-1000).dp, (-1000).dp, area)
        val clamped = wm.floatRect(first, 0, area)
        assertEquals(0f, clamped.left.value, 0.01f)
        assertEquals(0f, clamped.top.value, 0.01f)
        wm.resetFloat()
        assertEquals(defaultFloatRect(0, area), wm.floatRect(first, 0, area))
    }

    @Test
    fun layoutParametersAreEditedThroughTheModel() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second, third))
        wm.setMainRatio(0.9f)
        assertEquals(0.75f, (wm.layout as Layout.MainSub).mainRatio)
        wm.selectLayout(LayoutKind.MainSub)
        assertEquals(0.75f, (wm.layout as Layout.MainSub).mainRatio)
        wm.toggleMainOrientation()
        assertFalse((wm.layout as Layout.MainSub).horizontal)
        wm.selectLayout(LayoutKind.Bsp)
        wm.toggleBspAxis()
        assertEquals(SplitAxis.Horizontal, (wm.layout as Layout.Bsp).splitFirst)
        wm.selectLayout(LayoutKind.Grid)
        assertEquals(LayoutKind.Grid, wm.layout.kind)
    }

    @Test
    fun workspacesOwnIndependentLayouts() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.setMainRatio(0.7f)
        wm.toggleMainOrientation()
        assertEquals(Layout.MainSub(0.7f, horizontal = false), wm.layout)

        wm.activate(WorkspaceId(2))
        assertEquals(Layout.MainSub(), wm.layout)
        wm.selectLayout(LayoutKind.Niri)
        wm.setNiriColumnWidth(0.65f)
        assertEquals(Layout.Niri(0.65f), wm.layout)

        wm.activate(WorkspaceId(1))
        assertEquals(Layout.MainSub(0.7f, horizontal = false), wm.layout)
        wm.activate(WorkspaceId(2))
        assertEquals(Layout.Niri(0.65f), wm.layout)
    }

    @Test
    fun movingWindowPreservesTargetWorkspaceLayout() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.setMainRatio(0.7f)
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Niri)
        wm.setNiriColumnWidth(0.65f)
        wm.activate(WorkspaceId(1))
        wm.moveToWorkspace(first, WorkspaceId(2))
        assertEquals(WorkspaceId(2), wm.workspaceOf(first))
        assertEquals(Layout.Niri(0.65f), wm.workspaces.first { it.id == WorkspaceId(2) }.layout)
        assertEquals(Layout.MainSub(0.7f), wm.layout)
    }

    @Test
    fun addedWorkspaceStartsWithIndependentDefaults() {
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        wm.selectLayout(LayoutKind.Niri)
        wm.setNiriColumnWidth(0.6f)
        assertTrue(wm.addWorkspace())
        val created = wm.workspaces.last()
        assertEquals(Layout.MainSub(), created.layout)
        assertTrue(created.floatRects.isEmpty())

        wm.activate(created.id)
        assertEquals(Layout.MainSub(), wm.layout)
        wm.selectLayout(LayoutKind.Grid)
        wm.activate(WorkspaceId(1))
        assertEquals(Layout.Niri(0.6f), wm.layout)
        wm.activate(created.id)
        assertEquals(Layout.Grid, wm.layout)
    }

    @Test
    fun removingWorkspacePreservesReceiverLayout() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.selectLayout(LayoutKind.Grid)
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Niri)
        wm.setNiriColumnWidth(0.6f)
        wm.sync(listOf(first))
        assertTrue(wm.removeWorkspace(WorkspaceId(2)))
        assertEquals(1, wm.workspaces.size)
        assertEquals(WorkspaceId(1), wm.activeWorkspaceId)
        assertEquals(Layout.Grid, wm.layout)
        assertEquals(listOf(first), wm.activeWindows())
    }

    @Test
    fun switchingWorkspacesRestoresFloatRects() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.selectLayout(LayoutKind.Float)
        wm.dragFloat(first, 40.dp, 20.dp, area)
        val firstRect = wm.floatRects.getValue(first)

        wm.moveToWorkspace(second, WorkspaceId(2))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Float)
        assertTrue(wm.floatRects.isEmpty())
        wm.dragFloat(second, 10.dp, 10.dp, area)
        val secondRect = wm.floatRects.getValue(second)

        wm.activate(WorkspaceId(1))
        assertEquals(mapOf(first to firstRect), wm.floatRects)
        wm.activate(WorkspaceId(2))
        assertEquals(mapOf(second to secondRect), wm.floatRects)
    }

    @Test
    fun floatDragStartsFromTheActualRectAndAccumulatesDeltas() {
        val wm = WindowManagerState()
        wm.sync(listOf(first))
        wm.selectLayout(LayoutKind.Float)
        val actual = DpRect(100.dp, 80.dp, 700.dp, 480.dp)

        wm.beginFloatMove(first, actual)
        wm.dragFloat(first, 10.dp, 5.dp, area)
        wm.dragFloat(first, 10.dp, 5.dp, area)
        assertEquals(actual.translate(20.dp, 10.dp), wm.floatRect(first, 0, area))

        wm.endFloatMove()
        wm.dragFloat(first, 5.dp, -5.dp, area)
        assertEquals(actual.translate(25.dp, 5.dp), wm.floatRect(first, 0, area))

        wm.beginFloatMove(first, wm.floatRect(first, 0, area))
        wm.dragFloat(first, (-1000).dp, (-1000).dp, area)
        val clamped = wm.floatRect(first, 0, area)
        assertEquals(0f, clamped.left.value, 0.01f)
        assertEquals(0f, clamped.top.value, 0.01f)
    }

    @Test
    fun savedFloatRectsStayStableAcrossOrderChanges() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second))
        wm.selectLayout(LayoutKind.Float)
        wm.dragFloat(first, 30.dp, 20.dp, area)
        val saved = wm.floatRect(first, 0, area)

        assertTrue(wm.moveInOrder(first, 1))
        assertEquals(saved, wm.floatRect(first, 1, area))
        assertTrue(wm.moveInOrder(first, -1))
        wm.onWindowFocused(first)
        assertEquals(listOf(second, first), wm.activeWindows())
        assertEquals(saved, wm.floatRect(first, 1, area))
    }

    @Test
    fun movingFloatWindowDoesNotOverwriteTargetWorkspaceRects() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.selectLayout(LayoutKind.Float)
        wm.dragFloat(first, 40.dp, 20.dp, area)
        val sourceRect = wm.floatRects.getValue(first)

        wm.moveToWorkspace(second, WorkspaceId(2))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Float)
        assertTrue(wm.floatRects.isEmpty())
        wm.dragFloat(second, 10.dp, 10.dp, area)
        val targetRect = wm.floatRects.getValue(second)

        wm.moveToWorkspace(first, WorkspaceId(2))
        assertEquals(mapOf(second to targetRect), wm.floatRects)
        assertFalse(first in wm.floatRects)
        wm.activate(WorkspaceId(1))
        assertEquals(mapOf(first to sourceRect), wm.floatRects)
        wm.activate(WorkspaceId(2))
        assertEquals(targetRect, wm.floatRects.getValue(second))
        assertNull(wm.floatRects[first])
    }

    @Test
    fun plannerFloatRectsPersistFinalOffersForAssignedWindows() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.selectLayout(LayoutKind.Float)
        val planned = mapOf(
            first to DpRect(20.dp, 30.dp, 520.dp, 330.dp),
            second to DpRect(70.dp, 50.dp, 570.dp, 350.dp),
        )
        wm.rememberFloatRects(WorkspaceId(1), planned)
        assertEquals(planned, wm.floatRects)

        val replacement = DpRect(200.dp, 200.dp, 700.dp, 500.dp)
        wm.rememberFloatRects(WorkspaceId(1), mapOf(first to replacement))
        assertEquals(replacement, wm.floatRects[first])
        assertEquals(planned[second], wm.floatRects[second])

        wm.activate(WorkspaceId(2))
        assertTrue(wm.floatRects.isEmpty())
        wm.rememberFloatRects(WorkspaceId(2), mapOf(first to replacement))
        assertTrue(wm.floatRects.isEmpty())
    }

    @Test
    fun focusRequestIsConsumedOnlyAfterRealPlacement() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second))
        assertTrue(wm.requestActivateWindow(first))
        assertEquals(first, wm.focusAfterCommit)
        assertNull(wm.consumeFocusAfterCommit(emptySet()))
        assertNull(wm.focusAfterCommit)

        assertTrue(wm.requestActivateWindow(first))
        assertEquals(first, wm.consumeFocusAfterCommit(setOf(first)))
        assertNull(wm.focusAfterCommit)

        wm.minimize(first)
        assertTrue(wm.requestActivateWindow(first))
        assertFalse(first in wm.minimized)
        assertEquals(first, wm.consumeFocusAfterCommit(listOf(first)))

        assertFalse(wm.requestActivateWindow(WindowId(99)))
        assertNull(wm.focusAfterCommit)
    }

    @Test
    fun requestActivateWindowSwitchesWorkspaceAndRestores() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second))
        wm.moveToWorkspace(first, WorkspaceId(2))
        wm.activate(WorkspaceId(1))
        wm.minimize(first)

        assertTrue(wm.requestActivateWindow(first))
        assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
        assertFalse(first in wm.minimized)
        assertEquals(first, wm.focusAfterCommit)
        assertEquals(first, wm.consumeFocusAfterCommit(setOf(first)))

        assertTrue(wm.requestActivateWindow(first))
        wm.activate(WorkspaceId(1))
        assertNull(wm.focusAfterCommit)
    }

    @Test
    fun movingFocusedWindowOutOfActiveWorkspaceDropsTheRequest() {
        val wm = WindowManagerState()
        wm.sync(listOf(first, second))
        assertTrue(wm.requestActivateWindow(first))
        wm.moveToWorkspace(first, WorkspaceId(2))
        assertNull(wm.focusAfterCommit)
    }

    @Test
    fun switchingWorkspacesRestoresBspAxisAndNiriPosition() {
        val fourth = WindowId(4)
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second, third, fourth))

        wm.selectLayout(LayoutKind.Bsp)
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Bsp)
        wm.toggleBspAxis()
        wm.activate(WorkspaceId(1))
        assertEquals(SplitAxis.Vertical, (wm.layout as Layout.Bsp).splitFirst)
        wm.activate(WorkspaceId(2))
        assertEquals(SplitAxis.Horizontal, (wm.layout as Layout.Bsp).splitFirst)

        wm.moveToWorkspace(third, WorkspaceId(2))
        wm.moveToWorkspace(fourth, WorkspaceId(2))
        wm.activate(WorkspaceId(1))
        wm.selectLayout(LayoutKind.Niri)
        wm.setNiriColumnWidth(0.8f) // one column per screen, so column 1 is a valid scroll
        wm.setNiriFirstVisible(1)
        assertEquals(1, (wm.layout as Layout.Niri).firstVisible)

        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Niri)
        assertEquals(0, (wm.layout as Layout.Niri).firstVisible)
        wm.activate(WorkspaceId(1))
        assertEquals(1, (wm.layout as Layout.Niri).firstVisible)
    }

    @Test
    fun removingWorkspaceKeepsReceiverFloatRects() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.selectLayout(LayoutKind.Float)
        wm.rememberFloatRects(WorkspaceId(1), mapOf(first to DpRect(20.dp, 30.dp, 520.dp, 330.dp)))
        val receiverRect = wm.floatRects.getValue(first)

        wm.moveToWorkspace(second, WorkspaceId(2))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Float)
        wm.rememberFloatRects(WorkspaceId(2), mapOf(second to DpRect(70.dp, 50.dp, 570.dp, 350.dp)))
        assertTrue(wm.removeWorkspace(WorkspaceId(2)))

        assertEquals(WorkspaceId(1), wm.activeWorkspaceId)
        assertEquals(LayoutKind.Float, wm.layout.kind)
        assertEquals(mapOf(first to receiverRect), wm.floatRects)
        assertFalse(second in wm.floatRects)
    }

    @Test
    fun focusHandlerIgnoresWindowsOutsideTheActiveWorkspace() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        wm.moveToWorkspace(first, WorkspaceId(2))
        wm.moveToWorkspace(second, WorkspaceId(2))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Float)
        wm.activate(WorkspaceId(1))

        wm.onWindowFocused(first)
        assertEquals(listOf(first, second), wm.workspaces.first { it.id == WorkspaceId(2) }.windows)
        assertEquals(WorkspaceId(1), wm.activeWorkspaceId)

        wm.activate(WorkspaceId(2))
        wm.onWindowFocused(first)
        assertEquals(listOf(second, first), wm.activeWindows())
    }

    @Test
    fun windowGapIsGlobalStyleState() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        assertEquals(8.dp, wm.windowGap)
        wm.setWindowGap(14.dp)
        assertEquals(14.dp, wm.windowGap)
        wm.activate(WorkspaceId(2))
        assertEquals(14.dp, wm.windowGap)
    }

    @Test
    fun appletSlotsMoveInsteadOfDuplicating() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first, second))
        assertTrue(wm.placeApplet(AppletKind.Brightness))
        val applet = WorkspaceSlot.Applet(AppletKind.Brightness)
        assertEquals(
            listOf(WorkspaceSlot.Window(first), WorkspaceSlot.Window(second), applet),
            wm.activeSlots(),
        )

        // Reordering treats the applet as an ordinary slot.
        assertTrue(wm.moveSlotInOrder(applet, -1))
        assertEquals(
            listOf(WorkspaceSlot.Window(first), applet, WorkspaceSlot.Window(second)),
            wm.activeSlots(),
        )
        assertTrue(wm.swapSlots(applet, WorkspaceSlot.Window(first)))
        assertEquals(
            listOf(applet, WorkspaceSlot.Window(first), WorkspaceSlot.Window(second)),
            wm.activeSlots(),
        )

        // Placing it on another workspace moves it rather than creating a second slot.
        wm.activate(WorkspaceId(2))
        assertTrue(wm.placeApplet(AppletKind.Brightness))
        assertEquals(listOf(applet), wm.activeSlots())
        wm.activate(WorkspaceId(1))
        assertEquals(
            listOf(WorkspaceSlot.Window(first), WorkspaceSlot.Window(second)),
            wm.activeSlots(),
        )
    }

    @Test
    fun replaceSlotPutsTheWindowWhereTheLauncherWas() {
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        wm.sync(listOf(first))
        val placeholder = WorkspaceSlot.Launcher(AppletInstanceId(3))
        assertTrue(wm.placeLauncher(AppletInstanceId(3)))
        assertEquals(
            listOf(WorkspaceSlot.Window(first), placeholder),
            wm.workspaces.single().slots,
        )

        assertTrue(wm.replaceSlot(placeholder, WorkspaceSlot.Window(second)))
        assertEquals(
            listOf(WorkspaceSlot.Window(first), WorkspaceSlot.Window(second)),
            wm.workspaces.single().slots,
        )
        // The replacement is not re-appended when it becomes present.
        wm.sync(listOf(first, second))
        assertEquals(
            listOf(WorkspaceSlot.Window(first), WorkspaceSlot.Window(second)),
            wm.activeSlots(),
        )
    }

    @Test
    fun launcherIsOneSpecialSlotAndAppletsSurviveWindowSync() {
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        wm.sync(listOf(first))
        assertTrue(wm.placeApplet(AppletKind.Brightness))
        assertTrue(wm.placeLauncher(AppletInstanceId(3)))
        assertFalse(wm.placeLauncher(AppletInstanceId(4)), "only one launcher can be raised at a time")
        // A window that maps later joins at the end; applet and launcher keep their slots.
        wm.sync(listOf(first, second))
        assertEquals(
            listOf(
                WorkspaceSlot.Window(first),
                WorkspaceSlot.Applet(AppletKind.Brightness),
                WorkspaceSlot.Launcher(AppletInstanceId(3)),
                WorkspaceSlot.Window(second),
            ),
            wm.activeSlots(),
        )
    }

    @Test
    fun removingAWorkspaceDropsItsApplets() {
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(first))
        wm.activate(WorkspaceId(2))
        assertTrue(wm.placeApplet(AppletKind.Brightness))
        assertTrue(wm.removeWorkspace(WorkspaceId(2)))
        assertTrue(wm.workspaces.none { WorkspaceSlot.Applet(AppletKind.Brightness) in it.slots })
    }
}

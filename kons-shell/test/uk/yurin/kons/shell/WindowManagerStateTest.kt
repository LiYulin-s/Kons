package uk.yurin.kons.shell

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.SplitAxis
import uk.yurin.kons.shell.workspace.Direction
import uk.yurin.kons.shell.workspace.MaxWorkspaces
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId

class WindowManagerStateTest {
    private val area = DpSize(1000.dp, 600.dp)
    private val first = WindowId(1)
    private val second = WindowId(2)
    private val third = WindowId(3)

    private fun WindowManagerState.id(window: WindowId): SlotId = assertNotNull(slotId(window))

    @Test
    fun focusFallbackNeverSelectsARetainedUnmappedWindow() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first))
        val unmapped = wm.id(first)
        wm.sync(emptyList())
        assertNull(wm.focusedSlot)

        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        assertEquals(applet, wm.focusedSlot)
        assertEquals(listOf(applet), wm.activeSlots())

        // Returning to a workspace that only retains unmapped windows has no focus owner.
        wm.activate(WorkspaceId(2))
        assertEquals(emptyList<SlotId>(), wm.activeSlots())
        assertNull(wm.focusedSlot)
        wm.activate(WorkspaceId(1))
        assertEquals(listOf(applet), wm.activeSlots())
        assertEquals(applet, wm.focusedSlot)
        assertEquals(WorkspaceContent.Window(first), wm.entry(unmapped)?.content)

        assertTrue(wm.moveSlotToWorkspace(applet, WorkspaceId(2)))
        assertNull(wm.focusedSlot)
        wm.activate(WorkspaceId(2))
        assertEquals(applet, wm.focusedSlot)
        wm.activate(WorkspaceId(1))
        assertEquals(emptyList<SlotId>(), wm.activeSlots())
        assertNull(wm.focusedSlot)
    }

    @Test
    fun newWindowsJoinTheActiveWorkspaceAndRemapKeepsTheirIdentityAndLayout() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first, second, second))
        val firstSlot = wm.id(first)
        val secondSlot = wm.id(second)
        assertNotEquals(firstSlot, secondSlot)
        assertEquals(listOf(firstSlot, secondSlot), wm.activeSlots())
        assertEquals(listOf(first, second), wm.activeWindows())
        assertTrue(wm.moveSlotToWorkspace(secondSlot, WorkspaceId(2)))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Bsp)
        wm.setLayout(Layout.Bsp(SplitAxis.Horizontal))
        wm.setMaximized(secondSlot, true)

        wm.sync(emptyList())
        assertTrue(wm.activeSlots().isEmpty())
        assertNull(wm.maximizedSlot)
        assertEquals(secondSlot, wm.slotId(second))
        assertEquals(WorkspaceId(2), wm.workspaceOf(secondSlot))
        assertEquals(WorkspaceContent.Window(second), wm.entry(secondSlot)?.content)

        wm.activate(WorkspaceId(1))
        wm.sync(listOf(second, third))
        assertEquals(listOf(wm.id(third)), wm.activeSlots())
        wm.activate(WorkspaceId(2))
        assertEquals(listOf(secondSlot), wm.activeSlots())
        assertEquals(Layout.Bsp(SplitAxis.Horizontal), wm.layout)
    }

    @Test
    fun removedIdentitiesAreNotReusedAndRepeatedAppletsRemainDistinct() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first))
        val native = wm.id(first)
        val a = assertNotNull(wm.addApplet(BrightnessApplet))
        val b = assertNotNull(wm.addApplet(BrightnessApplet))
        val c = assertNotNull(wm.addApplet(BrightnessApplet, WorkspaceId(2)))
        val launcher = assertNotNull(wm.placeLauncher())
        assertEquals(5, setOf(native, a, b, c, launcher).size)
        assertEquals(3, wm.appletCount(BrightnessApplet))
        assertEquals(listOf(a, b), wm.appletPlacements(BrightnessApplet).filter { it.activeWorkspace }.map { it.slotId })
        assertTrue(wm.appletPlacements(BrightnessApplet).all { it.kind == BrightnessApplet })

        assertTrue(wm.removeSlot(a))
        val replacement = assertNotNull(wm.addApplet(BrightnessApplet))
        assertNotEquals(a, replacement)
        assertNull(wm.entry(a))
        assertTrue(wm.moveSlotToWorkspace(b, WorkspaceId(2)))
        assertEquals(listOf(native, launcher, replacement), wm.activeSlots())
        assertEquals(WorkspaceId(2), wm.workspaceOf(b))
        assertTrue(wm.removeApplets(BrightnessApplet))
        assertEquals(0, wm.appletCount(BrightnessApplet))
        assertEquals(listOf(native, launcher), wm.activeSlots())
        assertFalse(wm.removeApplets(BrightnessApplet))
    }

    @Test
    fun replacingContentPreservesIdentityOrderFocusAndEitherExclusiveMode() {
        for (fullscreen in listOf(false, true)) {
            val wm = WindowManagerState(2)
            wm.sync(listOf(first))
            val native = wm.id(first)
            val applet = assertNotNull(wm.addApplet(BrightnessApplet))
            val launcher = assertNotNull(wm.placeLauncher())
            wm.selectLayout(LayoutKind.Grid)
            wm.focusSlot(launcher)
            val focusRequest = assertNotNull(wm.slotFocusRequest)
            if (fullscreen) wm.setFullscreen(launcher, true) else wm.setMaximized(launcher, true)
            val order = wm.activeSlots()

            assertTrue(wm.replaceContent(launcher, WorkspaceContent.Window(second)))
            // The launcher binds before inventory sync; the old inventory cannot invalidate its state.
            assertEquals(launcher, wm.slotId(second))
            assertEquals(launcher, wm.focusedSlot)
            assertEquals(focusRequest, wm.slotFocusRequest)
            assertEquals(WorkspaceId(1), wm.workspaceOf(launcher))
            assertEquals(order, wm.workspaces.first().slots.map { it.id })
            assertEquals(launcher, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)

            wm.sync(listOf(first, second))
            assertEquals(listOf(native, applet, launcher), wm.activeSlots())
            assertEquals(focusRequest, wm.slotFocusRequest)
            assertEquals(launcher, wm.consumeSlotFocusRequest(listOf(launcher)))
            assertEquals(launcher, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
            if (fullscreen) wm.setFullscreen(launcher, false) else wm.setMaximized(launcher, false)
            assertFalse(wm.replaceContent(launcher, WorkspaceContent.Window(second)))
        }
    }

    @Test
    fun duplicateWindowBindingIsRejectedWithoutChangingEitherSlot() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first))
        val native = wm.id(first)
        wm.activate(WorkspaceId(2))
        val launcher = assertNotNull(wm.placeLauncher())
        wm.selectLayout(LayoutKind.Grid)
        wm.focusSlot(launcher)
        wm.setFullscreen(launcher, true)
        val before = wm.workspaces.toList()
        val request = wm.slotFocusRequest

        assertFalse(wm.replaceContent(launcher, WorkspaceContent.Window(first)))
        assertFalse(wm.replaceContent(SlotId(Long.MAX_VALUE), WorkspaceContent.Window(second)))
        assertEquals(before, wm.workspaces)
        assertEquals(native, wm.slotId(first))
        assertEquals(WorkspaceContent.Launcher, wm.entry(launcher)?.content)
        assertEquals(launcher, wm.focusedSlot)
        assertEquals(request, wm.slotFocusRequest)
        assertEquals(launcher, wm.fullscreenSlot)
    }

    @Test
    fun everyContentKindSupportsMutuallyExclusiveModesAndMismatchedDisableIsANoOp() {
        val wm = WindowManagerState()
        wm.sync(listOf(first))
        val native = wm.id(first)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        for (id in listOf(native, applet, launcher)) {
            wm.setMaximized(id, true)
            assertEquals(id, wm.maximizedSlot)
            assertNull(wm.fullscreenSlot)
            val other = if (id == applet) launcher else applet
            wm.setMaximized(other, false)
            assertEquals(id, wm.maximizedSlot)
            wm.setFullscreen(id, true)
            assertEquals(id, wm.fullscreenSlot)
            assertNull(wm.maximizedSlot)
            wm.setFullscreen(other, false)
            assertEquals(id, wm.fullscreenSlot)
            wm.setFullscreen(id, false)
            assertNull(wm.fullscreenSlot)
        }
        wm.setFullscreen(applet, true)
        wm.setMaximized(launcher, true)
        assertEquals(launcher, wm.maximizedSlot)
        assertNull(wm.fullscreenSlot)
        wm.setFullscreen(native, true)
        wm.minimize(first)
        assertNull(wm.fullscreenSlot)
        assertNull(wm.maximizedSlot)
        assertEquals(applet, wm.focusedSlot)
        wm.setFullscreen(native, true)
        assertNull(wm.fullscreenSlot)
        wm.restore(first)
        assertEquals(listOf(native, applet, launcher), wm.activeSlots())
    }

    @Test
    fun nativeInventoryOnlyClearsModesForItsOwnUnmappedContent() {
        val wm = WindowManagerState()
        wm.sync(listOf(first))
        val native = wm.id(first)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        for (id in listOf(applet, launcher)) {
            wm.focusSlot(id)
            wm.setFullscreen(id, true)
            val request = wm.slotFocusRequest
            wm.sync(emptyList())
            assertEquals(id, wm.fullscreenSlot)
            assertEquals(id, wm.focusedSlot)
            assertEquals(request, wm.slotFocusRequest)
            wm.sync(listOf(first))
        }
        wm.setMaximized(native, true)
        wm.focusSlot(native)
        wm.sync(emptyList())
        assertNull(wm.maximizedSlot)
        assertEquals(applet, wm.focusedSlot)
        assertNull(wm.slotFocusRequest)
        assertEquals(listOf(applet, launcher), wm.activeSlots())
    }

    @Test
    fun creatingNewShellContentOnlyExitsTheActiveWorkspacesMode() {
        val wm = WindowManagerState(2)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        wm.setLayout(Layout.MainSub(mainRatio = 0.7f))
        wm.setFullscreen(applet, true)
        wm.activate(WorkspaceId(2))
        assertNotNull(wm.addApplet(BrightnessApplet))
        assertEquals(applet, wm.fullscreenSlot)
        wm.activate(WorkspaceId(1))
        val launcher = assertNotNull(wm.placeLauncher())
        assertNull(wm.fullscreenSlot)
        assertEquals(Layout.MainSub(mainRatio = 0.7f), wm.layout)
        wm.setMaximized(launcher, true)
        assertNull(wm.placeLauncher())
        assertEquals(launcher, wm.maximizedSlot)
        assertNotNull(wm.addApplet(BrightnessApplet))
        assertNull(wm.maximizedSlot)
        assertTrue(wm.removeSlot(launcher))
        assertNull(wm.maximizedSlot)
    }

    @Test
    fun publicMovesPreserveIdentityAndModeAndPerWorkspaceLayouts() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first))
        val native = wm.id(first)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        wm.selectLayout(LayoutKind.Grid)
        wm.focusSlot(applet)
        wm.setFullscreen(applet, true)
        assertTrue(wm.moveSlotToWorkspace(applet, WorkspaceId(2)))
        assertEquals(applet, wm.fullscreenSlot)
        assertEquals(launcher, wm.focusedSlot)
        assertNull(wm.slotFocusRequest)
        assertEquals(listOf(native, launcher), wm.activeSlots())
        assertFalse(wm.moveSlotToWorkspace(applet, WorkspaceId(2)))
        assertFalse(wm.moveSlotToWorkspace(applet, WorkspaceId(Int.MAX_VALUE)))

        wm.activate(WorkspaceId(2))
        assertEquals(listOf(applet), wm.activeSlots())
        assertEquals(applet, wm.fullscreenSlot)
        assertEquals(Layout.MainSub(), wm.layout)
        wm.setFullscreen(applet, false)
        wm.selectLayout(LayoutKind.Bsp)
        assertTrue(wm.moveSlotToWorkspace(applet, WorkspaceId(1)))
        wm.activate(WorkspaceId(1))
        assertEquals(Layout.Grid(), wm.layout)
        assertTrue(wm.moveSlotToWorkspace(applet, WorkspaceId(2)))
        wm.activate(WorkspaceId(2))
        assertEquals(Layout.Bsp(), wm.layout)
        assertTrue(wm.moveSlotToWorkspace(launcher, WorkspaceId(2)))
        assertEquals(listOf(applet, launcher), wm.activeSlots())
    }

    @Test
    fun removalClearsFocusAndModesInEveryWorkspace() {
        val wm = WindowManagerState(2)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        wm.selectLayout(LayoutKind.Grid)
        assertTrue(wm.moveSlotToWorkspace(applet, WorkspaceId(2)))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Bsp)
        wm.focusSlot(applet)
        wm.setMaximized(applet, true)
        assertTrue(wm.removeSlot(applet))
        assertNull(wm.entry(applet))
        assertNull(wm.focusedSlot)
        assertNull(wm.slotFocusRequest)
        assertNull(wm.maximizedSlot)
        assertFalse(wm.removeSlot(applet))
    }

    @Test
    fun workspaceDeletionMigratesNativeIdentityButEndsShellContentAndModes() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first))
        val receiver = wm.id(first)
        wm.selectLayout(LayoutKind.Grid)
        wm.activate(WorkspaceId(2))
        wm.sync(listOf(first, second))
        val moved = wm.id(second)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        wm.selectLayout(LayoutKind.Niri)
        wm.setFullscreen(moved, true)
        assertTrue(wm.removeWorkspace(WorkspaceId(2)))
        assertEquals(WorkspaceId(1), wm.activeWorkspaceId)
        assertEquals(listOf(receiver, moved), wm.activeSlots())
        assertEquals(moved, wm.slotId(second))
        assertEquals(Layout.Grid(), wm.layout)
        assertNull(wm.entry(applet))
        assertNull(wm.entry(launcher))
        assertNull(wm.fullscreenSlot)
        assertFalse(wm.removeWorkspace(WorkspaceId(1)))
    }

    @Test
    fun removingAppletKindsAndDeletingShellWorkspacesClearTheirModeReferences() {
        for (launcherContent in listOf(false, true)) {
            val wm = WindowManagerState(2)
            wm.activate(WorkspaceId(2))
            val id = if (launcherContent) assertNotNull(wm.placeLauncher()) else assertNotNull(wm.addApplet(BrightnessApplet))
            wm.setMaximized(id, true)
            assertTrue(wm.removeWorkspace(WorkspaceId(2)))
            assertNull(wm.maximizedSlot)
            assertNull(wm.entry(id))
        }
        val wm = WindowManagerState()
        val id = assertNotNull(wm.addApplet(BrightnessApplet))
        wm.setFullscreen(id, true)
        assertTrue(wm.removeApplets(BrightnessApplet))
        assertNull(wm.fullscreenSlot)
    }

    @Test
    fun mixedSlotsUseOneOrderForDirectionalFocusAndMovesIncludingLauncher() {
        val wm = WindowManagerState(1)
        wm.updateViewport(area)
        wm.sync(listOf(first))
        val native = wm.id(first)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        wm.selectLayout(LayoutKind.Niri)
        wm.focusSlot(native, requestFocus = false)
        assertNull(wm.slotFocusRequest)
        assertTrue(wm.focusNeighbor(Direction.Right))
        assertEquals(applet, wm.focusedSlot)
        assertEquals(applet, wm.slotFocusRequest?.slotId)
        assertTrue(wm.focusNeighbor(Direction.Right))
        assertEquals(launcher, wm.focusedSlot)
        assertEquals(launcher, wm.slotFocusRequest?.slotId)
        assertEquals(1, (wm.layout as Layout.Niri).firstVisible)
        assertFalse(wm.focusNeighbor(Direction.Right))
        assertTrue(wm.moveFocusedSlot(Direction.Left))
        assertEquals(listOf(native, launcher, applet), wm.activeSlots())
        assertTrue(wm.focusNeighbor(Direction.Left))
        assertEquals(native, wm.focusedSlot)
        assertEquals(0, (wm.layout as Layout.Niri).firstVisible)
        assertTrue(wm.moveSlotInOrder(native, 1))
        assertEquals(listOf(launcher, native, applet), wm.activeSlots())
        assertTrue(wm.swapSlots(launcher, applet))
        assertEquals(listOf(applet, native, launcher), wm.activeSlots())
        assertFalse(wm.moveSlotInOrder(applet, -1))
        assertFalse(wm.swapSlots(native, native))
    }

    @Test
    fun mixedSlotsNavigateAndReorderVerticallyInGrid() {
        val wm = WindowManagerState(1)
        wm.sync(listOf(first))
        val native = wm.id(first)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        wm.sync(listOf(first, second))
        val other = wm.id(second)
        wm.selectLayout(LayoutKind.Grid)
        wm.focusSlot(applet, requestFocus = false)
        assertTrue(wm.focusNeighbor(Direction.Down))
        assertEquals(other, wm.focusedSlot)
        assertTrue(wm.focusNeighbor(Direction.Left))
        assertEquals(launcher, wm.focusedSlot)
        assertTrue(wm.moveFocusedSlot(Direction.Up))
        assertEquals(listOf(launcher, applet, native, other), wm.activeSlots())
    }

    @Test
    fun niriScrollAndInsertionUseMixedSlotIndexes() {
        val wm = WindowManagerState(1)
        wm.updateViewport(area)
        wm.sync(listOf(first))
        val native = wm.id(first)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        wm.selectLayout(LayoutKind.Niri)
        wm.focusSlot(applet, requestFocus = false)
        wm.sync(listOf(first, second))
        val incoming = wm.id(second)
        assertEquals(listOf(native, applet, incoming, launcher), wm.activeSlots())
        wm.focusSlot(incoming, requestFocus = false)
        assertEquals(1, (wm.layout as Layout.Niri).firstVisible)
        wm.focusSlot(launcher, requestFocus = false)
        assertEquals(2, (wm.layout as Layout.Niri).firstVisible)
        wm.setNiriFirstVisible(100)
        assertEquals(2, (wm.layout as Layout.Niri).firstVisible)
        wm.setLayout((wm.layout as Layout.Niri).copy(columnWidthFraction = 1.2f))
        assertEquals(1.0f, (wm.layout as Layout.Niri).columnWidthFraction)
        wm.setNiriFirstVisible(3)
        assertEquals(3, (wm.layout as Layout.Niri).firstVisible)
        wm.setLayout((wm.layout as Layout.Niri).copy(columnWidthFraction = 0.5f))
        assertEquals(2, (wm.layout as Layout.Niri).firstVisible)
        wm.focusSlot(native, requestFocus = false)
        assertEquals(0, (wm.layout as Layout.Niri).firstVisible)
        wm.selectLayout(LayoutKind.Grid)
        wm.sync(listOf(first, second, third))
        assertEquals(wm.id(third), wm.activeSlots().last())
    }

    @Test
    fun oneSerializedFocusRequestWaitsForPlacementAndInvalidatesOnVisibilityChanges() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first))
        val native = wm.id(first)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val launcher = assertNotNull(wm.placeLauncher())
        for (id in listOf(native, applet, launcher)) {
            assertTrue(wm.requestActivateSlot(id))
            val request = assertNotNull(wm.slotFocusRequest)
            assertNull(wm.consumeSlotFocusRequest(emptySet()))
            assertEquals(request, wm.slotFocusRequest)
            assertEquals(id, wm.consumeSlotFocusRequest(setOf(id)))
            assertNull(wm.slotFocusRequest)
            assertNull(wm.consumeSlotFocusRequest(setOf(id)))
            wm.focusSlot(id)
            val newer = assertNotNull(wm.slotFocusRequest)
            assertTrue(newer.serial > request.serial)
            wm.focusSlot(id, requestFocus = false)
            assertEquals(newer, wm.slotFocusRequest)
            wm.clearSlotFocusRequest()
        }
        wm.focusSlot(native)
        wm.focusSlot(applet, requestFocus = false)
        assertNull(wm.slotFocusRequest)
        assertNull(wm.consumeSlotFocusRequest(listOf(native)))
        assertEquals(applet, wm.focusedSlot)
        wm.focusSlot(native)
        wm.minimize(first)
        assertNull(wm.slotFocusRequest)
        assertEquals(applet, wm.focusedSlot)
        assertTrue(wm.requestActivateSlot(native))
        assertFalse(first in wm.minimized)
        assertEquals(native, wm.consumeSlotFocusRequest(listOf(native)))
        wm.focusSlot(applet)
        assertTrue(wm.moveSlotToWorkspace(applet, WorkspaceId(2)))
        assertNull(wm.slotFocusRequest)
        assertTrue(wm.requestActivateSlot(applet))
        assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
        assertEquals(applet, wm.slotFocusRequest?.slotId)
        wm.activate(WorkspaceId(1))
        assertNull(wm.slotFocusRequest)
        assertFalse(wm.requestActivateSlot(SlotId(Long.MAX_VALUE)))
        wm.sync(emptyList())
        assertFalse(wm.requestActivateSlot(native))
    }

    @Test
    fun explicitActivationRevealsMixedTargetsAndWaitsForTheirPlacement() {
        for (fullscreen in listOf(false, true)) {
            for (origin in listOf(WorkspaceId(1), WorkspaceId(2))) {
                val wm = WindowManagerState(2)
                wm.sync(listOf(first))
                val native = wm.id(first)
                val applet = assertNotNull(wm.addApplet(BrightnessApplet))
                val launcher = assertNotNull(wm.placeLauncher())
                val slots = listOf(native, applet, launcher)
                wm.selectLayout(LayoutKind.Grid)

                for ((index, target) in slots.withIndex()) {
                    val owner = slots[(index + 1) % slots.size]
                    if (target == native) wm.minimize(first)
                    wm.focusSlot(owner)
                    val previous = assertNotNull(wm.slotFocusRequest)
                    if (fullscreen) wm.setFullscreen(owner, true) else wm.setMaximized(owner, true)
                    wm.activate(origin)

                    assertTrue(wm.requestActivateSlot(target))
                    assertEquals(WorkspaceId(1), wm.activeWorkspaceId)
                    assertEquals(Layout.Grid(), wm.layout)
                    assertEquals(target, wm.focusedSlot)
                    assertFalse(first in wm.minimized)
                    assertNull(wm.maximizedSlot)
                    assertNull(wm.fullscreenSlot)
                    val request = assertNotNull(wm.slotFocusRequest)
                    assertEquals(target, request.slotId)
                    assertTrue(request.serial > previous.serial)
                    assertNull(wm.consumeSlotFocusRequest(listOf(owner)))
                    assertEquals(request, wm.slotFocusRequest)
                    assertEquals(target, wm.consumeSlotFocusRequest(listOf(target)))
                    assertNull(wm.slotFocusRequest)
                }
            }
        }
    }

    @Test
    fun explicitActivationPreservesTheTargetsOwnExclusiveMode() {
        for (fullscreen in listOf(false, true)) {
            val wm = WindowManagerState(2)
            wm.sync(listOf(first))
            val native = wm.id(first)
            val applet = assertNotNull(wm.addApplet(BrightnessApplet))
            val launcher = assertNotNull(wm.placeLauncher())
            for (target in listOf(native, applet, launcher)) {
                if (fullscreen) wm.setFullscreen(target, true) else wm.setMaximized(target, true)
                for (origin in listOf(WorkspaceId(1), WorkspaceId(2))) {
                    wm.activate(origin)
                    assertTrue(wm.requestActivateSlot(target))
                    assertEquals(target, wm.focusedSlot)
                    assertEquals(target, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                    assertNull(if (fullscreen) wm.maximizedSlot else wm.fullscreenSlot)
                    assertEquals(target, wm.consumeSlotFocusRequest(listOf(target)))
                }
            }
        }
    }

    @Test
    fun explicitActivationPreservesAnotherWorkspacesExclusiveMode() {
        for (fullscreen in listOf(false, true)) {
            val wm = WindowManagerState(2)
            wm.sync(listOf(first, second))
            val owner = wm.id(first)
            val native = wm.id(second)
            assertTrue(wm.moveSlotToWorkspace(native, WorkspaceId(2)))
            val applet = assertNotNull(wm.addApplet(BrightnessApplet, WorkspaceId(2)))
            wm.activate(WorkspaceId(2))
            val launcher = assertNotNull(wm.placeLauncher())
            if (fullscreen) wm.setFullscreen(owner, true) else wm.setMaximized(owner, true)

            for (target in listOf(native, applet, launcher)) {
                wm.activate(WorkspaceId(1))
                wm.focusSlot(owner)
                assertTrue(wm.requestActivateSlot(target))
                assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
                assertEquals(target, wm.focusedSlot)
                assertEquals(owner, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                assertNull(if (fullscreen) wm.maximizedSlot else wm.fullscreenSlot)
                assertEquals(target, wm.consumeSlotFocusRequest(listOf(target)))
            }
        }
    }

    @Test
    fun rejectedActivationDoesNotChangeExclusiveModeOrPendingFocus() {
        for (fullscreen in listOf(false, true)) {
            val wm = WindowManagerState(2)
            wm.sync(listOf(first, second))
            val native = wm.id(first)
            val absent = wm.id(second)
            assertTrue(wm.moveSlotToWorkspace(absent, WorkspaceId(2)))
            val owner = assertNotNull(wm.addApplet(BrightnessApplet))
            wm.selectLayout(LayoutKind.Grid)
            wm.sync(listOf(first))
            wm.minimize(first)
            wm.focusSlot(owner)
            if (fullscreen) wm.setFullscreen(owner, true) else wm.setMaximized(owner, true)
            val workspaces = wm.workspaces
            val request = assertNotNull(wm.slotFocusRequest)

            for (target in listOf(SlotId(Long.MAX_VALUE), absent)) {
                assertFalse(wm.requestActivateSlot(target))
                assertEquals(WorkspaceId(1), wm.activeWorkspaceId)
                assertEquals(workspaces, wm.workspaces)
                assertEquals(setOf(first), wm.presentWindows)
                assertEquals(setOf(first), wm.minimized)
                assertEquals(owner, wm.focusedSlot)
                assertEquals(request, wm.slotFocusRequest)
                assertEquals(owner, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                assertNull(if (fullscreen) wm.maximizedSlot else wm.fullscreenSlot)
            }
        }
    }

    @Test
    fun ordinaryFocusDoesNotExitAnotherSlotsExclusiveMode() {
        for (fullscreen in listOf(false, true)) {
            val wm = WindowManagerState(1)
            wm.sync(listOf(first))
            val owner = wm.id(first)
            val applet = assertNotNull(wm.addApplet(BrightnessApplet))
            val launcher = assertNotNull(wm.placeLauncher())
            if (fullscreen) wm.setFullscreen(owner, true) else wm.setMaximized(owner, true)
            for (target in listOf(applet, launcher)) {
                for (requestFocus in listOf(false, true)) {
                    wm.focusSlot(target, requestFocus)
                    val request = wm.slotFocusRequest
                    assertEquals(target, wm.focusedSlot)
                    for (direction in Direction.entries) assertFalse(wm.focusNeighbor(direction))
                    assertEquals(target, wm.focusedSlot)
                    assertEquals(request, wm.slotFocusRequest)
                    assertEquals(owner, if (fullscreen) wm.fullscreenSlot else wm.maximizedSlot)
                    assertNull(if (fullscreen) wm.maximizedSlot else wm.fullscreenSlot)
                }
            }
        }
    }

    @Test
    fun focusNotificationsOutsideActiveWorkspaceCannotActivateContent() {
        val wm = WindowManagerState(2)
        val a = assertNotNull(wm.addApplet(BrightnessApplet, WorkspaceId(2)))
        val b = assertNotNull(wm.addApplet(BrightnessApplet, WorkspaceId(2)))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Grid)
        wm.activate(WorkspaceId(1))
        wm.focusSlot(a, requestFocus = false)
        assertNull(wm.focusedSlot)
        assertEquals(listOf(a, b), wm.workspaces.last().slots.map { it.id })
        wm.activate(WorkspaceId(2))
        wm.focusSlot(a, requestFocus = false)
        assertEquals(a, wm.focusedSlot)
        assertEquals(listOf(a, b), wm.activeSlots())
    }
    @Test
    fun layoutParametersAndWorkspaceDefaultsStayIndependent() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(first, second, third))
        wm.setLayout(Layout.MainSub(mainRatio = 0.9f, horizontal = false))
        val main = Layout.MainSub(mainRatio = 0.85f, horizontal = false)
        assertEquals(main, wm.layout)
        wm.setLayout(Layout.Bsp())
        assertEquals(main, wm.layout)
        wm.selectLayout(LayoutKind.MainSub)
        assertEquals(main, wm.layout)
        wm.activate(WorkspaceId(2))
        assertEquals(Layout.MainSub(), wm.layout)
        wm.selectLayout(LayoutKind.Bsp)
        wm.setLayout(Layout.Bsp(SplitAxis.Horizontal))
        wm.activate(WorkspaceId(1))
        assertEquals(main, wm.layout)
        assertTrue(wm.moveSlotToWorkspace(wm.id(first), WorkspaceId(2)))
        wm.activate(WorkspaceId(2))
        assertEquals(Layout.Bsp(SplitAxis.Horizontal), wm.layout)
        assertTrue(wm.addWorkspace())
        val created = wm.workspaces.last()
        assertEquals(Layout.MainSub(), created.layout)
        assertTrue(created.slots.isEmpty())
        wm.setWindowGap(14.dp)
        wm.activate(created.id)
        assertEquals(14.dp, wm.windowGap)
        wm.setWindowGap(Float.NaN.dp)
        assertEquals(14.dp, wm.windowGap)
    }

    @Test
    fun workspaceCountIsBoundedAndTheLastWorkspaceCannotBeRemoved() {
        val wm = WindowManagerState(1)
        assertFalse(wm.removeWorkspace(wm.activeWorkspaceId))
        repeat(MaxWorkspaces - 1) { assertTrue(wm.addWorkspace()) }
        assertEquals(MaxWorkspaces, wm.workspaces.size)
        assertFalse(wm.addWorkspace())
    }

    @Test
    fun workspaceSwitchPublishesDirectionAndMetadataAcrossEveryActivationPath() {
        val wm = WindowManagerState(3)
        wm.sync(listOf(first, second))
        assertNull(wm.animatingWorkspaceSwitch)

        wm.activate(WorkspaceId(3))
        val forward = assertNotNull(wm.animatingWorkspaceSwitch)
        assertEquals(WorkspaceId(1), forward.fromWorkspaceId)
        assertEquals(WorkspaceId(3), forward.toWorkspaceId)
        assertEquals(1, forward.fromNumber)
        assertEquals(3, forward.toNumber)
        assertEquals(1, forward.direction)
        assertEquals(0, forward.slotCount)
        val firstToken = wm.workspaceSwitchToken

        wm.activateWorkspaceIndex(0)
        val backward = assertNotNull(wm.animatingWorkspaceSwitch)
        assertEquals(WorkspaceId(3), backward.fromWorkspaceId)
        assertEquals(WorkspaceId(1), backward.toWorkspaceId)
        assertEquals(-1, backward.direction)
        assertEquals(2, backward.slotCount)
        assertTrue(wm.workspaceSwitchToken > firstToken)

        // Stale token does not clear newer switch transition.
        wm.finishWorkspaceSwitch(firstToken)
        assertNotNull(wm.animatingWorkspaceSwitch)
        wm.finishWorkspaceSwitch(wm.workspaceSwitchToken)
        assertNull(wm.animatingWorkspaceSwitch)
    }
}

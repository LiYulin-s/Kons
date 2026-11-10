package uk.yurin.kons.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.shell.runtime.capabilities.WindowManagementImpl
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode
import uk.yurin.kons.shell.workspace.WindowManagerState

class WindowManagementCapabilitiesTest {
    @Test
    fun activationRevealsTargetButDefersNativeFocusAndCloseRetainsSlot() {
        val handle = ClientWindow()
        val wm = WindowManagerState(2)
        wm.sync(listOf(handle.id))
        val slot = assertNotNull(wm.slotId(handle.id))
        val destination = wm.workspaces[1].id
        assertTrue(wm.moveSlotToWorkspace(slot, destination))
        wm.activateWorkspaceIndex(0)
        wm.minimize(handle.id)
        var panelsClosed = 0
        val windows = listOf(windowSlot(handle))
        val capability = WindowManagementImpl(wm, { windows }, { panelsClosed++ })

        assertTrue(capability.focusWindow(handle.id))
        assertEquals(destination, wm.activeWorkspaceId)
        assertFalse(handle.id in wm.minimized)
        assertEquals(slot, wm.slotFocusRequest?.slotId)
        assertEquals(1, panelsClosed)
        assertEquals(0, handle.focusCalls, "SDK activation must wait for an eligible placed frame")
        assertTrue(capability.closeWindow(handle.id))
        assertEquals(1, handle.closeCalls)
        assertNotNull(wm.entry(slot), "A close request must not remove a client that has not unmapped")

        handle.alive = false
        assertFalse(capability.focusWindow(handle.id))
        assertFalse(capability.closeWindow(handle.id))
        assertFalse(capability.focusWindow(WindowId(999)))
        assertEquals(1, panelsClosed)
        assertEquals(1, handle.closeCalls)
    }

    @Test
    fun summariesFollowObservableClientMetadataWithoutExposingNativeHandles() {
        val handle = ClientWindow()
        val windows = listOf(windowSlot(handle))
        val wm = WindowManagerState(1)
        wm.sync(listOf(handle.id))
        val capability = WindowManagementImpl(wm, { windows }, {})
        assertEquals("Client", capability.windows.single().title)
        assertEquals(wm.activeWorkspaceId.value, capability.windows.single().workspaceId)
        handle.title = "Renamed"
        assertEquals("Renamed", capability.windows.single().title)
        handle.mapped = false
        assertEquals(emptyList(), capability.windows)
    }

    private class ClientWindow : WindowHandle {
        override val id = WindowId(11)
        override var title by mutableStateOf("Client")
        override val appId: String = "example.client"
        override val decoration = DecorationMode.ServerSide
        override val isFocused = false
        var mapped by mutableStateOf(true)
        var alive by mutableStateOf(true)
        override val isMapped get() = mapped
        override val isAlive get() = alive
        override val minSize = IntSize.Zero
        override val maxSize = IntSize.Zero
        override val contentGeometry = IntRect(0, 0, 400, 300)
        override val surfaces: List<WindowSurface> = emptyList()
        var focusCalls = 0
        var closeCalls = 0
        override fun requestClose(): Boolean { closeCalls++; return true }
        override fun requestFocus(): Boolean { focusCalls++; return true }
    }
}

package uk.yurin.kons.shell

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode

@OptIn(InternalComposeUiApi::class)
class KeybindTest {
    private val a = WindowId(1)
    private val b = WindowId(2)
    private val c = WindowId(3)
    private val d = WindowId(4)

    /**
     * Fixture world: [focused] plays native keyboard focus; a focus request
     * updates it and reports back to the WM like the real host does.
     */
    private inner class World(ids: List<WindowId>, workspaces: Int = 4) {
        val wm = WindowManagerState(workspaces)
        val focusRequests = mutableListOf<WindowId>()
        val closes = mutableListOf<WindowId>()
        var drawer = ActiveDrawer.None
        var launcherRaised = false
        var focused: WindowId? = null
        val slots = ids.map { id -> windowSlot(handle(id)) }
        val binds = ShellKeybinds(
            wm = wm,
            windows = { slots },
            toggleDrawer = { target -> drawer = if (drawer == target) ActiveDrawer.None else target },
            launcher = { launcherRaised = true },
            closeDrawers = { drawer = ActiveDrawer.None },
        )

        init {
            wm.sync(ids)
            wm.updateViewport(DpSize(1200.dp, 800.dp))
        }

        fun focus(id: WindowId) {
            focused = id
            wm.onWindowFocused(id)
        }

        fun press(key: Key, meta: Boolean = false, alt: Boolean = false, shift: Boolean = false, ctrl: Boolean = false) =
            binds.handle(
                KeyEvent(
                    key = key,
                    type = KeyEventType.KeyDown,
                    isMetaPressed = meta,
                    isAltPressed = alt,
                    isShiftPressed = shift,
                    isCtrlPressed = ctrl,
                ),
            )

        private fun handle(id: WindowId): WindowHandle = object : WindowHandle {
            override val id = id
            override val title = "Window ${id.value}"
            override val appId = "fixture"
            override val decoration = DecorationMode.None
            override val isFocused get() = focused == id
            override val isMapped = true
            override val isAlive = true
            override val minSize = IntSize.Zero
            override val maxSize = IntSize.Zero
            override val contentGeometry = IntRect(0, 0, 640, 480)
            override val surfaces = emptyList<WindowSurface>()
            override fun requestFocus(): Boolean {
                focusRequests += id
                focus(id)
                return true
            }
            override fun requestClose(): Boolean {
                closes += id
                return true
            }
        }
    }

    @Test
    fun superAndAltBothMoveFocusAcrossTheMainSubSplit() {
        val world = World(listOf(a, b, c))
        world.focus(a)
        assertTrue(world.press(Key.L, meta = true))
        assertEquals(b, world.wm.focusedWindow)
        // Down the stack, then back to the main column with Alt + arrow.
        assertTrue(world.press(Key.J, alt = true))
        assertEquals(c, world.wm.focusedWindow)
        assertTrue(world.press(Key.DirectionLeft, alt = true))
        assertEquals(a, world.wm.focusedWindow)
        assertEquals(listOf(b, c, a), world.focusRequests)
    }

    @Test
    fun focusMigrationIsPublishedAsTheLayoutDescribesIt() {
        val world = World(listOf(a, b, c))
        world.focus(a)
        world.press(Key.L, meta = true)
        assertEquals(FocusTransition.Directional(Axis.Horizontal, 1), world.wm.animatingFocusTransition)
        val token = world.wm.focusTransitionToken
        world.press(Key.J, meta = true)
        assertEquals(FocusTransition.Directional(Axis.Vertical, 1), world.wm.animatingFocusTransition)
        // A stale consumer must not clear the newer transition.
        world.wm.finishFocusTransition(token)
        assertEquals(FocusTransition.Directional(Axis.Vertical, 1), world.wm.animatingFocusTransition)
        world.wm.finishFocusTransition(world.wm.focusTransitionToken)
        assertNull(world.wm.animatingFocusTransition)
    }

    @Test
    fun gridNavigationFollowsRowsAndColumnsAndStopsAtEdges() {
        val world = World(listOf(a, b, c, d))
        world.wm.selectLayout(LayoutKind.Grid)
        world.focus(a)
        world.press(Key.DirectionDown, meta = true)
        assertEquals(c, world.wm.focusedWindow)
        world.press(Key.DirectionRight, meta = true)
        assertEquals(d, world.wm.focusedWindow)
        // No neighbour to the right of the last column: consumed, focus unchanged.
        assertTrue(world.press(Key.DirectionRight, meta = true))
        assertEquals(d, world.wm.focusedWindow)
    }

    @Test
    fun shiftMoveSwapsTiledSlotsWithTheDirectionalNeighbour() {
        val world = World(listOf(a, b, c))
        world.focus(c)
        assertTrue(world.press(Key.H, meta = true, shift = true))
        assertEquals(listOf(c, b, a), world.wm.activeWindows())
        assertEquals(c, world.wm.focusedWindow)
    }

    @Test
    fun shiftMoveShiftsFloatWindowsByOneStepAndClampsAtTheEdge() {
        val world = World(listOf(a, b))
        world.wm.selectLayout(LayoutKind.Float)
        val start = DpRect(200.dp, 100.dp, 600.dp, 400.dp)
        world.wm.rememberFloatRects(world.wm.activeWorkspaceId, mapOf(a to start))
        world.focus(a)
        assertTrue(world.press(Key.H, alt = true, shift = true))
        assertEquals(start.left - FloatKeyboardStep, world.wm.floatRects.getValue(a).left)
        assertEquals(start.top, world.wm.floatRects.getValue(a).top)
        repeat(5) { world.press(Key.DirectionLeft, alt = true, shift = true) }
        assertEquals(0.dp, world.wm.floatRects.getValue(a).left)
    }

    @Test
    fun digitsSwitchWorkspacesAndShiftDigitsSendTheFocusedWindow() {
        val world = World(listOf(a, b))
        world.focus(a)
        assertTrue(world.press(Key.Three, meta = true, shift = true))
        assertEquals(WorkspaceId(3), world.wm.workspaceOf(a))
        assertTrue(world.press(Key.Two, alt = true))
        assertEquals(WorkspaceId(2), world.wm.activeWorkspaceId)
        // Index beyond the existing workspaces is consumed but changes nothing.
        assertTrue(world.press(Key.Six, meta = true))
        assertEquals(WorkspaceId(2), world.wm.activeWorkspaceId)
    }

    @Test
    fun drawerBindingsToggleAndEscapeClosesThem() {
        val world = World(emptyList())
        world.press(Key.Spacebar, meta = true)
        assertTrue(world.launcherRaised, "Mod+Space raises the launcher")
        world.launcherRaised = false
        world.press(Key.N, meta = true, shift = true)
        assertTrue(world.launcherRaised, "Mod+Shift+N raises the launcher")
        world.press(Key.W, alt = true)
        assertEquals(ActiveDrawer.Left, world.drawer)
        world.press(Key.Tab, alt = true)
        assertEquals(ActiveDrawer.Top, world.drawer)
        world.press(Key.Tab, meta = true)
        assertEquals(ActiveDrawer.None, world.drawer)
        world.press(Key.W, meta = true)
        world.press(Key.Escape, meta = true)
        assertEquals(ActiveDrawer.None, world.drawer)
    }

    @Test
    fun windowActionBindingsTargetTheFocusedWindow() {
        val world = World(listOf(a, b))
        world.focus(b)
        world.press(Key.M, meta = true)
        assertEquals(b, world.wm.maximizedWindow)
        world.press(Key.F, meta = true)
        assertEquals(b, world.wm.fullscreenWindow)
        assertNull(world.wm.maximizedWindow)
        // A fullscreen window owns the viewport: no spatial neighbour.
        world.press(Key.H, meta = true)
        assertEquals(b, world.wm.focusedWindow)
        world.press(Key.Q, meta = true)
        assertEquals(listOf(b), world.closes)
        world.press(Key.Period, meta = true)
        assertEquals(LayoutKind.Bsp, world.wm.layout.kind)
        world.press(Key.Comma, meta = true)
        world.press(Key.Comma, meta = true)
        assertEquals(LayoutKind.Float, world.wm.layout.kind)
    }

    @Test
    fun bindingsFollowNativeFocusBeforeTheWmHasObservedIt() {
        // The host reports focus to the WM a frame later; a key pressed in
        // between must still navigate from the natively focused window.
        val world = World(listOf(a, b, c))
        world.focused = c
        world.press(Key.K, meta = true)
        assertEquals(b, world.focused)
        world.focused = c
        world.press(Key.H, alt = true, shift = true)
        assertEquals(listOf(c, b, a), world.wm.activeWindows())
    }

    @Test
    fun keysWithoutModOrWithCtrlOrReleasesAreNotBindings() {
        val world = World(listOf(a, b))
        world.focus(a)
        assertFalse(world.press(Key.L))
        assertFalse(world.press(Key.L, meta = true, ctrl = true))
        assertFalse(world.press(Key.Spacebar, meta = true, shift = true))
        assertFalse(world.press(Key.Z, meta = true))
        assertFalse(
            world.binds.handle(KeyEvent(key = Key.L, type = KeyEventType.KeyUp, isMetaPressed = true)),
        )
        assertEquals(a, world.wm.focusedWindow)
    }
}

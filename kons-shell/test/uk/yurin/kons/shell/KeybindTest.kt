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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.AfterEach
import uk.yurin.kons.layout.Axis
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.applet
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeybindDispatcher
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.keybinds
import uk.yurin.kons.keybind.toEntry
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.launcher.launcher
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.wallpaper.wallpaper
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.appearance.WallpaperPreferencesSerializer
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.SplitAxis
import uk.yurin.kons.shell.layout.niriRects
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.shell.workspace.workspaceRenderRecord

@OptIn(InternalComposeUiApi::class)
class KeybindTest {
    private val a = WindowId(1)
    private val b = WindowId(2)
    private val c = WindowId(3)
    private val d = WindowId(4)

    private val owners = mutableListOf<CoroutineScope>()

    @AfterEach
    fun closeSessions() = runBlocking {
        owners.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
    }
    /** Native handles report focus back through the same public slot target as shell content. */
    private inner class World(
        ids: List<WindowId>,
        workspaces: Int = 4,
        registeredApplets: List<AppletSpec<*>> = BuiltInApplets,
        launcherSpec: LauncherSpec<LauncherState> = Launcher,
        wallpaperSpec: WallpaperSpec<WallpaperPreferences> = Wallpaper,
    ) {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also(owners::add)
        val wm = WindowManagerState(workspaces)
        val focusRequests = mutableListOf<WindowId>()
        val rootFocusRequests = mutableListOf<SlotId>()
        val closes = mutableListOf<WindowId>()
        val closedSlots = mutableListOf<SlotId>()
        val moves = mutableListOf<Pair<SlotId, WorkspaceId>>()
        var drawer = ActiveDrawer.None
        var launcherRaised = false
        var focused: WindowId? = null
        var shortcutSheetOpen = false
        val imActions = mutableListOf<ShellAction>()
        val slots = ids.map { id -> windowSlot(handle(id)) }
        val applets = AppletHost(registeredApplets, null)
        val settings = SettingsHost(null)
        val binds = ShellKeybinds(
            wm = wm,
            windows = { slots },
            toggleDrawer = { target -> drawer = if (drawer == target) ActiveDrawer.None else target },
            launcher = { launcherRaised = true },
            closeDrawers = { drawer = ActiveDrawer.None },
            onCloseSlot = { id ->
                closedSlots += id
                when (wm.entry(id)?.content) {
                    is WorkspaceContent.Window -> slots.single { wm.slotId(it.id) == id }.requestClose()
                    is WorkspaceContent.Applet, WorkspaceContent.Launcher -> wm.removeSlot(id)
                    null -> error("Closed slot no longer exists: $id")
                }
            },
            onMoveSlotToWorkspace = { id, target ->
                moves += id to target
                val existingLauncher = wm.workspaces.firstOrNull { it.id == target }
                    ?.slots?.any { it.content == WorkspaceContent.Launcher } == true
                if (wm.entry(id)?.content == WorkspaceContent.Launcher && existingLauncher) {
                    false
                } else {
                    wm.moveSlotToWorkspace(id, target)
                }
            },
            toggleInputMethod = { imActions += ShellAction.ToggleInputMethod },
            nextInputMethod = { imActions += ShellAction.NextInputMethod },
            toggleOnScreenKeyboard = { imActions += ShellAction.ToggleOnScreenKeyboard },
            toggleShortcutSheet = { shortcutSheetOpen = !shortcutSheetOpen },
            applets = applets,
            settings = settings,
            store = null,
            launcherSpec = launcherSpec,
            wallpaperSpec = wallpaperSpec,
        )
        val shellScope = TestShellScope(owner, wm = wm, windowsProvider = { slots }, shortcuts = binds.host)

        init {
            wm.sync(ids)
            wm.updateViewport(DpSize(1200.dp, 800.dp))
        }

        fun slot(id: WindowId): SlotId = requireNotNull(wm.slotId(id))

        fun focus(id: WindowId) {
            focused = id
            wm.focusSlot(slot(id), requestFocus = false)
        }

        /** Simulates the host's committed placement phase, separate from key dispatch. */
        fun frame(placedIds: Collection<SlotId> = workspaceRenderRecord(wm).slots) {
            val target = wm.consumeSlotFocusRequest(placedIds) ?: return
            when (wm.entry(target)?.content) {
                is WorkspaceContent.Window -> slots.single { wm.slotId(it.id) == target }.requestFocus()
                is WorkspaceContent.Applet, WorkspaceContent.Launcher -> {
                    rootFocusRequests += target
                    focused = null
                }
                null -> error("Placed slot no longer exists: $target")
            }
        }

        fun press(
            key: Key,
            meta: Boolean = false,
            alt: Boolean = false,
            shift: Boolean = false,
            ctrl: Boolean = false,
            commitFrame: Boolean = true,
        ): Boolean {
            val event = KeyEvent(
                key = key,
                type = KeyEventType.KeyDown,
                isMetaPressed = meta,
                isAltPressed = alt,
                isShiftPressed = shift,
                isCtrlPressed = ctrl,
            )
            val actionId = binds.matchActionId(event)
            val handled = actionId != null && binds.dispatchMatched(actionId, shellScope)
            if (commitFrame) frame()
            return handled
        }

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
        assertEquals(world.slot(b), world.wm.focusedSlot)
        // Down the stack, then back to the main column with Alt + arrow.
        assertTrue(world.press(Key.J, alt = true))
        assertEquals(world.slot(c), world.wm.focusedSlot)
        assertTrue(world.press(Key.DirectionLeft, alt = true))
        assertEquals(world.slot(a), world.wm.focusedSlot)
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
        assertEquals(world.slot(c), world.wm.focusedSlot)
        world.press(Key.DirectionRight, meta = true)
        assertEquals(world.slot(d), world.wm.focusedSlot)
        // No neighbour to the right of the last column: consumed, focus unchanged.
        assertTrue(world.press(Key.DirectionRight, meta = true))
        assertEquals(world.slot(d), world.wm.focusedSlot)
    }

    @Test
    fun shiftMoveSwapsTiledSlotsWithTheDirectionalNeighbour() {
        val world = World(listOf(a, b, c))
        world.focus(c)
        assertTrue(world.press(Key.H, meta = true, shift = true))
        assertEquals(listOf(c, b, a), world.wm.activeWindows())
        assertEquals(world.slot(c), world.wm.focusedSlot)
    }

    @Test
    fun digitsSwitchWorkspacesAndShiftDigitsSendTheFocusedSlot() {
        val world = World(listOf(a, b))
        world.focus(a)
        assertTrue(world.press(Key.Three, meta = true, shift = true))
        assertEquals(WorkspaceId(3), world.wm.workspaceOf(world.slot(a)))
        assertEquals(listOf(world.slot(a) to WorkspaceId(3)), world.moves)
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
        world.press(Key.C, meta = true)
        assertEquals(ActiveDrawer.Right, world.drawer)
        world.press(Key.Slash, alt = true)
        assertTrue(world.shortcutSheetOpen, "Mod+/ toggles the shortcut sheet")
        world.press(Key.Escape, meta = true)
        assertEquals(ActiveDrawer.None, world.drawer)
    }

    @Test
    fun nativeSlotActionsKeepWindowLifecycleAndLayoutBindings() {
        val world = World(listOf(a, b))
        world.focus(b)
        world.press(Key.M, meta = true)
        assertEquals(world.slot(b), world.wm.maximizedSlot)
        world.press(Key.F, meta = true)
        assertEquals(world.slot(b), world.wm.fullscreenSlot)
        assertNull(world.wm.maximizedSlot)
        // An exclusive slot owns the viewport: no spatial neighbour.
        world.press(Key.H, meta = true)
        assertEquals(world.slot(b), world.wm.focusedSlot)
        world.press(Key.Q, meta = true)
        assertEquals(listOf(b), world.closes)
        world.press(Key.Period, meta = true)
        assertEquals(LayoutKind.Bsp, world.wm.layout.kind)
        world.press(Key.Comma, meta = true)
        world.press(Key.Comma, meta = true)
        assertEquals(LayoutKind.Grid, world.wm.layout.kind)
    }

    @Test
    fun nativeFocusWaitsForTheTargetToBePlaced() {
        val world = World(listOf(a, b))
        world.focus(a)
        assertTrue(world.press(Key.L, meta = true, commitFrame = false))
        val target = world.slot(b)
        assertEquals(target, world.wm.focusedSlot)
        assertEquals(a, world.focused, "dispatch only queues the shared focus request")
        assertTrue(world.focusRequests.isEmpty())
        world.frame(listOf(world.slot(a)))
        assertEquals(target, world.wm.slotFocusRequest?.slotId)
        assertTrue(world.focusRequests.isEmpty(), "unplaced targets cannot receive native input")
        world.frame()
        assertEquals(listOf(b), world.focusRequests)
        assertEquals(b, world.focused)
        assertNull(world.wm.slotFocusRequest)
    }

    @Test
    fun keysWithoutModOrWithCtrlOrReleasesAreNotBindings() {
        val world = World(listOf(a, b))
        world.focus(a)
        assertFalse(world.press(Key.L))
        assertFalse(world.press(Key.L, meta = true, ctrl = true))
        assertFalse(world.press(Key.Spacebar, meta = true, shift = true))
        assertFalse(world.press(Key.Z, meta = true))
        assertNull(world.binds.matchActionId(KeyEvent(key = Key.L, type = KeyEventType.KeyUp, isMetaPressed = true)))
        assertEquals(world.slot(a), world.wm.focusedSlot)
    }

    @Test
    fun mixedSlotsShareDirectionalFocusAndReordering() {
        val world = World(listOf(a))
        val applet = requireNotNull(world.wm.addApplet(BrightnessApplet))
        val launcher = requireNotNull(world.wm.placeLauncher())
        world.focus(a)

        world.press(Key.L, meta = true)
        assertEquals(applet, world.wm.focusedSlot)
        world.press(Key.J, meta = true)
        assertEquals(launcher, world.wm.focusedSlot)
        assertEquals(listOf(applet, launcher), world.rootFocusRequests)
        assertTrue(world.focusRequests.isEmpty(), "shell slots never focus the old native client")

        world.press(Key.H, meta = true, shift = true)
        assertEquals(listOf(launcher, applet, world.slot(a)), world.wm.activeSlots())
        assertEquals(launcher, world.wm.focusedSlot)
        world.press(Key.L, alt = true)
        assertEquals(applet, world.wm.focusedSlot)
        world.press(Key.J, alt = true)
        assertEquals(world.slot(a), world.wm.focusedSlot)
        assertEquals(listOf(a), world.focusRequests)
    }

    @Test
    fun niriScrollsEachMixedSlotIntoView() {
        val world = World(listOf(a))
        requireNotNull(world.wm.addApplet(BrightnessApplet))
        requireNotNull(world.wm.placeLauncher())
        world.wm.selectLayout(LayoutKind.Niri)
        val order = world.wm.activeSlots()
        world.focus(a)
        for (target in order.drop(1)) {
            world.press(Key.L, meta = true)
            assertEquals(target, world.wm.focusedSlot)
            val layout = world.wm.layout as Layout.Niri
            val rect = niriRects(order.size, layout, world.wm.viewport, world.wm.windowGap)[order.indexOf(target)]
            assertTrue(rect.left >= 0.dp && rect.right <= world.wm.viewport.width)
        }
        assertTrue((world.wm.layout as Layout.Niri).firstVisible > 0, "the launcher participates in the scroll count")
        world.press(Key.H, meta = true, shift = true)
        assertEquals(listOf(order[0], order[2], order[1]), world.wm.activeSlots())
    }

    @Test
    fun maximizeAndFullscreenCommandsTargetEverySlot() {
        val world = World(listOf(a))
        val applet = requireNotNull(world.wm.addApplet(BrightnessApplet))
        val launcher = requireNotNull(world.wm.placeLauncher())
        world.wm.selectLayout(LayoutKind.MainSub)
        val ids = listOf(world.slot(a), applet, launcher)

        for (id in ids) {
            world.wm.focusSlot(id, requestFocus = false)
            world.press(Key.M, meta = true)
            assertEquals(id, world.wm.maximizedSlot)
            assertEquals(listOf(id), workspaceRenderRecord(world.wm).slots)
            world.press(Key.DirectionRight, meta = true, shift = true)
            assertEquals(ids, world.wm.activeSlots(), "exclusive movement must not reorder hidden normal slots")
            world.press(Key.F, meta = true)
            assertEquals(id, world.wm.fullscreenSlot)
            assertNull(world.wm.maximizedSlot)
            assertEquals(listOf(id), workspaceRenderRecord(world.wm).slots)
            world.press(Key.H, meta = true)
            assertEquals(id, world.wm.focusedSlot)
            world.press(Key.F, meta = true)
            assertNull(world.wm.fullscreenSlot)
            assertEquals(ids, world.wm.activeSlots())
        }
    }

    @Test
    fun shellSlotCloseAndMinimizeDoNotTargetStaleNativeFocus() {
        val world = World(listOf(a))
        val applet = requireNotNull(world.wm.addApplet(BrightnessApplet))
        val launcher = requireNotNull(world.wm.placeLauncher())
        world.focus(a)
        for (id in listOf(applet, launcher)) {
            world.wm.focusSlot(id, requestFocus = false)
            assertTrue(world.press(Key.N, meta = true))
            assertTrue(world.wm.minimized.isEmpty())
            assertTrue(world.press(Key.Q, meta = true))
            assertNull(world.wm.entry(id))
            assertTrue(world.closes.isEmpty(), "Close dispatches the selected slot, not the stale client focus")
        }
        assertEquals(listOf(applet, launcher), world.closedSlots)
        assertTrue(world.wm.entry(world.slot(a))?.content is WorkspaceContent.Window)
    }

    @Test
    fun workspaceShortcutUsesTheSharedAdmissionPolicyForLauncherConflicts() {
        val world = World(listOf(a), workspaces = 2)
        val launcher = requireNotNull(world.wm.placeLauncher())
        world.wm.activate(WorkspaceId(2))
        val otherLauncher = requireNotNull(world.wm.placeLauncher())
        world.wm.activate(WorkspaceId(1))
        world.wm.selectLayout(LayoutKind.Grid)
        world.wm.focusSlot(launcher, requestFocus = false)
        world.wm.setFullscreen(launcher, true)
        val before = world.wm.workspaces

        assertTrue(world.press(Key.Two, meta = true, shift = true))
        assertEquals(listOf(launcher to WorkspaceId(2)), world.moves)
        assertEquals(before, world.wm.workspaces)
        assertEquals(launcher, world.wm.focusedSlot)
        assertEquals(launcher, world.wm.fullscreenSlot)
        assertEquals(WorkspaceContent.Launcher, world.wm.entry(otherLauncher)?.content)
        assertTrue(world.press(Key.Six, meta = true, shift = true))
        assertEquals(listOf(launcher to WorkspaceId(2)), world.moves, "invalid workspace indices do not call the policy")
    }

    @Test
    fun commandsWithoutPublicFocusAreConsumedWithoutUsingNativeFocus() {
        val world = World(listOf(a))
        world.focused = a
        // The native focus event is stale: the window is no longer in the inventory, so the
        // active workspace has no available slot and therefore no focus owner.
        world.wm.sync(emptyList())
        assertNull(world.wm.focusedSlot)
        val before = world.wm.workspaces
        for (key in listOf(Key.N, Key.Q, Key.M, Key.F)) {
            assertTrue(world.press(key, meta = true))
        }
        assertTrue(world.press(Key.Two, meta = true, shift = true))
        assertTrue(world.press(Key.L, meta = true, shift = true))
        assertEquals(before, world.wm.workspaces)
        assertNull(world.wm.maximizedSlot)
        assertNull(world.wm.fullscreenSlot)
        assertTrue(world.wm.minimized.isEmpty())
        assertTrue(world.closes.isEmpty())
        assertTrue(world.closedSlots.isEmpty())
        assertTrue(world.moves.isEmpty())
    }

    @Test
    fun activeLayoutAndEnabledAppletKeybindsMutateStateThroughDslControllers() {
        val world = World(listOf(a, b, c))
        world.focus(a)

        // MainSub active layout shortcuts: grow (=), shrink (-), toggle split axis (\)
        assertEquals(Layout.MainSub(mainRatio = 0.6f, horizontal = true), world.wm.layout)
        assertTrue(world.press(Key.Equals, meta = true))
        assertEquals(0.65f, (world.wm.layout as Layout.MainSub).mainRatio, 0.001f)
        assertTrue(world.press(Key.Minus, alt = true))
        assertEquals(0.60f, (world.wm.layout as Layout.MainSub).mainRatio, 0.001f)
        assertTrue(world.press(Key.Backslash, meta = true))
        assertFalse((world.wm.layout as Layout.MainSub).horizontal)

        // Switch to BSP: Mod+\ flips focused split node, Mod+Shift+\ toggles root splitFirst
        world.wm.selectLayout(LayoutKind.Bsp)
        assertEquals(SplitAxis.Vertical, (world.wm.layout as Layout.Bsp).splitFirst)
        assertTrue(world.press(Key.Backslash, meta = true))
        assertTrue((world.wm.layout as Layout.Bsp).flippedNodes.isNotEmpty())
        assertTrue(world.press(Key.Backslash, meta = true, shift = true))
        assertEquals(SplitAxis.Horizontal, (world.wm.layout as Layout.Bsp).splitFirst)

        // Switch to Niri: Mod+= widens focused column width, Mod+] scrolls right
        world.wm.selectLayout(LayoutKind.Niri)
        assertEquals(0.5f, (world.wm.layout as Layout.Niri).columnWidthFraction, 0.001f)
        assertTrue(world.press(Key.Equals, meta = true))
        assertEquals(0.55f, (world.wm.layout as Layout.Niri).columnWidths[0] ?: 0f, 0.001f)
        assertTrue(world.press(Key.RightBracket, meta = true))
        assertEquals(1, (world.wm.layout as Layout.Niri).firstVisible)

        // Brightness applet shortcuts: BrightnessDown and Mod+B
        assertEquals(1f, world.shellScope.displayEffects.brightness, 0.001f)
        assertFalse(world.shellScope.displayEffects.nightLight)
        assertTrue(world.press(Key.BrightnessDown))
        assertEquals(0.9f, world.shellScope.displayEffects.brightness, 0.001f)
        assertTrue(world.press(Key.B, meta = true))
        assertTrue(world.shellScope.displayEffects.nightLight)

        // Disabling the Brightness applet stops consuming its shortcuts
        world.applets.setPlacement(BrightnessApplet, AppletPlacementConfig(enabled = false))
        assertFalse(world.press(Key.BrightnessDown))
        assertEquals(0.9f, world.shellScope.displayEffects.brightness, 0.001f)
        assertTrue(world.shellScope.displayEffects.nightLight, "disabling the control does not reset session effects")
    }

    @Test
    fun configurationFreeSuspendedAppletCommandUsesTheSessionAndDisableStopsNewTriggers() {
        val gate = CompletableDeferred<Unit>()
        var starts = 0
        val component = applet(label = "Session command", id = "test.keybind.session") {
            compact { _, _ -> }
            full { _, _ -> }
            keybinds {
                action("run", "Run session command", listOf(KeyChord(BindingKey.F12))) {
                    starts++
                    gate.await()
                    displayEffects.setBrightness(0.5f)
                }
            }
        }
        val world = World(emptyList(), registeredApplets = listOf(component))
        assertNull(component.preferencesSerializer)
        assertTrue(world.press(Key.F12))
        assertEquals(1, starts, "UNDISPATCHED starts the handler before returning")
        assertEquals(1f, world.shellScope.displayEffects.brightness)

        world.applets.setPlacement(component, AppletPlacementConfig(enabled = false))
        assertFalse(world.press(Key.F12), "activation is updated before any recomposition")
        gate.complete(Unit)
        assertEquals(0.5f, world.shellScope.displayEffects.brightness, "an already-started command can finish")
        assertEquals(1, starts)
        assertEquals(1f, World(emptyList()).shellScope.displayEffects.brightness, "a new session has fresh effects")
    }

    @Test
    fun selectedLauncherAndWallpaperCommandsExecuteWithLiveSettingsPreferences() {
        val selectedLauncher = launcher(
            id = "test-launcher",
            label = "Test launcher",
            serializer = LauncherState.serializer(),
            defaultPreferences = { LauncherState() },
        ) {
            content { _, _, _ -> }
            keybinds { preferences ->
                action("pins", "Toggle pinned apps", listOf(KeyChord(BindingKey.F11))) {
                    preferences.update { it.copy(showPinned = !it.showPinned) }
                }
            }
        }
        val selectedWallpaper = wallpaper(
            id = "test-wallpaper",
            label = "Test wallpaper",
            serializer = WallpaperPreferencesSerializer,
            defaultPreferences = { WallpaperPreferences() },
        ) {
            content { _, _, _ -> }
            keybinds { preferences ->
                action("next", "Next wallpaper", listOf(KeyChord(BindingKey.F12))) {
                    preferences.update { current ->
                        WallpaperPreferences(WallpaperKind.entries[(current.preset.ordinal + 1).mod(WallpaperKind.entries.size)])
                    }
                }
            }
        }
        val world = World(emptyList(), launcherSpec = selectedLauncher, wallpaperSpec = selectedWallpaper)
        val previousPins = world.settings.state.launcher.showPinned
        val previousWallpaper = world.settings.state.wallpaperKind
        assertTrue(world.press(Key.F11))
        assertEquals(!previousPins, world.settings.state.launcher.showPinned)
        assertTrue(world.press(Key.F11), "a bound command reads the current value rather than its initial snapshot")
        assertEquals(previousPins, world.settings.state.launcher.showPinned)
        assertTrue(world.press(Key.F12))
        assertEquals(
            WallpaperPreferences(WallpaperKind.entries[(previousWallpaper.preset.ordinal + 1).mod(WallpaperKind.entries.size)]),
            world.settings.state.wallpaperKind,
        )
    }

    @Test
    fun aMatchedCatalogEntryWithoutAnActualHandlerDoesNotConsumeTheKey() {
        val world = World(emptyList())
        val commands = keybinds(group = "Test") {
            action("missing.handler", "Missing handler", listOf(KeyChord(BindingKey.F12))) {
                error("No handler was supplied")
            }
        }
        val host = KeybindHost(commands.map { it.toEntry() }, null)
        val dispatcher = KeybindDispatcher(world.shellScope) { emptyMap() }
        val matched = host.matchActionId(KeyEvent(Key.F12, KeyEventType.KeyDown), emptySet(), null)
        assertEquals("missing.handler", matched)
        assertFalse(dispatcher.dispatchMatched(checkNotNull(matched)))
    }

    @Test
    fun inputMethodActionsUseCtrlSpaceDefaultsAndDispatchToTheImHost() {
        val world = World(emptyList())
        val entries = world.binds.host.entries.filter { it.group == "Input methods" }
        assertEquals(
            setOf("input-method.toggle", "input-method.next", "input-method.osk.toggle"),
            entries.map { it.id }.toSet(),
        )
        assertTrue(world.binds.host.chords("input-method.osk.toggle").isEmpty())
        assertTrue(world.press(Key.Spacebar, ctrl = true))
        assertTrue(world.press(Key.Spacebar, ctrl = true, shift = true))
        assertEquals(
            listOf(ShellAction.ToggleInputMethod, ShellAction.NextInputMethod),
            world.imActions,
        )
        // Mod+Space still owns the launcher and the OSK toggle ships unbound.
        assertTrue(world.press(Key.Spacebar, meta = true))
        assertTrue(world.launcherRaised)
        assertEquals(
            listOf(ShellAction.ToggleInputMethod, ShellAction.NextInputMethod),
            world.imActions,
        )
    }

    @Test
    fun suspendedLayoutCommandsCannotReadOrWriteAnotherWorkspace() {
        assertSuspendedLayoutTargetCancelled { wm.activate(WorkspaceId(2)) }
    }

    @Test
    fun suspendedLayoutCommandsCannotReadOrWriteADifferentLayoutKind() {
        assertSuspendedLayoutTargetCancelled { wm.selectLayout(LayoutKind.Bsp) }
    }

    private fun assertSuspendedLayoutTargetCancelled(invalidate: World.() -> Unit) {
        for (readAfterResume in listOf(true, false)) {
            val world = World(listOf(a))
            val controller = world.binds.layoutController(world.wm.activeWorkspaceId, LayoutKind.MainSub)
            val before = controller.state as Layout.MainSub
            val gate = CompletableDeferred<Unit>()
            var cancelled = false
            val commands = keybinds(group = "Suspended layout") {
                action("layout.suspended", "Suspended layout change", listOf(KeyChord(BindingKey.F12))) {
                    try {
                        gate.await()
                        if (readAfterResume) {
                            controller.state
                        } else {
                            controller.updateState(before.copy(mainRatio = 0.8f))
                        }
                    } catch (cancellation: CancellationException) {
                        cancelled = true
                        throw cancellation
                    }
                }
            }
            val host = KeybindHost(commands.map { it.toEntry() }, null)
            val handlers = commands.associateBy { it.id }
            val dispatcher = KeybindDispatcher(world.shellScope) { handlers }
            val matched = host.matchActionId(KeyEvent(Key.F12, KeyEventType.KeyDown), emptySet(), null)
            assertEquals("layout.suspended", matched)
            assertTrue(dispatcher.dispatchMatched(checkNotNull(matched)))
            world.invalidate()
            val workspacesAfterSwitch = world.wm.workspaces
            gate.complete(Unit)
            assertTrue(cancelled)
            assertEquals(workspacesAfterSwitch, world.wm.workspaces, "resuming cannot mutate any workspace")
        }
    }
}

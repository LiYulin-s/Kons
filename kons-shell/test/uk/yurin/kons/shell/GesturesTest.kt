package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.launcher.LauncherContext
import uk.yurin.kons.window.DragPhase
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode
import uk.yurin.kons.shell.applets.AppletSlotContent
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.LeftDrawer
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.interaction.SlotActionsMenu
import uk.yurin.kons.shell.interaction.SlotHandleDrag
import uk.yurin.kons.shell.interaction.onPressDragOrClick
import uk.yurin.kons.shell.interaction.slotDragHandle
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.window.WindowDecorator
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceId

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class GesturesTest {
    private var time = 0L
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterEach
    fun resetClock() {
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        time += 16
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, position: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type,
            position,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
        frame()
    }

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun findDescription(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == text } == true) return node
        return node.children.firstNotNullOfOrNull { findDescription(it, text) }
    }

    private fun fixtureHandle(
        idValue: Long = 1L,
        titleText: String = "Gesture fixture",
        onClose: () -> Unit = {},
    ): WindowHandle = object : WindowHandle {
        override val id = WindowId(idValue)
        override val title = titleText
        override val appId = "fixture"
        override val decoration = DecorationMode.None
        override val isFocused = true
        override val isMapped = true
        override val isAlive = true
        override val minSize = IntSize.Zero
        override val maxSize = IntSize.Zero
        override val contentGeometry = IntRect(0, 0, 640, 480)
        override val surfaces = emptyList<WindowSurface>()
        override fun requestFocus() = true
        override fun requestClose(): Boolean {
            onClose()
            return true
        }
    }

    @Composable
    private fun WindowActions(
        wm: WindowManagerState,
        id: SlotId,
        title: String,
        pinned: Boolean,
        onPinnedChange: (Boolean) -> Unit,
        modifier: Modifier = Modifier,
        onMove: SlotHandleDrag = { _, _, _ -> },
        onClose: () -> Unit = { wm.removeSlot(id) },
        onMinimize: (() -> Unit)? = null,
    ) {
        WindowDecorator(
            title = title,
            focused = wm.focusedSlot == id,
            maximized = wm.maximizedSlot == id,
            fullscreen = wm.fullscreenSlot == id,
            workspaceId = requireNotNull(wm.workspaceOf(id)),
            workspaces = wm.workspaces,
            pinned = pinned,
            onPinnedChange = onPinnedChange,
            onFocus = { wm.focusSlot(id) },
            onMove = onMove,
            onClose = onClose,
            onMaximizedChange = { wm.setMaximized(id, it) },
            onFullscreenChange = { wm.setFullscreen(id, it) },
            onMoveToWorkspace = { wm.moveSlotToWorkspace(id, it) },
            badge = { Text(title.take(1)) },
            onMinimize = onMinimize,
            modifier = modifier,
        )
    }

    @Composable
    private fun ContentActions(wm: WindowManagerState, id: SlotId, title: String) {
        SlotActionsMenu(
            title = title,
            maximized = wm.maximizedSlot == id,
            fullscreen = wm.fullscreenSlot == id,
            workspaceId = requireNotNull(wm.workspaceOf(id)),
            workspaces = wm.workspaces,
            onMaximizedChange = { wm.setMaximized(id, it) },
            onFullscreenChange = { wm.setFullscreen(id, it) },
            onMoveToWorkspace = { wm.moveSlotToWorkspace(id, it) },
        )
    }

    @Test
    fun movingTargetUsesSceneDeltasAndReleaseFlushesFinalMovement() {
        var origin by mutableStateOf(IntOffset(100, 100))
        var clicks = 0
        var starts = 0
        var ends = 0
        var cancels = 0
        val deltas = mutableListOf<Offset>()
        val scene = ImageComposeScene(600, 400) {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .offset { origin }
                        .size(200.dp)
                        .onPressDragOrClick(
                            onDragStart = { starts++ },
                            onDrag = { _, delta ->
                                deltas += delta
                                origin += IntOffset(delta.x.toInt(), delta.y.toInt())
                            },
                            onDragEnd = { ends++ },
                            onDragCancel = { cancels++ },
                            onClick = { clicks++ },
                        ),
                )
            }
        }
        try {
            scene.frame()
            scene.pointer(PointerEventType.Press, Offset(120f, 120f), true)
            scene.pointer(PointerEventType.Move, Offset(160f, 120f), true)
            scene.pointer(PointerEventType.Move, Offset(170f, 120f), true)
            scene.pointer(PointerEventType.Move, Offset(180f, 120f), true)
            scene.pointer(PointerEventType.Release, Offset(190f, 120f), false)
            assertEquals(listOf(Offset(10f, 0f), Offset(10f, 0f), Offset(10f, 0f)), deltas)
            assertEquals(IntOffset(130, 100), origin)
            assertEquals(1, starts)
            assertEquals(1, ends)
            assertEquals(0, cancels)
            assertEquals(0, clicks)
            scene.pointer(PointerEventType.Press, Offset(150f, 120f), true)
            scene.pointer(PointerEventType.Release, Offset(150f, 120f), false)
            assertEquals(1, clicks)
        } finally {
            scene.close()
        }
    }

    @Test
    fun cancellationOnlyNotifiesAfterDragStarts() {
        for (startDrag in listOf(false, true)) {
            var shown by mutableStateOf(true)
            var clicks = 0
            var cancels = 0
            var ends = 0
            val scene = ImageComposeScene(400, 300) {
                if (shown) {
                    Box(
                        Modifier.size(200.dp).onPressDragOrClick(
                            onDragCancel = { cancels++ },
                            onDragEnd = { ends++ },
                            onClick = { clicks++ },
                        ),
                    )
                }
            }
            try {
                scene.frame()
                scene.pointer(PointerEventType.Press, Offset(20f, 20f), true)
                if (startDrag) scene.pointer(PointerEventType.Move, Offset(70f, 20f), true)
                shown = false
                scene.frame()
                assertEquals(if (startDrag) 1 else 0, cancels)
                assertEquals(0, ends)
                assertEquals(0, clicks)
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun callbacksUpdateWithoutRestartingAnActiveGesture() {
        var generation by mutableStateOf(0)
        val updates = mutableListOf<Int>()
        val scene = ImageComposeScene(400, 300) {
            val current = generation
            Box(Modifier.size(200.dp).onPressDragOrClick(onDrag = { _, _ -> updates += current }, onClick = {}))
        }
        try {
            scene.frame()
            scene.pointer(PointerEventType.Press, Offset(20f, 20f), true)
            scene.pointer(PointerEventType.Move, Offset(70f, 20f), true)
            generation = 1
            scene.frame()
            scene.pointer(PointerEventType.Move, Offset(80f, 20f), true)
            scene.pointer(PointerEventType.Release, Offset(80f, 20f), false)
            assertEquals(listOf(1), updates)
        } finally {
            scene.close()
        }
    }

    @Test
    fun draggingAWindowRowToTheTopEdgeExpandsTheTopBarAsDropTarget() {
        val id = WindowId(1)
        val handle = fixtureHandle(1L)
        val wm = WindowManagerState(2)
        wm.sync(listOf(id))
        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Grid)
        wm.activate(WorkspaceId(1))
        val drag = ShellDragState()
        val applets = AppletHost(BuiltInApplets, null)
        var activeDrawer by mutableStateOf(ActiveDrawer.Left)
        val windows = listOf(windowSlot(handle))
        val scene = testShellScene(1000, 700, TestShellScope(owner, wm, windowsProvider = { windows })) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    LeftDrawer(
                        open = activeDrawer == ActiveDrawer.Left,
                        wm = wm,
                        windows = windows,
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onOpen = { activeDrawer = ActiveDrawer.Left },
                        onClose = { activeDrawer = ActiveDrawer.None },
                        onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                    )
                    TopBar(
                        expanded = activeDrawer == ActiveDrawer.Top,
                        wm = wm,
                        windows = windows,
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded ->
                            activeDrawer = if (expanded) ActiveDrawer.Top else ActiveDrawer.None
                        },
                        onLauncher = {},
                        onExit = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            repeat(20) { scene.frame() }
            val source = requireNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "Gesture fixture")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, source, true)
            scene.pointer(PointerEventType.Move, source + Offset(0f, -40f), true)
            scene.pointer(PointerEventType.Move, Offset(source.x, 20f), true)
            assertEquals(ActiveDrawer.Top, activeDrawer)
            repeat(25) { scene.frame() }
            val target = requireNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "Workspace 2")).boundsInRoot.center
            scene.pointer(PointerEventType.Move, target, true)
            assertEquals(WorkspaceId(2), drag.target)
            scene.pointer(PointerEventType.Release, target, false)
            assertEquals(WorkspaceId(2), wm.workspaceOf(requireNotNull(wm.slotId(id))))
            assertEquals(Layout.Grid, wm.workspaces.single { it.id == WorkspaceId(2) }.layout)
            assertNull(drag.payload)
            // Opened by the drag, so it closes again when the drag ends.
            assertEquals(ActiveDrawer.None, activeDrawer)
        } finally {
            scene.close()
        }
    }

    @Test
    fun edgeSwipeOpensLeftDrawerAndTopBarSheetSwitchesLayout() {
        val wm = WindowManagerState(2)
        val drag = ShellDragState()
        val applets = AppletHost(BuiltInApplets, null)
        var activeDrawer by mutableStateOf(ActiveDrawer.None)
        val scene = testShellScene(800, 600, TestShellScope(owner, wm)) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    LeftDrawer(
                        open = activeDrawer == ActiveDrawer.Left,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onOpen = { activeDrawer = ActiveDrawer.Left },
                        onClose = { activeDrawer = ActiveDrawer.None },
                        onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                    )
                    TopBar(
                        expanded = activeDrawer == ActiveDrawer.Top,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded ->
                            activeDrawer = if (expanded) ActiveDrawer.Top else ActiveDrawer.None
                        },
                        onLauncher = {},
                        onExit = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            // Left-edge rightward drag opens LeftDrawer (post-slop deltas only)
            scene.pointer(PointerEventType.Press, Offset(2f, 300f), true)
            scene.pointer(PointerEventType.Move, Offset(30f, 300f), true)
            scene.pointer(PointerEventType.Move, Offset(60f, 300f), true)
            scene.pointer(PointerEventType.Move, Offset(90f, 300f), true)
            scene.pointer(PointerEventType.Release, Offset(90f, 300f), false)
            assertEquals(ActiveDrawer.Left, activeDrawer)

            // Close, then drag the topbar down to reveal the workspace sheet
            activeDrawer = ActiveDrawer.None
            scene.frame()
            scene.pointer(PointerEventType.Press, Offset(400f, 2f), true)
            scene.pointer(PointerEventType.Move, Offset(400f, 30f), true)
            scene.pointer(PointerEventType.Move, Offset(400f, 60f), true)
            scene.pointer(PointerEventType.Move, Offset(400f, 90f), true)
            scene.pointer(PointerEventType.Release, Offset(400f, 90f), false)
            assertEquals(ActiveDrawer.Top, activeDrawer)

            // Wait for AnimatedVisibility enter and pick "Niri" in the layout segmented buttons
            repeat(25) { scene.frame() }
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val niriChip = requireNotNull(findText(root, "Niri")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, niriChip, true)
            scene.pointer(PointerEventType.Release, niriChip, false)
            assertEquals(LayoutKind.Niri, wm.layout.kind)
        } finally {
            scene.close()
        }
    }

    @Test
    fun gripHandleExpandsCardOnHoverAndCardActionsReachTheModel() {
        var closeCount = 0
        val handle = fixtureHandle(1L, titleText = "Terminal", onClose = { closeCount++ })
        val wm = WindowManagerState(2)
        wm.sync(listOf(handle.id))
        val slotId = requireNotNull(wm.slotId(handle.id))
        var pinned by mutableStateOf(false)
        val scene = testShellScene(500, 420, TestShellScope(owner, wm, windowsProvider = { listOf(windowSlot(handle)) })) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    WindowActions(
                        wm = wm,
                        id = slotId,
                        title = handle.title,
                        pinned = pinned,
                        onPinnedChange = { pinned = it },
                        onClose = { handle.requestClose() },
                        onMinimize = { wm.minimize(handle.id) },
                        modifier = Modifier.align(Alignment.TopCenter).offset(y = 8.dp),
                    )
                }
            }
        }
        try {
            scene.frame()
            // Collapsed: only the grip; no card content.
            assertNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "Terminal"))

            // Hovering the grip (64×16dp hit target at y=8..24) expands the card.
            scene.pointer(PointerEventType.Enter, Offset(250f, 15f), false)
            scene.pointer(PointerEventType.Move, Offset(250f, 15f), false)
            repeat(20) { scene.frame() }
            val expanded = scene.semanticsOwners.single().rootSemanticsNode
            assertTrue(findText(expanded, "Terminal") != null)
            assertTrue(findText(expanded, "Workspace 2") != null)

            // A workspace chip moves the slot and unpins the card.
            pinned = true
            scene.frame()
            val chip = requireNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "Workspace 2")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, chip, true)
            scene.pointer(PointerEventType.Release, chip, false)
            assertEquals(WorkspaceId(2), wm.workspaceOf(slotId))
            assertEquals(false, pinned)

            // The button group's toggle maximizes; the close icon asks the client to close.
            pinned = true
            repeat(20) { scene.frame() }
            val maximize = requireNotNull(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Maximize")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, maximize, true)
            scene.pointer(PointerEventType.Release, maximize, false)
            assertEquals(slotId, wm.maximizedSlot)
            repeat(5) { scene.frame() }
            assertTrue(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Restore") != null)
            val minimize = requireNotNull(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Minimize")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, minimize, true)
            scene.pointer(PointerEventType.Release, minimize, false)
            assertTrue(handle.id in wm.minimized)
            assertNull(wm.maximizedSlot)
            wm.restore(handle.id)
            pinned = true
            repeat(20) { scene.frame() }
            val close = requireNotNull(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Close window")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, close, true)
            scene.pointer(PointerEventType.Release, close, false)
            assertEquals(1, closeCount)
        } finally {
            scene.close()
        }
    }

    private fun ImageComposeScene.pressKey(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        frame()
    }

    @Test
    fun leftDrawerKeyboardUsesWindowIdentityAndChildButtonsOwnEnter() {
        val first = fixtureHandle(1L, titleText = "First")
        val second = fixtureHandle(2L, titleText = "Second")
        val wm = WindowManagerState(2)
        wm.sync(listOf(first.id, second.id))
        var closeCalls = 0
        var windows by mutableStateOf(listOf(windowSlot(first), windowSlot(second)))
        val applets = AppletHost(BuiltInApplets, null)
        val scene = testShellScene(1000, 700, TestShellScope(owner, wm, windowsProvider = { windows })) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    LeftDrawer(
                        open = true,
                        wm = wm,
                        windows = windows,
                        applets = applets,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onOpen = {},
                        onClose = { closeCalls++ },
                        onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                    )
                }
            }
        }
        try {
            repeat(10) { scene.frame() }
            scene.pressKey(Key.DirectionDown)
            scene.pressKey(Key.Enter)
            assertEquals(wm.slotId(second.id), wm.slotFocusRequest?.slotId, "Enter activates the focused row")
            assertEquals(1, closeCalls)

            // Reordering keeps the keyboard target on the same window identity.
            wm.clearSlotFocusRequest()
            windows = listOf(windowSlot(second), windowSlot(first))
            scene.frame()
            scene.pressKey(Key.Enter)
            assertEquals(wm.slotId(second.id), wm.slotFocusRequest?.slotId, "a moved row keeps its identity")

            // A focused window's close button owns Enter; the row must not also activate.
            wm.clearSlotFocusRequest()
            repeat(10) { scene.frame() }
            scene.pressKey(Key.Tab)
            scene.pressKey(Key.Enter)
            assertEquals(2, closeCalls, "Enter on the close button closes its window")
            assertNull(wm.slotFocusRequest, "closing a window must not activate the list selection")
        } finally {
            scene.close()
        }
    }

    @Test
    fun leftDrawerGalleryPlacesEnabledAppletsOnClick() {
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets, null)
        var placedKind: uk.yurin.kons.applet.AppletSpec<*>? = null
        var placedWorkspace: WorkspaceId? = null
        val scene = testShellScene(500, 700, TestShellScope(owner, wm)) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    LeftDrawer(
                        open = true,
                        wm = wm,
                        windows = emptyList(),
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onOpen = {},
                        onClose = {},
                        onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                        applets = applets,
                        onPlaceApplet = { kind, workspace ->
                            placedKind = kind
                            placedWorkspace = workspace
                        },
                    )
                }
            }
        }
        try {
            repeat(5) { scene.frame() }
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val chip = requireNotNull(findText(root, "Brightness"))
            scene.pointer(PointerEventType.Press, chip.boundsInRoot.center, true)
            scene.pointer(PointerEventType.Release, chip.boundsInRoot.center, false)
            assertEquals(BrightnessApplet, placedKind)
            assertNull(placedWorkspace, "a click places into the active workspace")
        } finally {
            scene.close()
        }
    }

    @Test
    fun appletTitleUsesSharedDragAdapterAndReportsRootCoordinatesAndEveryPhase() {
        val wm = WindowManagerState(1)
        val id = requireNotNull(wm.addApplet(BrightnessApplet))
        val events = mutableListOf<Triple<DragPhase, Offset, Offset>>()
        var opened = 0
        val applets = AppletHost(BuiltInApplets, null)
        val scene = testShellScene(420, 320, TestShellScope(owner, wm)) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    AppletSlotContent(
                        kind = BrightnessApplet,
                        applets = applets,
                        dragHandle = Modifier.slotDragHandle(
                            onFocus = { wm.focusSlot(id) },
                            onMove = { phase, delta, root -> events += Triple(phase, delta, root) },
                            onClickLabel = "Move Brightness",
                            onClick = { opened++ },
                        ),
                        onOpen = { opened++ },
                        onRemove = { wm.removeSlot(id) },
                        actions = { ContentActions(wm, id, "Brightness") },
                        modifier = Modifier.align(Alignment.TopCenter).offset(y = 80.dp).size(360.dp, 220.dp),
                    ) { modifier ->
                        applets.RenderFull(BrightnessApplet, modifier)
                    }
                }
            }
        }
        try {
            scene.frame()
            val title = requireNotNull(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Move Brightness"))
            val start = title.boundsInRoot.center
            scene.pointer(PointerEventType.Press, start, true)
            scene.pointer(PointerEventType.Move, start + Offset(0f, 40f), true)
            scene.pointer(PointerEventType.Move, start + Offset(12f, 50f), true)
            scene.pointer(PointerEventType.Release, start + Offset(18f, 54f), false)
            assertEquals(
                listOf(DragPhase.Start, DragPhase.Update, DragPhase.Update, DragPhase.End),
                events.map { it.first },
            )
            assertEquals(start + Offset(0f, 40f), events.first().third)
            assertEquals(listOf(Offset(12f, 10f), Offset(6f, 4f)), events.filter { it.first == DragPhase.Update }.map { it.second })
            assertEquals(start + Offset(18f, 54f), events[2].third)
            assertEquals(id, wm.focusedSlot)
            assertEquals(0, opened, "a title drag must not also open configuration")
        } finally {
            scene.close()
        }
    }

    @Test
    fun appletKeepsItsOwnTitleConfigureRemoveAndSharedReorderActions() {
        val wm = WindowManagerState(1)
        val first = requireNotNull(wm.addApplet(BrightnessApplet))
        val second = requireNotNull(wm.addApplet(BrightnessApplet))
        var configured = 0
        val applets = AppletHost(BuiltInApplets, null)
        val scene = testShellScene(420, 420, TestShellScope(owner, wm)) {
            MaterialTheme {
                AppletSlotContent(
                    kind = BrightnessApplet,
                    applets = applets,
                    dragHandle = Modifier
                        .slotDragHandle(
                            onFocus = { wm.focusSlot(first) },
                            onMove = { _, _, _ -> },
                            onClickLabel = "Move Brightness",
                            onClick = { configured++ },
                        )
                        .semantics {
                            customActions = listOf(
                                CustomAccessibilityAction("Move earlier") { wm.moveSlotInOrder(first, -1) },
                                CustomAccessibilityAction("Move later") { wm.moveSlotInOrder(first, 1) },
                            )
                        },
                    onOpen = { configured++ },
                    onRemove = { wm.removeSlot(first) },
                    actions = { ContentActions(wm, first, "Brightness") },
                ) { modifier ->
                    applets.RenderFull(BrightnessApplet, modifier)
                }
            }
        }
        try {
            scene.frame()
            val root = scene.semanticsOwners.single().rootSemanticsNode
            assertNull(findDescription(root, "Window actions for Brightness"), "applets have no floating window grip")
            val title = requireNotNull(findDescription(root, "Move Brightness"))
            scene.pointer(PointerEventType.Press, title.boundsInRoot.center, true)
            scene.pointer(PointerEventType.Release, title.boundsInRoot.center, false)
            assertEquals(1, configured, "the original applet title still opens its configuration")
            val configure = requireNotNull(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Configure Brightness"))
            scene.pointer(PointerEventType.Press, configure.boundsInRoot.center, true)
            scene.pointer(PointerEventType.Release, configure.boundsInRoot.center, false)
            assertEquals(2, configured, "the explicit configuration button remains visible without a menu")

            val actions = scene.semanticsOwners.flatMap { findAllCustomActions(it.rootSemanticsNode).flatten() }
            assertTrue(requireNotNull(actions.firstOrNull { it.label == "Move later" }).action())
            assertEquals(listOf(second, first), wm.activeSlots())
            assertTrue(requireNotNull(actions.firstOrNull { it.label == "Move earlier" }).action())
            assertEquals(listOf(first, second), wm.activeSlots())
        } finally {
            scene.close()
        }
    }

    @Test
    fun appletAndLauncherOwnHeadersOfferSharedModesAndWorkspaceMovesWithoutWindowChrome() {
        for (launcher in listOf(false, true)) {
            val wm = WindowManagerState(2)
            val id = requireNotNull(if (launcher) wm.placeLauncher() else wm.addApplet(BrightnessApplet))
            val title = if (launcher) "Launcher" else "Brightness"
            val applets = AppletHost(BuiltInApplets, null)
            val scene = testShellScene(640, 420, TestShellScope(owner, wm)) {
                val searchFocus = remember { FocusRequester() }
                MaterialTheme {
                    if (wm.entry(id) != null) {
                        if (launcher) {
                            Launcher.Content(
                                state = LauncherState(),
                                context = LauncherContext(
                                    searchFocusRequester = searchFocus,
                                    onSelect = {},
                                    onDismiss = { wm.removeSlot(id) },
                                    dragHandle = Modifier.slotDragHandle(
                                        onFocus = { wm.focusSlot(id) },
                                        onMove = { _, _, _ -> },
                                        onClickLabel = "Move launcher",
                                        onClick = { searchFocus.requestFocus() },
                                    ),
                                    actions = { ContentActions(wm, id, title) },
                                ),
                            )
                        } else {
                            AppletSlotContent(
                                kind = BrightnessApplet,
                                applets = applets,
                                dragHandle = Modifier.slotDragHandle(
                                    onFocus = { wm.focusSlot(id) },
                                    onMove = { _, _, _ -> },
                                ),
                                onOpen = {},
                                onRemove = { wm.removeSlot(id) },
                                actions = { ContentActions(wm, id, title) },
                            ) { modifier -> applets.RenderFull(BrightnessApplet, modifier) }
                        }
                    }
                }
            }
            try {
                scene.frame()
                fun description(label: String) =
                    scene.semanticsOwners.firstNotNullOfOrNull { findDescription(it.rootSemanticsNode, label) }
                fun clickDescription(label: String) {
                    val node = requireNotNull(description(label))
                    scene.pointer(PointerEventType.Press, node.boundsInRoot.center, true)
                    scene.pointer(PointerEventType.Release, node.boundsInRoot.center, false)
                }
                fun choose(label: String) {
                    clickDescription("$title actions")
                    repeat(20) { scene.frame() }
                    assertNull(description("Minimize"), "non-window menus have no native minimize action")
                    assertNull(description("Close window"), "close stays in the content's own header")
                    val item = requireNotNull(
                        scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, label) },
                    )
                    scene.pointer(PointerEventType.Press, item.boundsInRoot.center, true)
                    scene.pointer(PointerEventType.Release, item.boundsInRoot.center, false)
                    repeat(20) { scene.frame() }
                }
                assertNull(description("Window actions for $title"), "non-window content has no floating grip")
                assertTrue(description(if (launcher) "Move launcher" else "Move Brightness") != null)
                assertEquals(!launcher, description("Configure Brightness") != null)
                choose("Maximize")
                assertEquals(id, wm.maximizedSlot)
                choose("Restore")
                assertNull(wm.maximizedSlot)
                choose("Fullscreen")
                assertEquals(id, wm.fullscreenSlot)
                choose("Exit fullscreen")
                assertNull(wm.fullscreenSlot)
                choose("Fullscreen")
                choose("Move to Workspace 2")
                assertEquals(WorkspaceId(2), wm.workspaceOf(id))
                assertEquals(id, wm.fullscreenSlot)

                clickDescription(if (launcher) "Close launcher" else "Remove Brightness")
                assertNull(wm.entry(id))
                assertNull(wm.fullscreenSlot)
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun gripIsKeyboardActivatableWithoutHover() {
        val wm = WindowManagerState(1)
        val handle = fixtureHandle(titleText = "Terminal")
        wm.sync(listOf(handle.id))
        val id = requireNotNull(wm.slotId(handle.id))
        var pinned by mutableStateOf(false)
        val scene = testShellScene(500, 420, TestShellScope(owner, wm, windowsProvider = { listOf(windowSlot(handle)) })) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    WindowActions(
                        wm = wm,
                        id = id,
                        title = handle.title,
                        pinned = pinned,
                        onPinnedChange = { pinned = it },
                        modifier = Modifier.align(Alignment.TopCenter).offset(y = 8.dp),
                    )
                }
            }
        }
        try {
            scene.frame()
            scene.pressKey(Key.Tab)
            scene.pressKey(Key.Enter)
            assertTrue(pinned, "Enter on the focused grip opens the actions card")
        } finally {
            scene.close()
        }
    }

    private fun findAllCustomActions(node: SemanticsNode): List<List<androidx.compose.ui.semantics.CustomAccessibilityAction>> {
        val out = mutableListOf<List<androidx.compose.ui.semantics.CustomAccessibilityAction>>()
        node.config.getOrNull(SemanticsActions.CustomActions)?.let { out += it }
        node.children.forEach { out += findAllCustomActions(it) }
        return out
    }

    @Test
    fun clickingTheGripTogglesThePinnedCard() {
        val wm = WindowManagerState(1)
        val handle = fixtureHandle(titleText = "Terminal")
        wm.sync(listOf(handle.id))
        val id = requireNotNull(wm.slotId(handle.id))
        var pinned by mutableStateOf(false)
        val scene = testShellScene(500, 420, TestShellScope(owner, wm, windowsProvider = { listOf(windowSlot(handle)) })) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    WindowActions(
                        wm = wm,
                        id = id,
                        title = handle.title,
                        pinned = pinned,
                        onPinnedChange = { pinned = it },
                        modifier = Modifier.align(Alignment.TopCenter).offset(y = 8.dp),
                    )
                }
            }
        }
        try {
            scene.frame()
            scene.pointer(PointerEventType.Press, Offset(250f, 15f), true)
            scene.pointer(PointerEventType.Release, Offset(250f, 15f), false)
            assertTrue(pinned)
            scene.pointer(PointerEventType.Press, Offset(250f, 15f), true)
            scene.pointer(PointerEventType.Release, Offset(250f, 15f), false)
            assertEquals(false, pinned)
        } finally {
            scene.close()
        }
    }
}

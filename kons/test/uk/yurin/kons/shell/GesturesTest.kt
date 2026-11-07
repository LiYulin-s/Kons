package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode

@OptIn(ExperimentalComposeUiApi::class)
class GesturesTest {
    private var time = 0L

    @AfterEach
    fun resetClock() {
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
        wm.selectLayout(LayoutKind.Float)
        wm.activate(WorkspaceId(1))
        val drag = ShellDragState()
        val applets = AppletHost(null)
        val catalog = AppCatalog(scanner = { emptyList() }, store = null)
        var activeDrawer by mutableStateOf(ActiveDrawer.Left)
        val windows = listOf(windowSlot(handle))
        val scene = ImageComposeScene(1000, 700) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    LeftDrawer(
                        open = activeDrawer == ActiveDrawer.Left,
                        wm = wm,
                        windows = windows,
                        drag = drag,
                        reduceTransparency = false,
                        onOpen = { activeDrawer = ActiveDrawer.Left },
                        onClose = { activeDrawer = ActiveDrawer.None },
                    )
                    TopBar(
                        expanded = activeDrawer == ActiveDrawer.Top,
                        wm = wm,
                        windows = windows,
                        applets = applets,
                        catalog = catalog,
                        iconLoader = null,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded ->
                            activeDrawer = if (expanded) ActiveDrawer.Top else ActiveDrawer.None
                        },
                        onOpenApplet = {},
                        onLaunchApp = {},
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
            assertEquals(WorkspaceId(2), wm.workspaceOf(id))
            assertEquals(Layout.Float, wm.workspaces.single { it.id == WorkspaceId(2) }.layout)
            assertNull(drag.windowId)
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
        val applets = AppletHost(null)
        val catalog = AppCatalog(scanner = { emptyList() }, store = null)
        var activeDrawer by mutableStateOf(ActiveDrawer.None)
        val scene = ImageComposeScene(800, 600) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    LeftDrawer(
                        open = activeDrawer == ActiveDrawer.Left,
                        wm = wm,
                        windows = emptyList(),
                        drag = drag,
                        reduceTransparency = false,
                        onOpen = { activeDrawer = ActiveDrawer.Left },
                        onClose = { activeDrawer = ActiveDrawer.None },
                    )
                    TopBar(
                        expanded = activeDrawer == ActiveDrawer.Top,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        catalog = catalog,
                        iconLoader = null,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded ->
                            activeDrawer = if (expanded) ActiveDrawer.Top else ActiveDrawer.None
                        },
                        onOpenApplet = {},
                        onLaunchApp = {},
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
        var pinned by mutableStateOf(false)
        val scene = ImageComposeScene(500, 420) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    WindowDecorator(
                        window = windowSlot(handle),
                        wm = wm,
                        pinned = pinned,
                        onPinnedChange = { pinned = it },
                        onMove = { _, _, _ -> },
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

            // A workspace chip moves the window and unpins the card.
            pinned = true
            scene.frame()
            val chip = requireNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "Workspace 2")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, chip, true)
            scene.pointer(PointerEventType.Release, chip, false)
            assertEquals(WorkspaceId(2), wm.workspaceOf(handle.id))
            assertEquals(false, pinned)

            // The button group's toggle maximizes; the close icon asks the client to close.
            pinned = true
            repeat(20) { scene.frame() }
            val maximize = requireNotNull(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Maximize")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, maximize, true)
            scene.pointer(PointerEventType.Release, maximize, false)
            assertEquals(handle.id, wm.maximizedWindow)
            repeat(5) { scene.frame() }
            assertTrue(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Restore") != null)
            val close = requireNotNull(findDescription(scene.semanticsOwners.single().rootSemanticsNode, "Close window")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, close, true)
            scene.pointer(PointerEventType.Release, close, false)
            assertEquals(1, closeCount)
        } finally {
            scene.close()
        }
    }

    @Test
    fun clickingTheGripTogglesThePinnedCard() {
        val handle = fixtureHandle(1L)
        val wm = WindowManagerState(1)
        wm.sync(listOf(handle.id))
        var pinned by mutableStateOf(false)
        val scene = ImageComposeScene(500, 420) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    WindowDecorator(
                        window = windowSlot(handle),
                        wm = wm,
                        pinned = pinned,
                        onPinnedChange = { pinned = it },
                        onMove = { _, _, _ -> },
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

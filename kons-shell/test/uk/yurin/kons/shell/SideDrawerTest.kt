package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.chrome.LeftDrawer
import uk.yurin.kons.shell.chrome.MorphingLeftDrawer
import uk.yurin.kons.shell.chrome.computeGalleryRows
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.interaction.onPressDragOrClick
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class, ExperimentalMaterial3ExpressiveApi::class)
class SideDrawerTest {
    private var time = 0L
    private val owner = CoroutineScope(SceneDispatcher + SupervisorJob())

    @AfterEach
    fun resetClock() {
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        time += 16
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.awaitFrame(label: String, predicate: () -> Boolean) {
        repeat(120) {
            frame()
            if (predicate()) return
        }
        throw AssertionError("Timed out waiting for $label after 120 frames")
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, at: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type,
            at,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
        frame()
    }

    private fun ImageComposeScene.click(at: Offset) {
        pointer(PointerEventType.Press, at, true)
        pointer(PointerEventType.Release, at, false)
    }

    private fun ImageComposeScene.pressKey(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        frame()
    }

    private fun SemanticsNode.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun ImageComposeScene.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.find(predicate) }

    private fun ImageComposeScene.tag(tag: String): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    private fun ImageComposeScene.text(text: String): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.Text)?.any { run -> run.text == text } == true }

    private fun ImageComposeScene.focused(): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.Focused) == true }

    private fun compactRect(height: Int = 700): Rect =
        Rect(0f, (height - 64) / 2f, 5f, (height + 64) / 2f)

    private fun expandedRect(width: Int = 900, height: Int = 700): Rect {
        val panelWidth = minOf(336, width - 24)
        return Rect(12f, 12f, 12f + panelWidth, height - 12f)
    }

    private fun ImageComposeScene.awaitSurface(bounds: Rect) {
        awaitFrame("left drawer bounds $bounds") { tag("left-drawer-surface")?.boundsInRoot == bounds }
    }

    @Test
    fun morphReversesWithPersistentFullSizeContentAndClosingReleasesTheDesktop() {
        var open by mutableStateOf(false)
        var interactive = false
        var mounted = 0
        var disposed = 0
        var desktopClicks = 0
        var controlClicks = 0
        val contentSizes = mutableSetOf<IntSize>()
        val scene = ImageComposeScene(900, 700) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().onPressDragOrClick(onClick = { desktopClicks++ }))
                    MorphingLeftDrawer(
                        open = open,
                        panelWidth = 336.dp,
                        reduceTransparency = false,
                        openLabel = "Open fixture",
                        closeLabel = "Close fixture",
                        onOpen = { open = true },
                        onClose = { open = false },
                    ) { enabled ->
                        SideEffect { interactive = enabled }
                        val identity = remember { Any() }
                        DisposableEffect(identity) {
                            mounted++
                            onDispose { disposed++ }
                        }
                        Box(Modifier.fillMaxSize().onSizeChanged { contentSizes += it }) {
                            Button(
                                onClick = { controlClicks++ },
                                modifier = Modifier.align(Alignment.Center).testTag("drawer-control"),
                            ) { Text("Drawer control") }
                        }
                    }
                }
            }
        }
        try {
            scene.frame()
            assertEquals(compactRect(), scene.tag("left-drawer-surface")?.boundsInRoot)
            assertNull(scene.tag("drawer-control"))
            assertFalse(interactive)
            scene.click(Offset(2f, 350f))
            assertTrue(open)
            scene.awaitFrame("left partial opening") {
                val width = scene.tag("left-drawer-surface")?.boundsInRoot?.width ?: return@awaitFrame false
                width > 336 * 0.3f && width < 336 * 0.8f
            }
            open = false
            scene.frame()
            val reversed = requireNotNull(scene.tag("left-drawer-surface")).boundsInRoot
            assertTrue(reversed.width > 5f, "reversal retains the current geometry instead of snapping closed")
            assertNull(scene.tag("drawer-control"), "closing intent gates input before the surface finishes moving")
            open = true
            scene.awaitSurface(expandedRect())
            scene.awaitFrame("left interactive controls") { interactive && scene.tag("drawer-control") != null }
            assertEquals(1, mounted, "morphing and reversal retain the content composition")
            assertEquals(0, disposed)
            assertEquals(setOf(IntSize(336 - 12, 676)), contentSizes)

            val control = requireNotNull(scene.tag("drawer-control")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, control, true)
            open = false
            scene.frame()
            assertNull(scene.tag("drawer-control"))
            scene.pointer(PointerEventType.Release, control, false)
            scene.pressKey(Key.Enter)
            assertEquals(0, controlClicks, "neither a held press nor focus may activate after closing")
            scene.awaitSurface(compactRect())
            scene.click(control)
            assertEquals(1, desktopClicks, "the closed surface and fading scrim leave no full-screen input plane")
            assertEquals(1, mounted)
            assertEquals(0, disposed)
        } finally {
            scene.close()
        }
    }

    @Test
    fun edgeInwardSwipeAndInnerGripClickOrOutwardSwipeWorkOnLeftSide() {
        var open by mutableStateOf(false)
        val scene = ImageComposeScene(900, 700) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                MorphingLeftDrawer(
                    open = open,
                    panelWidth = 336.dp,
                    reduceTransparency = true,
                    openLabel = "Open fixture",
                    closeLabel = "Close fixture",
                    onOpen = { open = true },
                    onClose = { open = false },
                ) { Box(Modifier.fillMaxSize()) }
            }
        }
        fun grip(): Offset {
            val bounds = requireNotNull(scene.tag("left-drawer-surface")).boundsInRoot
            return Offset(bounds.right - 6, bounds.center.y)
        }
        try {
            scene.frame()
            val edgePoint = Offset(2f, 350f)
            scene.pointer(PointerEventType.Press, edgePoint, true)
            scene.pointer(PointerEventType.Move, edgePoint + Offset(40f, 0f), true)
            scene.pointer(PointerEventType.Move, edgePoint + Offset(80f, 0f), true)
            scene.pointer(PointerEventType.Release, edgePoint + Offset(80f, 0f), false)
            assertTrue(open)
            scene.awaitSurface(expandedRect())
            scene.click(grip())
            assertFalse(open)
            scene.awaitSurface(compactRect())
            scene.awaitFrame("edge opener returns after all closing motion") {
                scene.find { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Open fixture" } != null
            }
            scene.click(edgePoint)
            assertTrue(open)
            scene.awaitSurface(expandedRect())
            val source = grip()
            scene.pointer(PointerEventType.Press, source, true)
            scene.pointer(PointerEventType.Move, source - Offset(40f, 0f), true)
            scene.pointer(PointerEventType.Move, source - Offset(80f, 0f), true)
            scene.pointer(PointerEventType.Release, source - Offset(80f, 0f), false)
            assertFalse(open)
            scene.awaitSurface(compactRect())
        } finally {
            scene.close()
        }
    }

    @Test
    fun springGeometryRemainsInsideSmallOutputs() {
        for (size in listOf(IntSize(40, 40), IntSize(360, 360))) {
            var open by mutableStateOf(false)
            val scene = ImageComposeScene(size.width, size.height) {
                MaterialTheme(motionScheme = MotionScheme.expressive()) {
                    MorphingLeftDrawer(
                        open = open,
                        panelWidth = 336.dp,
                        reduceTransparency = false,
                        openLabel = "Open fixture",
                        closeLabel = "Close fixture",
                        onOpen = { open = true },
                        onClose = { open = false },
                    ) { Box(Modifier.fillMaxSize()) }
                }
            }
            try {
                scene.frame()
                for (target in listOf(true, false)) {
                    open = target
                    val expected = if (target) {
                        expandedRect(size.width, size.height)
                    } else {
                        val height = minOf(64, size.height)
                        Rect(0f, (size.height - height) / 2f, 5f, (size.height + height) / 2f)
                    }
                    scene.awaitFrame("bounded left morph on $size") {
                        val bounds = requireNotNull(scene.tag("left-drawer-surface")).boundsInRoot
                        assertTrue(bounds.width >= 0f && bounds.height >= 0f)
                        assertTrue(bounds.left >= 0f && bounds.top >= 0f)
                        assertTrue(bounds.right <= size.width && bounds.bottom <= size.height)
                        bounds == expected
                    }
                }
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun closingLeftDrawerDuringARowDragPreservesRootCoordinatesAndFinalRelease() {
        val id = WindowId(1)
        val wm = WindowManagerState(2)
        wm.sync(listOf(id))
        val windows = listOf(windowSlot(fixtureHandle(id)))
        val applets = AppletHost(emptyList())
        val drag = ShellDragState()
        var open by mutableStateOf(true)
        val scene = testShellScene(900, 700, TestShellScope(owner, wm, windowsProvider = { windows })) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                LeftDrawer(
                    open = open,
                    wm = wm,
                    windows = windows,
                    drag = drag,
                    reduceTransparency = false,
                    onOpen = { open = true },
                    onClose = { open = false },
                    onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                    applets = applets,
                )
            }
        }
        try {
            scene.awaitFrame("window row") { scene.text("Drag fixture") != null }
            val source = requireNotNull(scene.text("Drag fixture")).boundsInRoot.center
            scene.pointer(PointerEventType.Press, source, true)
            scene.pointer(PointerEventType.Move, source + Offset(0f, 40f), true)
            assertTrue(drag.isActive)
            drag.setWorkspaceBounds(mapOf(WorkspaceId(2) to Rect(550f, 170f, 650f, 250f)))
            open = false
            scene.frame()
            assertNull(scene.text("Drag fixture"))
            scene.awaitSurface(compactRect())
            assertTrue(drag.isActive, "finishing the morph must not cancel the row's pointer coroutine")
            scene.pointer(PointerEventType.Move, Offset(540f, 160f), true)
            assertEquals(Offset(540f, 160f), drag.rootPosition)
            assertNull(drag.target)
            // The release enters the target: its final root movement must be flushed before dropping.
            scene.pointer(PointerEventType.Release, Offset(560f, 180f), false)
            assertEquals(WorkspaceId(2), wm.workspaceOf(requireNotNull(wm.slotId(id))))
            assertNull(drag.payload)
        } finally {
            scene.close()
        }
    }

    @Test
    fun reopenedEmptyLeftDrawerOwnsEscapeAfterBecomingInteractive() {
        val wm = WindowManagerState(1)
        val applets = AppletHost(emptyList())
        val drag = ShellDragState()
        var open by mutableStateOf(false)
        val scene = testShellScene(900, 700, TestShellScope(owner, wm)) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                LeftDrawer(
                    open = open,
                    wm = wm,
                    windows = emptyList(),
                    drag = drag,
                    reduceTransparency = false,
                    onOpen = { open = true },
                    onClose = { open = false },
                    onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                    applets = applets,
                )
            }
        }
        try {
            scene.frame()
            scene.click(Offset(2f, 350f))
            scene.awaitFrame("empty left drawer focus") { open && scene.focused() != null }
            scene.pressKey(Key.Escape)
            assertFalse(open)
        } finally {
            scene.close()
        }
    }

    private fun fixtureHandle(windowId: WindowId): WindowHandle = object : WindowHandle {
        override val id = windowId
        override val title = "Drag fixture"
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
        override fun requestClose() = true
    }

    @Test
    fun computeGalleryRowsClustersMultiRowRectsAndFallsBackBeforeLayout() {
        assertEquals(
            listOf(listOf("a", "b", "c")),
            computeGalleryRows(
                ids = listOf("a", "b", "c"),
                rects = mapOf("a" to Rect(0f, 0f, 80f, 32f)),
            ),
        )
        val rows = computeGalleryRows(
            ids = listOf("a", "b", "c", "d"),
            rects = mapOf(
                "b" to Rect(100f, 4f, 180f, 36f),
                "d" to Rect(110f, 48f, 190f, 80f),
                "a" to Rect(0f, 0f, 80f, 32f),
                "c" to Rect(0f, 44f, 80f, 76f),
            ),
        )
        assertEquals(listOf(listOf("a", "b"), listOf("c", "d")), rows)
    }

    @Test
    fun emptyWindowsLeftDrawerFocusesFirstAppletNavigatesGallery2dAndKeepsOpenWithFeedback() {
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets, null)
        applets.enabledApplets.forEachIndexed { index, spec ->
            applets.setPlacement(
                spec,
                AppletPlacementConfig(enabled = index < 5, inTopbar = false, inDrawer = false),
            )
        }
        val firstApplet = applets.enabledApplets.first()
        val placements = mutableListOf<Pair<AppletSpec<*>, WorkspaceId?>>()
        val drag = ShellDragState()
        var open by mutableStateOf(true)
        val scene = testShellScene(900, 700, TestShellScope(owner, wm)) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                LeftDrawer(
                    open = open,
                    wm = wm,
                    windows = emptyList(),
                    applets = applets,
                    drag = drag,
                    reduceTransparency = false,
                    onOpen = { open = true },
                    onClose = { open = false },
                    onPlaceApplet = { spec, workspaceId -> placements += spec to workspaceId },
                    onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                )
            }
        }
        try {
            scene.awaitSurface(expandedRect())
            scene.awaitFrame("initial applet focus") {
                scene.focused()?.let { focused ->
                    findInSubtree(focused) {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { run -> run.text == firstApplet.label } == true
                    } != null
                } == true
            }
            val emptyPlaceholder = requireNotNull(scene.text("No open windows"))
            assertNull(emptyPlaceholder.config.getOrNull(SemanticsProperties.Focused))

            scene.pressKey(Key.DirectionRight)
            val afterRight = requireNotNull(scene.focused())
            val secondLabel = applets.enabledApplets[1].label
            assertNotNull(
                findInSubtree(afterRight) {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { run -> run.text == secondLabel } == true
                },
                "DirectionRight moves to the second gallery applet",
            )

            val boundsBeforeDown = afterRight.boundsInRoot
            scene.pressKey(Key.DirectionDown)
            val afterDown = requireNotNull(scene.focused())
            assertTrue(
                afterDown.boundsInRoot.top > boundsBeforeDown.top,
                "DirectionDown moves to the next gallery row (${boundsBeforeDown.top} -> ${afterDown.boundsInRoot.top})",
            )

            scene.pressKey(Key.DirectionUp)
            val afterUp = requireNotNull(scene.focused())
            assertEquals(boundsBeforeDown.top, afterUp.boundsInRoot.top, 2f)

            scene.pressKey(Key.Enter)
            scene.awaitFrame("enter placement feedback") { scene.tag("left-drawer-feedback") != null }
            assertTrue(open, "Enter placement keeps LeftDrawer open")
            assertEquals(null, placements.last().second)

            scene.pressKey(Key.Two)
            scene.awaitFrame("workspace 2 placement feedback") {
                scene.tag("left-drawer-feedback")?.let { banner ->
                    findInSubtree(banner) {
                        it.config.getOrNull(SemanticsProperties.Text)
                            ?.any { run -> run.text.contains("Workspace 2") } == true
                    } != null
                } == true
            }
            assertTrue(open, "Numbered placement keeps LeftDrawer open")
            assertEquals(WorkspaceId(2), placements.last().second)
        } finally {
            scene.close()
        }
    }

    @Test
    fun leftDrawerTabReachesWindowActionsWithoutStoppingOnInnerCloseGrip() {
        val id = WindowId(1)
        val wm = WindowManagerState(2)
        wm.sync(listOf(id))
        val slot = windowSlot(fixtureHandle(id))
        val applets = AppletHost(emptyList(), null)
        val drag = ShellDragState()
        var open by mutableStateOf(true)
        val scene = testShellScene(900, 700, TestShellScope(owner, wm, windowsProvider = { listOf(slot) })) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                LeftDrawer(
                    open = open,
                    wm = wm,
                    windows = listOf(slot),
                    applets = applets,
                    drag = drag,
                    reduceTransparency = false,
                    onOpen = { open = true },
                    onClose = { open = false },
                    onMoveSlotToWorkspace = wm::moveSlotToWorkspace,
                )
            }
        }
        try {
            scene.awaitSurface(expandedRect())
            scene.awaitFrame("window row focused") { scene.focused() != null }
            val visitedDescriptions = mutableListOf<String>()
            repeat(12) {
                scene.focused()
                    ?.config
                    ?.getOrNull(SemanticsProperties.ContentDescription)
                    ?.forEach { visitedDescriptions += it }
                scene.pressKey(Key.Tab)
            }
            assertFalse("Close window list" in visitedDescriptions, "inner 12dp close grip is excluded from Tab order")
            assertTrue("Close window" in visitedDescriptions, "window row Close action remains reachable via Tab")
        } finally {
            scene.close()
        }
    }

    private fun findInSubtree(node: SemanticsNode, predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(node)) node else node.children.firstNotNullOfOrNull { findInSubtree(it, predicate) }
}

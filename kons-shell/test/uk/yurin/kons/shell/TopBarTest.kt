package uk.yurin.kons.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.scope.PowerState
import uk.yurin.kons.shell.applets.AppletSlotContent
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.applets.inputmethod.InputMethodApplet
import uk.yurin.kons.shell.applets.power.LocalShellExit
import uk.yurin.kons.shell.applets.power.PowerApplet
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.interaction.SlotActionsMenu
import uk.yurin.kons.shell.interaction.slotDragHandle
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.presentation.SlotFrame
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceId

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class TopBarTest {
    private var time = 0L
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterEach
    fun resetClock() {
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(times: Int = 1, deltaMs: Long = 16L) = repeat(times) {
        Snapshot.sendApplyNotifications()
        time += deltaMs
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.settle(onFrame: () -> Unit = {}) {
        repeat(120) {
            frame()
            onFrame()
            if (!Snapshot.current.hasPendingChanges() &&
                !Snapshot.isApplyObserverNotificationPending &&
                !hasInvalidations()
            ) {
                return
            }
        }
        error("Scene did not settle within 120 frames of 16ms")
    }

    private fun ImageComposeScene.awaitFrame(label: String, predicate: () -> Boolean) {
        repeat(120) {
            frame()
            if (predicate()) return
        }
        error("$label was not reached within 120 frames of 16ms")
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
    }

    private fun ImageComposeScene.click(at: Offset) {
        pointer(PointerEventType.Press, at, true)
        frame()
        pointer(PointerEventType.Release, at, false)
        frame()
    }

    private fun ImageComposeScene.pressKey(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        frame()
    }

    private fun findButtonDescription(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == text } == true
        ) {
            return node
        }
        return node.children.firstNotNullOfOrNull { findButtonDescription(it, text) }
    }

    private fun focusedSlider(node: SemanticsNode): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Focused) == true &&
            node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null
        ) {
            return node
        }
        return node.children.firstNotNullOfOrNull { focusedSlider(it) }
    }

    private fun ImageComposeScene.focusedSliderNode(): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { focusedSlider(it.rootSemanticsNode) }

    private fun ImageComposeScene.focusSlider(maxTabs: Int = 30): SemanticsNode {
        repeat(maxTabs) {
            focusedSliderNode()?.let { return it }
            pressKey(Key.Tab)
        }
        return focusedSliderNode() ?: error("No slider received focus after $maxTabs tabs")
    }

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun findAllText(node: SemanticsNode, text: String, out: MutableList<SemanticsNode> = mutableListOf()): List<SemanticsNode> {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) {
            out += node
        }
        node.children.forEach { findAllText(it, text, out) }
        return out
    }

    private fun findDescription(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == text } == true) return node
        return node.children.firstNotNullOfOrNull { findDescription(it, text) }
    }

    private fun findTag(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        return node.children.firstNotNullOfOrNull { findTag(it, tag) }
    }

    private fun findAllTags(node: SemanticsNode, tag: String, out: MutableList<SemanticsNode> = mutableListOf()): List<SemanticsNode> {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) out += node
        node.children.forEach { findAllTags(it, tag, out) }
        return out
    }

    @Test
    fun topbarMorphsContinuouslyWithinVisibleBoundsAndReversesMidFlight() {
        val wm = WindowManagerState(2)
        wm.updateViewport(DpSize(1000.dp, 656.dp))
        val applets = AppletHost(BuiltInApplets, null)
        val drag = ShellDragState()
        var expanded by mutableStateOf(false)
        var underlyingClicks = 0
        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(1000, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .size(160.dp, 64.dp)
                            .clickable { underlyingClicks++ },
                    )
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        fun root() = scene.semanticsOwners.single().rootSemanticsNode
        fun indicatorBounds() = requireNotNull(findTag(root(), "workspace-indicator-1")).boundsInRoot
        fun assertVisibleMorph() {
            val currentRoot = root()
            listOf("topbar-surface", "workspace-indicator-1", "workspace-indicator-2").forEach { tag ->
                assertEquals(1, findAllTags(currentRoot, tag).size, "exactly one $tag during a morph")
            }
            assertEquals(1, findAllText(currentRoot, "1").size, "the workspace number is never duplicated")
            val bounds = requireNotNull(findTag(currentRoot, "topbar-surface")).boundsInRoot
            assertTrue(bounds.width > 0f && bounds.height > 0f, "surface has a visible area: $bounds")
            assertTrue(bounds.left >= 0f && bounds.top >= 0f, "surface starts within the output: $bounds")
            assertTrue(bounds.right <= 1000f && bounds.bottom <= 700f, "surface stays within the output: $bounds")
            drag.workspaceBounds.forEach { (id, dropBounds) ->
                assertTrue(dropBounds.width > 0f && dropBounds.height > 0f, "$id has a visible drop area")
                assertEquals(dropBounds, dropBounds.intersect(bounds), "$id drop area stays within the surface")
            }
        }
        try {
            scene.settle { assertVisibleMorph() }
            val surface0 = requireNotNull(findTag(root(), "topbar-surface")).boundsInRoot
            val indicator0 = indicatorBounds()
            assertEquals(0f, surface0.top, 0.5f)
            assertEquals(1000f, surface0.width, 0.5f)
            assertEquals(44f, surface0.height, 0.5f)
            assertEquals(32f, indicator0.width, 0.5f)
            assertEquals(28f, indicator0.height, 0.5f)
            assertTrue(drag.workspaceBounds.isEmpty())

            expanded = true
            scene.awaitFrame("a visible intermediate expansion") {
                assertVisibleMorph()
                val width = indicatorBounds().width
                width > indicator0.width + (208f - indicator0.width) / 4f && width < 208f
            }
            val surfaceMid1 = requireNotNull(findTag(root(), "topbar-surface")).boundsInRoot
            val indicatorMid1 = indicatorBounds()
            assertTrue(surfaceMid1.width in 861f..999f, "intermediate surface width=${surfaceMid1.width}")
            assertTrue(surfaceMid1.height > surface0.height, "the surface expands vertically")
            assertTrue(indicatorMid1.height > indicator0.height, "the indicator expands vertically")

            scene.awaitFrame("continued expansion before reversal") {
                assertVisibleMorph()
                val width = indicatorBounds().width
                width > indicatorMid1.width + 1f && width < 208f
            }
            val surfaceMid2 = requireNotNull(findTag(root(), "topbar-surface")).boundsInRoot
            val widthBeforeReverse = indicatorBounds().width
            assertTrue(surfaceMid2.width < surfaceMid1.width)
            assertTrue(surfaceMid2.height > surfaceMid1.height)

            // Retarget at the same frame time: no endpoint snap, even though the spring
            // may keep moving outward briefly before its velocity changes direction.
            expanded = false
            scene.frame(deltaMs = 0)
            assertVisibleMorph()
            assertEquals(widthBeforeReverse, indicatorBounds().width, 0.5f, "reversal keeps the current geometry")
            assertTrue(drag.workspaceBounds.isEmpty(), "collapse intent immediately clears drop bounds")
            scene.awaitFrame("a visible inward reversal") {
                assertVisibleMorph()
                indicatorBounds().width in (indicator0.width + 1f)..(widthBeforeReverse - 1f)
            }
            val reversedWidth = indicatorBounds().width

            expanded = true
            scene.frame(deltaMs = 0)
            assertEquals(reversedWidth, indicatorBounds().width, 0.5f, "a second reversal also keeps the current geometry")
            scene.settle { assertVisibleMorph() }
            val expandedRoot = root()
            val surface1 = requireNotNull(findTag(expandedRoot, "topbar-surface")).boundsInRoot
            assertEquals(70f, surface1.left, 0.5f)
            assertEquals(12f, surface1.top, 0.5f)
            assertEquals(860f, surface1.width, 0.5f)
            assertEquals(208f, indicatorBounds().width, 0.5f)
            assertEquals(wm.workspaces.map { it.id }.toSet(), drag.workspaceBounds.keys)
            assertNull(findDescription(expandedRoot, "Launcher"), "compact controls have no semantics while expanded")
            assertNull(findDescription(expandedRoot, "Expand workspaces"))

            // Workspace focus and activation still work after both retargets.
            scene.pressKey(Key.Two)
            scene.pressKey(Key.Enter)
            assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
            assertFalse(expanded)
            scene.settle { assertVisibleMorph() }
            val compactSurface = requireNotNull(findTag(root(), "topbar-surface")).boundsInRoot
            assertEquals(surface0, compactSurface)
            assertEquals(indicator0.width, indicatorBounds().width, 0.5f)
            scene.click(Offset(500f, 660f))
            assertEquals(1, underlyingClicks, "the closed morph leaves no full-screen input surface")
        } finally {
            scene.close()
        }
    }

    @Test
    fun workspaceNumberingTracksListIndexAndNarrowShortViewportsStayReachable() {
        val wm = WindowManagerState(3)
        wm.updateViewport(DpSize(640.dp, 436.dp))
        val applets = AppletHost(BuiltInApplets, null)
        var expanded by mutableStateOf(true)
        var sceneWidth by mutableStateOf(640)
        var sceneHeight by mutableStateOf(480)

        // Remove Workspace 2 (middle) and add a new workspace -> IDs are [1, 3, 4], displayed numbers must be 1, 2, 3
        wm.removeWorkspace(WorkspaceId(2))
        wm.addWorkspace()
        assertEquals(listOf(WorkspaceId(1), WorkspaceId(3), WorkspaceId(4)), wm.workspaces.map { it.id })

        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(sceneWidth, sceneHeight, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.size(sceneWidth.dp, sceneHeight.dp)) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.settle()
            val root = scene.semanticsOwners.single().rootSemanticsNode
            // Identity tags match WorkspaceId (1, 3, 4), while displayed numbers are 1, 2, 3
            val ind1 = requireNotNull(findTag(root, "workspace-indicator-1"))
            val ind3 = requireNotNull(findTag(root, "workspace-indicator-3"))
            val ind4 = requireNotNull(findTag(root, "workspace-indicator-4"))
            assertNull(findTag(root, "workspace-indicator-2"))
            assertTrue(ind1.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Workspace 1:") } == true)
            assertTrue(ind3.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Workspace 2:") } == true)
            assertTrue(ind4.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Workspace 3:") } == true)

            // Key.Two activates list index 1 -> WorkspaceId(3)
            scene.pressKey(Key.Two)
            assertEquals(WorkspaceId(3), wm.activeWorkspaceId)

            // Shrink to 360x360 narrow/short viewport
            sceneWidth = 360
            sceneHeight = 360
            scene.settle()
            val narrowExpandedRoot = scene.semanticsOwners.single().rootSemanticsNode
            val surfaceNarrow = requireNotNull(findTag(narrowExpandedRoot, "topbar-surface"))
            // W < 600dp uses 8dp horizontal margin -> width = 360 - 16 = 344dp; height clamped to H - 24 = 336dp
            assertEquals(8f, surfaceNarrow.boundsInRoot.left, 0.5f)
            assertEquals(344f, surfaceNarrow.boundsInRoot.width, 0.5f)
            assertTrue(surfaceNarrow.boundsInRoot.height <= 336.5f, "height clamped to H-24dp: ${surfaceNarrow.boundsInRoot.height}")
            val collapse = requireNotNull(findDescription(narrowExpandedRoot, "Collapse workspaces"))
            scene.click(collapse.boundsInRoot.center)
            scene.settle()
            assertFalse(expanded, "the drag handle collapses the sheet")
            expanded = true
            scene.settle()

            // Collapse in narrow viewport: compact applet shows icon-only (no 'Brightness' Text, but preserves ContentDescription)
            expanded = false
            scene.settle()
            val narrowCompactRoot = scene.semanticsOwners.single().rootSemanticsNode
            assertNotNull(findButtonDescription(narrowCompactRoot, "Brightness"))
            assertNull(findText(narrowCompactRoot, "Brightness"))
        } finally {
            scene.close()
        }
    }

    @Test
    fun keyboardNavigationAndSliderArrowsDoNotConflictAndCollapseClearsDropTargets() {
        val wm = WindowManagerState(3)
        wm.updateViewport(DpSize(900.dp, 656.dp))
        val applets = AppletHost(BuiltInApplets, null)
        val drag = ShellDragState()
        var expanded by mutableStateOf(false)
        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(900, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            assertTrue(drag.workspaceBounds.isEmpty(), "collapsed topbar registers no workspace drop targets")

            // Dragging the bar down expands the drawer
            scene.pointer(PointerEventType.Press, Offset(400f, 20f), true)
            scene.pointer(PointerEventType.Move, Offset(400f, 60f), true)
            scene.frame()
            scene.pointer(PointerEventType.Move, Offset(400f, 120f), true)
            scene.frame()
            scene.pointer(PointerEventType.Release, Offset(400f, 120f), false)
            scene.settle()
            assertTrue(expanded, "dragging the bar down expands the drawer")
            assertEquals(3, drag.workspaceBounds.size, "expanded drawer registers visible bounds for each workspace")

            // Clicking indicator 2 activates Workspace 2 while keeping the drawer open
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val ind2 = requireNotNull(findTag(root, "workspace-indicator-2"))
            scene.click(ind2.boundsInRoot.center)
            assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
            assertTrue(expanded, "pointer click on indicator keeps drawer open for further configuration")

            // Indicator 2 has focus; DirectionRight moves selection to Workspace 3, Enter activates & collapses
            scene.pressKey(Key.DirectionRight)
            scene.pressKey(Key.Enter)
            assertEquals(WorkspaceId(3), wm.activeWorkspaceId)
            assertFalse(expanded, "Enter on focused workspace indicator activates and collapses")
            assertTrue(drag.workspaceBounds.isEmpty(), "collapse intent immediately clears drop bounds")

            // Re-open drawer, Tab past strip and layout buttons to the mainRatio slider, then press DirectionRight:
            // Slider value must change without workspace strip stealing the arrow key.
            expanded = true
            scene.settle()
            val initialRatio = (wm.layout as Layout.MainSub).mainRatio
            scene.focusSlider()
            scene.pressKey(Key.DirectionRight)
            val updatedRatio = (wm.layout as Layout.MainSub).mainRatio
            assertTrue(updatedRatio > initialRatio, "Slider receives DirectionRight ($initialRatio -> $updatedRatio)")
            assertEquals(WorkspaceId(3), wm.activeWorkspaceId)

            // Escape from inside the drawer closes it
            scene.pressKey(Key.Escape)
            assertFalse(expanded)
        } finally {
            scene.close()
        }
    }

    @Test
    fun compactExpandButtonOpensTheWorkspaceDrawer() {
        val wm = WindowManagerState(2)
        wm.updateViewport(DpSize(1000.dp, 656.dp))
        var expanded by mutableStateOf(false)
        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(1000, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = AppletHost(BuiltInApplets, null),
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val expand = requireNotNull(findDescription(root, "Expand workspaces"))
            scene.click(expand.boundsInRoot.center)
            scene.settle()
            assertTrue(expanded, "the compact expand button must open the drawer")
        } finally {
            scene.close()
        }
    }

    @Test
    fun layoutParameterGroupIgnoresInputUnlessTheDrawerIsReady() {
        val wm = WindowManagerState(2)
        wm.updateViewport(DpSize(900.dp, 656.dp))
        val applets = AppletHost(BuiltInApplets, null)
        var expanded by mutableStateOf(false)
        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(900, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            expanded = true
            scene.settle()

            scene.focusSlider()
            val initialRatio = (wm.layout as Layout.MainSub).mainRatio

            // Collapsing disables the group while it is still composed: focus is
            // released, input is consumed and the semantics are hidden.
            expanded = false
            scene.frame()
            val rootDisabled = scene.semanticsOwners.single().rootSemanticsNode
            assertNull(findDescription(rootDisabled, "Orientation: Left"), "disabled parameters expose no actions")
            scene.pressKey(Key.DirectionRight)
            assertEquals(initialRatio, (wm.layout as Layout.MainSub).mainRatio, "disabled slider must not step")
            repeat(10) { scene.pressKey(Key.Tab) }
            scene.pressKey(Key.DirectionRight)
            assertEquals(initialRatio, (wm.layout as Layout.MainSub).mainRatio, "Tab cannot enter disabled parameters")

            // Re-expand fully: the same controls are interactive again.
            scene.settle()
            expanded = true
            scene.settle()
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val toggle = requireNotNull(findDescription(root, "Orientation: Left"))
            val center = toggle.boundsInRoot.center
            scene.click(center)
            assertFalse((wm.layout as Layout.MainSub).horizontal, "re-enabled orientation control works")

            // A press that begins while enabled cannot complete after disabling.
            scene.pointer(PointerEventType.Press, center, true)
            expanded = false
            scene.frame()
            scene.pointer(PointerEventType.Release, center, false)
            scene.frame()
            assertFalse((wm.layout as Layout.MainSub).horizontal, "release after disabling must not activate")
        } finally {
            scene.close()
        }
    }

    @Test
    fun numericWorkspaceShortcutMovesFocusSoEnterActivateTheSameWorkspace() {
        val wm = WindowManagerState(3)
        wm.updateViewport(DpSize(1000.dp, 656.dp))
        var expanded by mutableStateOf(true)
        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(1000, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = AppletHost(BuiltInApplets, null),
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.settle()
            scene.pressKey(Key.Two)
            assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
            scene.pressKey(Key.Enter)
            assertEquals(WorkspaceId(2), wm.activeWorkspaceId, "Enter belongs to the workspace the digit selected")
            assertFalse(expanded, "Enter on the focused workspace indicator closes the sheet")
        } finally {
            scene.close()
        }
    }

    @Test
    fun compactChipOpensAnchoredPopoverSyncsSharedStateAndMutualExclusionsDismissIt() {
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets, null)
        val brightnessSlot = requireNotNull(wm.addApplet(BrightnessApplet))
        val drag = ShellDragState()
        var expanded by mutableStateOf(false)
        var selectedApplet by mutableStateOf<uk.yurin.kons.applet.AppletSpec<*>?>(null)
        var underlyingClicks = 0

        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(900, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    // A framed Brightness slot shares state with the anchored popover.
                    Column(
                        Modifier
                            .fillMaxSize()
                            .clickable { underlyingClicks++ },
                    ) {
                        SlotFrame(focused = false, modifier = Modifier.size(300.dp, 260.dp)) {
                            AppletSlotContent(
                                kind = BrightnessApplet,
                                applets = applets,
                                dragHandle = Modifier.slotDragHandle(
                                    onFocus = { wm.focusSlot(brightnessSlot) },
                                    onMove = { _, _, _ -> },
                                ),
                                onOpen = {},
                                onRemove = { wm.removeSlot(brightnessSlot) },
                                actions = {
                                    SlotActionsMenu(
                                        title = "Brightness",
                                        maximized = wm.maximizedSlot == brightnessSlot,
                                        fullscreen = wm.fullscreenSlot == brightnessSlot,
                                        workspaceId = requireNotNull(wm.workspaceOf(brightnessSlot)),
                                        workspaces = wm.workspaces,
                                        onMaximizedChange = { wm.setMaximized(brightnessSlot, it) },
                                        onFullscreenChange = { wm.setFullscreen(brightnessSlot, it) },
                                        onMoveToWorkspace = { wm.moveSlotToWorkspace(brightnessSlot, it) },
                                    )
                                },
                            ) { modifier ->
                                applets.RenderFull(spec = BrightnessApplet, modifier = modifier)
                            }
                        }
                    }
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { isExpanded ->
                            if (isExpanded) selectedApplet = null
                            expanded = isExpanded
                        },
                        onLauncher = {},
                        selectedApplet = selectedApplet,
                        onSelectApplet = { kind ->
                            if (kind != null) expanded = false
                            selectedApplet = kind
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            val contentRoot = scene.semanticsOwners.single().rootSemanticsNode
            assertNotNull(findDescription(contentRoot, "Move Brightness"))
            assertNotNull(findDescription(contentRoot, "Configure Brightness"))
            assertNull(findDescription(contentRoot, "Window actions for Brightness"))
            // When no popup/drawer is open, clicking workspace area reaches underlying control directly
            scene.click(Offset(500f, 400f))
            assertEquals(1, underlyingClicks)

            // Click compact Brightness chip -> opens anchored popover in place
            val root0 = scene.semanticsOwners.single().rootSemanticsNode
            val chip = requireNotNull(findButtonDescription(root0, "Brightness"))
            scene.click(chip.boundsInRoot.center)
            scene.frame(5)
            assertEquals(BrightnessApplet, selectedApplet)
            assertFalse(expanded)

            // Find the popup owner and verify Night light switch & Brightness slider are interactive
            val nightLightNodes = scene.semanticsOwners.flatMap { findAllText(it.rootSemanticsNode, "Night light") }
            assertEquals(2, nightLightNodes.size, "the workspace content and anchored popover share the applet state")

            // Toggle Night light in the popover; both panels use the same display service.
            val windowRoot = scene.semanticsOwners.single().rootSemanticsNode
            val popoverSurface = requireNotNull(findTag(windowRoot, "applet-popover-surface"))
            val popupBounds = popoverSurface.boundsInRoot
            assertTrue(popupBounds.width <= 281f, "popover width bounded to <=280dp: ${popupBounds.width}")
            assertTrue(popupBounds.height <= 281f, "popover height bounded to <=280dp: ${popupBounds.height}")
            // Anchored under the chip, right-aligned to it.
            assertTrue(popupBounds.top >= chip.boundsInRoot.bottom, "popover sits below its chip")
            assertTrue(
                popupBounds.right in (chip.boundsInRoot.right - 2f)..(chip.boundsInRoot.right + 8f),
                "popover right edge aligns to the chip: popup=${popupBounds.right} chip=${chip.boundsInRoot.right}",
            )
            assertFalse(shellScope.displayEffects.nightLight)
            fun findToggle(n: SemanticsNode): SemanticsNode? {
                if (SemanticsProperties.ToggleableState in n.config) return n
                return n.children.firstNotNullOfOrNull(::findToggle)
            }
            val switchNode = findToggle(popoverSurface) ?: error("Switch node not found in popover")
            scene.click(switchNode.boundsInRoot.center)
            scene.frame(2)
            assertTrue(shellScope.displayEffects.nightLight, "popover and workspace share the display service")

            // Press Escape to dismiss the popover
            scene.pressKey(Key.Escape)
            scene.frame(5)
            assertNull(selectedApplet, "Escape dismisses the compact applet popover")

            // Re-open popover, then click chip again to toggle off
            scene.click(chip.boundsInRoot.center)
            scene.frame(5)
            assertEquals(BrightnessApplet, selectedApplet)
            scene.click(chip.boundsInRoot.center)
            scene.frame(5)
            assertNull(selectedApplet, "clicking the same chip again closes the popover")

            // Re-open popover, then disabling inTopbar clears selectedApplet
            scene.click(chip.boundsInRoot.center)
            scene.frame(5)
            assertEquals(BrightnessApplet, selectedApplet)
            applets.setPlacement(BrightnessApplet, AppletPlacementConfig(enabled = true, inTopbar = false))
            scene.frame(5)
            assertNull(selectedApplet, "removing chip from topbar dismisses active popover")

            // Re-enable the chip; dragging an existing slot dismisses the popover.
            applets.setPlacement(BrightnessApplet, AppletPlacementConfig(enabled = true, inTopbar = true))
            scene.frame(5)
            val chipAgain = requireNotNull(findButtonDescription(scene.semanticsOwners.first().rootSemanticsNode, "Brightness"))
            scene.click(chipAgain.boundsInRoot.center)
            scene.frame(5)
            assertEquals(BrightnessApplet, selectedApplet)
            drag.startSlot(brightnessSlot, Offset(200f, 200f))
            scene.frame(5)
            assertNull(selectedApplet, "starting a slot drag closes the popover")
            drag.cancel()
            scene.frame()

            // Underlying workspace remains clickable with no residual scrim
            scene.click(Offset(500f, 400f))
            assertEquals(2, underlyingClicks)
        } finally {
            scene.close()
        }
    }

    @Test
    fun expandedTopBarHasCloseWorkspacesWithoutExitCompositorAndNavigatesThreeZonesKeyboardFlow() {
        val wm = WindowManagerState(2)
        wm.updateViewport(DpSize(1000.dp, 656.dp))
        val applets = AppletHost(BuiltInApplets, null)
        val drag = ShellDragState()
        var expanded by mutableStateOf(true)
        val shellScope = TestShellScope(owner, wm)
        val scene = testShellScene(1000, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        fun root() = scene.semanticsOwners.single().rootSemanticsNode
        fun findFocused(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Focused) == true) return node
            return node.children.firstNotNullOfOrNull(::findFocused)
        }
        try {
            scene.settle()
            scene.awaitFrame("expanded controls ready") { findButtonDescription(root(), "Close workspaces") != null }
            assertNull(findButtonDescription(root(), "Exit compositor"))
            assertNull(findText(root(), "Exit compositor"))

            // Zone 1: workspace 1 -> workspace 2 -> + button -> Enter creates workspace 3
            assertEquals(WorkspaceId(1), wm.activeWorkspaceId)
            scene.pressKey(Key.DirectionRight)
            scene.pressKey(Key.DirectionRight)
            assertEquals(
                listOf("New workspace"),
                findFocused(root())?.config?.getOrNull(SemanticsProperties.ContentDescription),
            )
            scene.pressKey(Key.Enter)
            scene.settle()
            assertEquals(3, wm.workspaces.size)
            assertEquals(WorkspaceId(3), wm.activeWorkspaceId)
            assertTrue(expanded, "creating workspace keeps expanded TopBar open")
            scene.awaitFrame("new workspace focused") {
                findTag(root(), "workspace-indicator-3")?.config?.getOrNull(SemanticsProperties.Focused) == true
            }

            // Delete removes focused workspace 3 and retains neighbor workspace 2 focus
            scene.pressKey(Key.Delete)
            scene.settle()
            assertEquals(2, wm.workspaces.size)
            scene.awaitFrame("neighbor workspace 2 focused") {
                findTag(root(), "workspace-indicator-2")?.config?.getOrNull(SemanticsProperties.Focused) == true
            }

            // Zone 1 -> Zone 2 (LayoutSelector) -> Zone 3 (LayoutParameterControls Slider)
            scene.pressKey(Key.DirectionDown)
            assertNull(scene.focusedSliderNode())
            scene.awaitFrame("layout selector focused") {
                val focused = findFocused(root()) ?: return@awaitFrame false
                findText(focused, "Main/Sub") != null || findText(focused, "BSP") != null
            }

            scene.pressKey(Key.DirectionDown)
            scene.awaitFrame("parameter slider focused") { scene.focusedSliderNode() != null }
            val ratioBefore = (wm.layout as Layout.MainSub).mainRatio
            scene.pressKey(Key.DirectionRight)
            assertTrue((wm.layout as Layout.MainSub).mainRatio > ratioBefore)

            // Back up Zone 3 -> Zone 2 -> Zone 1
            scene.pressKey(Key.DirectionUp)
            assertNull(scene.focusedSliderNode())
            scene.pressKey(Key.DirectionUp)
            assertTrue(
                findTag(root(), "workspace-indicator-2")?.config?.getOrNull(SemanticsProperties.Focused) == true,
            )

            // Close button collapses expanded drawer
            scene.click(requireNotNull(findButtonDescription(root(), "Close workspaces")).boundsInRoot.center)
            scene.settle()
            assertFalse(expanded)
        } finally {
            scene.close()
        }
    }

    @Test
    fun compactAppletPopoverAutoFocusesChildCyclesCtrlTabSkippingEditorFocusAndHandlesNestedEscape() {
        val wm = WindowManagerState(1)
        wm.updateViewport(DpSize(1000.dp, 656.dp))
        val applets = AppletHost(BuiltInApplets, null)
        applets.enabledApplets.forEach { spec ->
            val inBar = spec == BrightnessApplet || spec == InputMethodApplet || spec == PowerApplet
            applets.setPlacement(spec, AppletPlacementConfig(enabled = inBar, inTopbar = inBar, inDrawer = false))
        }
        val system = TestSystemControls(
            power = TestPowerControls(
                PowerState(
                    available = true,
                    hasBattery = true,
                    batteryPercentage = 80.0,
                    canSuspend = true,
                    canReboot = true,
                    canPowerOff = true,
                ),
            ),
        )
        var selectedApplet by mutableStateOf<AppletSpec<*>?>(null)
        val shellScope = TestShellScope(owner, wm, system = system)
        val scene = testShellScene(1000, 700, shellScope) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellExit provides {}) {
                    Box(Modifier.fillMaxSize()) {
                        TopBar(
                            expanded = false,
                            wm = wm,
                            windows = emptyList(),
                            applets = applets,
                            drag = ShellDragState(),
                            reduceTransparency = false,
                            onExpandedChange = {},
                            onLauncher = {},
                            selectedApplet = selectedApplet,
                            onSelectApplet = { selectedApplet = it },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
        fun root() = scene.semanticsOwners.single().rootSemanticsNode
        fun sendChord(key: Key, ctrl: Boolean = false, shift: Boolean = false) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isCtrlPressed = ctrl, isShiftPressed = shift))
            scene.frame()
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isCtrlPressed = ctrl, isShiftPressed = shift))
            scene.frame()
        }
        fun popoverHasFocusedChild(): Boolean {
            val surface = findTag(root(), "applet-popover-surface") ?: return false
            fun hasFocusedDescendant(node: SemanticsNode): Boolean {
                if (node != surface && node.config.getOrNull(SemanticsProperties.Focused) == true) return true
                return node.children.any(::hasFocusedDescendant)
            }
            return hasFocusedDescendant(surface)
        }
        try {
            scene.frame()
            val brightnessChip = requireNotNull(findButtonDescription(root(), "Brightness"))
            scene.click(brightnessChip.boundsInRoot.center)
            scene.awaitFrame("brightness popover child focused") {
                selectedApplet == BrightnessApplet && popoverHasFocusedChild()
            }

            // Ctrl+Tab cycles to next focusable applet (Power), skipping InputMethod (preservesEditorFocus)
            sendChord(Key.Tab, ctrl = true)
            scene.awaitFrame("power popover child focused") {
                selectedApplet == PowerApplet && popoverHasFocusedChild()
            }

            // Ctrl+Shift+Tab cycles backward to Brightness
            sendChord(Key.Tab, ctrl = true, shift = true)
            scene.awaitFrame("cycled back to brightness") {
                selectedApplet == BrightnessApplet && popoverHasFocusedChild()
            }

            // Ctrl+Tab back to Power, trigger Restart confirmation, verify nested Escape cancels before dismiss
            sendChord(Key.Tab, ctrl = true)
            scene.awaitFrame("power popover ready") {
                selectedApplet == PowerApplet && findText(root(), "Restart") != null
            }
            scene.click(requireNotNull(findText(root(), "Restart")).boundsInRoot.center)
            scene.awaitFrame("confirm card open") { findText(root(), "Restart now?") != null }

            scene.pressKey(Key.Escape)
            scene.awaitFrame("first Escape closes confirm card only") {
                findText(root(), "Restart now?") == null
            }
            assertEquals(PowerApplet, selectedApplet, "inner Escape must not dismiss the outer popover")

            scene.pressKey(Key.Escape)
            scene.frame(5)
            assertNull(selectedApplet, "second Escape dismisses the popover")
        } finally {
            scene.close()
        }
    }
}

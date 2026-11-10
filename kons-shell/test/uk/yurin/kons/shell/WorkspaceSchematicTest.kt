package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.allDrawableResources
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.mainSubRects
import uk.yurin.kons.shell.workspace.SchematicSlot
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.shell.workspace.workspaceRenderRecord
import uk.yurin.kons.shell.workspace.workspaceSchematic

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class WorkspaceSchematicTest {
    private val viewport = DpSize(1000.dp, 600.dp)
    private val a = WindowId(1)
    private val b = WindowId(2)
    private val c = WindowId(3)
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterEach
    fun resetClock() {
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun state(layout: Layout): WindowManagerState = WindowManagerState(2).apply {
        sync(listOf(a, b, c))
        updateViewport(this@WorkspaceSchematicTest.viewport)
        selectLayout(layout.kind)
        setLayout(layout)
    }

    @Test
    fun schematicUsesTheLayoutsOwnGeometry() {
        val wm = state(Layout.MainSub())
        val visible = wm.activeSlots()
        val slots = workspaceSchematic(wm.workspaces.first(), visible, null, viewport, 10.dp)
        assertEquals(mainSubRects(3, Layout.MainSub(), viewport, 10.dp), slots.map { it.rect })
        assertEquals(visible, slots.map { it.slot })
    }

    @Test
    fun mixedContentGetsTheSameLayoutGeometry() {
        val wm = WindowManagerState(1)
        wm.sync(listOf(a))
        val applet = requireNotNull(wm.addApplet(BrightnessApplet))
        val launcher = requireNotNull(wm.placeLauncher())
        val visible = wm.activeSlots()
        val slots = workspaceSchematic(wm.workspaces.single(), visible, null, viewport, 10.dp)
        assertEquals(mainSubRects(visible.size, Layout.MainSub(), viewport, 10.dp), slots.map { it.rect })
        assertEquals(listOf(requireNotNull(wm.slotId(a)), applet, launcher), slots.map { it.slot })
    }

    @Test
    fun exclusiveModesCoverTheWholeSchematicForEveryContentKind() {
        val wm = WindowManagerState(1)
        wm.sync(listOf(a))
        requireNotNull(wm.addApplet(BrightnessApplet))
        requireNotNull(wm.placeLauncher())
        val ids = wm.activeSlots()
        for (id in ids) {
            for (fullscreen in listOf(false, true)) {
                if (fullscreen) wm.setFullscreen(id, true) else wm.setMaximized(id, true)
                val render = workspaceRenderRecord(wm)
                val slots = workspaceSchematic(
                    wm.workspaces.single(), render.slots, render.fullscreenSlot ?: render.maximizedSlot, viewport, 10.dp,
                )
                assertEquals(listOf(SchematicSlot(id, DpRect(0.dp, 0.dp, viewport.width, viewport.height))), slots)
            }
        }
    }

    @Test
    fun inactiveWorkspaceUsesItsOwnProjectionIncludingShellOnlyFullscreen() {
        val wm = WindowManagerState(2)
        wm.sync(listOf(a))
        wm.activate(WorkspaceId(2))
        val launcher = requireNotNull(wm.placeLauncher())
        requireNotNull(wm.addApplet(BrightnessApplet))
        wm.setFullscreen(launcher, true)
        wm.activate(WorkspaceId(1))
        wm.sync(emptyList())

        val active = workspaceRenderRecord(wm)
        assertTrue(active.slots.isEmpty())
        assertFalse(active.fullscreen)
        val inactive = workspaceRenderRecord(wm, workspaceId = WorkspaceId(2))
        assertEquals(listOf(launcher), inactive.slots)
        assertTrue(inactive.fullscreen, "native inventory must not hide shell-owned content")
        val slots = workspaceSchematic(
            wm.workspaces.last(), inactive.slots, inactive.fullscreenSlot, viewport, inactive.windowGap,
        )
        assertEquals(listOf(SchematicSlot(launcher, DpRect(0.dp, 0.dp, viewport.width, viewport.height))), slots)
    }

    @Test
    fun niriSchematicFollowsTheScroll() {
        val wm = state(Layout.Niri(firstVisible = 1))
        val niri = workspaceSchematic(wm.workspaces.first(), wm.activeSlots(), null, viewport, 10.dp)
        assertTrue(niri[0].rect.right <= 0.dp, "column left of the view is off-screen")
        assertEquals(0.dp, niri[1].rect.left)
        assertEquals(viewport.width, niri[2].rect.right)
    }

    @Test
    fun shellRectsAndIdentitySurviveContentReplacement() {
        val wm = WindowManagerState(1)
        wm.sync(listOf(a))
        val applet = requireNotNull(wm.addApplet(BrightnessApplet))
        val launcher = requireNotNull(wm.placeLauncher())
        wm.selectLayout(LayoutKind.Grid)
        val before = workspaceSchematic(wm.workspaces.single(), wm.activeSlots(), null, viewport, 10.dp)

        val mapped = WindowId(99)
        assertTrue(wm.replaceContent(launcher, WorkspaceContent.Window(mapped)))
        wm.sync(listOf(a, mapped))
        val after = workspaceSchematic(wm.workspaces.single(), wm.activeSlots(), null, viewport, 10.dp)
        assertEquals(before, after)
        assertEquals(launcher, wm.slotId(mapped))
    }

    private fun handle(id: WindowId, app: String, minimum: IntSize = IntSize.Zero): WindowHandle = object : WindowHandle {
        override val id = id
        override val title = "Window ${id.value}"
        override val appId = app
        override val decoration = DecorationMode.None
        override val isFocused = false
        override val isMapped = true
        override val isAlive = true
        override val minSize = minimum
        override val maxSize = IntSize.Zero
        override val contentGeometry = IntRect(0, 0, 640, 480)
        override val surfaces = emptyList<WindowSurface>()
        override fun requestFocus() = true
        override fun requestClose() = true
    }

    private fun texts(node: SemanticsNode, out: MutableList<String> = mutableListOf()): List<String> {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.children.forEach { texts(it, out) }
        return out
    }

    @Test
    fun workspaceCardsShowOneThumbnailPerVisibleWindow() {
        val slots = listOf(
            windowSlot(handle(a, "alpha")),
            windowSlot(handle(b, "beta")),
            windowSlot(handle(c, "gamma")),
            windowSlot(handle(WindowId(4), "delta", minimum = IntSize(-1, 0))),
        )
        val wm = WindowManagerState(2)
        wm.sync(slots.map { it.id })
        wm.moveSlotToWorkspace(requireNotNull(wm.slotId(c)), WorkspaceId(2))
        wm.minimize(b)
        val applets = AppletHost(BuiltInApplets, null)
        val scene = testShellScene(1000, 500, TestShellScope(owner, wm, windowsProvider = { slots })) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = true,
                        wm = wm,
                        windows = slots,
                        applets = applets,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = {},
                        onLauncher = {},
                        onExit = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            repeat(30) { time ->
                Snapshot.sendApplyNotifications()
                scene.render(time * 16_000_000L).close()
            }
            val all = texts(scene.semanticsOwners.single().rootSemanticsNode)
            // Placeholders show each app's initial until content is committed.
            assertTrue("A" in all)
            assertTrue("G" in all, "window on the other workspace appears on its card")
            assertFalse("B" in all, "minimized windows are not part of the layout")
            assertFalse("D" in all, "invalid client hints are filtered by the same render projection as the workspace")
        } finally {
            scene.close()
        }
    }

    @Test
    fun everyVendoredIconParses() {
        val icons = Res.allDrawableResources.values.toList()
        assertTrue(icons.isNotEmpty())
        val scene = ImageComposeScene(48 * icons.size, 48) {
            Row { icons.forEach { androidx.compose.foundation.Image(painterResource(it), null) } }
        }
        try {
            scene.render(0).close()
        } finally {
            scene.close()
        }
    }
}

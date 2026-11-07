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
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.allDrawableResources
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class WorkspaceSchematicTest {
    private val viewport = DpSize(1000.dp, 600.dp)
    private val a = WindowId(1)
    private val b = WindowId(2)
    private val c = WindowId(3)

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private fun workspace(layout: Layout, floatRects: Map<WindowId, DpRect> = emptyMap()) =
        Workspace(WorkspaceId(1), "W", listOf(a, b, c).map(WorkspaceSlot::Window), layout, floatRects)

    @Test
    fun schematicUsesTheLayoutsOwnGeometry() {
        val visible = listOf(a, b, c).map(WorkspaceSlot::Window)
        val slots = workspaceSchematic(workspace(Layout.MainSub()), visible, null, viewport, 10.dp)
        assertEquals(mainSubRects(3, Layout.MainSub(), viewport, 10.dp), slots.map { it.rect })
        assertEquals(visible, slots.map { it.slot })
    }

    @Test
    fun appletSlotsTakeTheirOwnLayoutRects() {
        val visible = listOf(WorkspaceSlot.Window(a), WorkspaceSlot.Applet(AppletKind.Theme), WorkspaceSlot.Window(b))
        val slots = workspaceSchematic(workspace(Layout.MainSub()), visible, null, viewport, 10.dp)
        assertEquals(mainSubRects(3, Layout.MainSub(), viewport, 10.dp), slots.map { it.rect })
        assertEquals(AppletKind.Theme, (slots[1].slot as WorkspaceSlot.Applet).kind)
    }

    @Test
    fun maximizedOrFullscreenWindowCoversTheWholeSchematic() {
        val visible = listOf(a, b, c).map(WorkspaceSlot::Window)
        val slots = workspaceSchematic(workspace(Layout.Grid), visible, special = b, viewport, 10.dp)
        assertEquals(listOf(SchematicSlot(WorkspaceSlot.Window(b), DpRect(0.dp, 0.dp, 1000.dp, 600.dp))), slots)
    }

    @Test
    fun niriSchematicFollowsTheScrollAndFloatTheSavedRects() {
        val niri = workspaceSchematic(workspace(Layout.Niri(firstVisible = 1)), listOf(a, b, c).map(WorkspaceSlot::Window), null, viewport, 10.dp)
        assertTrue(niri[0].rect.right <= 0.dp, "column left of the view is off-screen")
        assertEquals(0.dp, niri[1].rect.left)
        assertEquals(1000.dp, niri[2].rect.right)

        val saved = DpRect(300.dp, 200.dp, 700.dp, 500.dp)
        val float = workspaceSchematic(workspace(Layout.Float, mapOf(b to saved)), listOf(a, b).map(WorkspaceSlot::Window), null, viewport, 10.dp)
        assertEquals(saved, float[1].rect)
        assertEquals(defaultFloatRect(0, viewport), float[0].rect)
    }

    private fun handle(id: WindowId, app: String): WindowHandle = object : WindowHandle {
        override val id = id
        override val title = "Window ${id.value}"
        override val appId = app
        override val decoration = DecorationMode.None
        override val isFocused = false
        override val isMapped = true
        override val isAlive = true
        override val minSize = IntSize.Zero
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
        val slots = listOf(windowSlot(handle(a, "alpha")), windowSlot(handle(b, "beta")), windowSlot(handle(c, "gamma")))
        val wm = WindowManagerState(2)
        wm.sync(slots.map { it.id })
        wm.moveToWorkspace(c, WorkspaceId(2))
        wm.minimize(b)
        val scene = ImageComposeScene(1000, 500) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = true,
                        wm = wm,
                        windows = slots,
                        applets = AppletHost(null),
                        catalog = AppCatalog(scanner = { emptyList() }, store = null),
                        iconLoader = null,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = {},
                        onOpenApplet = {},
                        onLaunchApp = {},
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

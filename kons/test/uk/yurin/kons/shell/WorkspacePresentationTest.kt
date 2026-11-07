package uk.yurin.kons.shell

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout as ComposeLayout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.window.WindowId

/**
 * Host-level scene tests. They use ordinary composable fixtures instead of
 * native windows, so they exercise the real coordinator/policy, slot identity,
 * active-group measurement, viewport switching and Float baselines without
 * claiming native configure coverage.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class WorkspacePresentationTest {
    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private class Probe(
        val min: IntSize = IntSize(10, 10),
        val natural: IntSize = IntSize(10_000, 10_000),
    ) {
        var measures = 0
        var compositions = 0
        var disposals = 0
        var bounds: IntRect? = null

        @Composable
        fun Content() {
            DisposableEffect(this) {
                compositions++
                onDispose { disposals++ }
            }
            ComposeLayout(
                modifier = Modifier.onGloballyPositioned { coordinates ->
                    val position = coordinates.positionInRoot()
                    bounds = IntRect(
                        position.x.toInt(),
                        position.y.toInt(),
                        position.x.toInt() + coordinates.size.width,
                        position.y.toInt() + coordinates.size.height,
                    )
                },
                content = {},
                measurePolicy = remember(this) {
                    object : MeasurePolicy {
                        override fun MeasureScope.measure(
                            measurables: List<Measurable>,
                            constraints: Constraints,
                        ): MeasureResult {
                            measures++
                            val width = min(constraints.maxWidth, natural.width).coerceAtLeast(0)
                            val height = min(constraints.maxHeight, natural.height).coerceAtLeast(0)
                            return layout(width, height) {}
                        }

                        override fun IntrinsicMeasureScope.minIntrinsicWidth(
                            measurables: List<IntrinsicMeasurable>,
                            height: Int,
                        ): Int = min.width

                        override fun IntrinsicMeasureScope.minIntrinsicHeight(
                            measurables: List<IntrinsicMeasurable>,
                            width: Int,
                        ): Int = min.height

                        override fun IntrinsicMeasureScope.maxIntrinsicWidth(
                            measurables: List<IntrinsicMeasurable>,
                            height: Int,
                        ): Int = natural.width

                        override fun IntrinsicMeasureScope.maxIntrinsicHeight(
                            measurables: List<IntrinsicMeasurable>,
                            width: Int,
                        ): Int = natural.height
                    }
                },
            )
        }
    }

    @Composable
    private fun Host(
        wm: WindowManagerState,
        coordinator: WorkspaceLayoutCoordinator,
        inventory: State<List<WindowId>>,
        probes: Map<WindowId, Probe>,
        edgeInset: Dp,
        invalidHints: Set<WindowId> = emptySet(),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val ids = inventory.value
            val render = workspaceRenderRecord(wm, invalidHints)
            val pad = if (render.fullscreen) 0.dp else edgeInset
            val viewportWidth = (maxWidth - pad * 2).coerceAtLeast(0.dp)
            val viewportHeight = (maxHeight - pad * 2).coerceAtLeast(0.dp)
            SlotLayout(
                modifier = Modifier
                    .offset(x = pad, y = pad)
                    .size(viewportWidth, viewportHeight),
                measurePolicy = androidx.compose.runtime.remember(
                    coordinator,
                    render,
                    ids,
                    viewportWidth,
                    viewportHeight,
                ) {
                    WorkspaceSlotMeasurePolicy(
                        coordinator = coordinator,
                        render = render,
                        slotOrder = ids.map { WorkspaceSlot.Window(it) },
                    )
                },
            ) {
                ids.forEach { id ->
                    androidx.compose.runtime.key(id) {
                        slot { probes.getValue(id).Content() }
                    }
                }
            }
        }
    }

    @Composable
    private fun HostWithApplet(
        wm: WindowManagerState,
        coordinator: WorkspaceLayoutCoordinator,
        probes: Map<WindowId, Probe>,
        appletProbe: Probe,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val ids = probes.keys.toList()
            val render = workspaceRenderRecord(wm)
            val applets = render.slots.filterIsInstance<WorkspaceSlot.Applet>()
            SlotLayout(
                modifier = Modifier.size(maxWidth, maxHeight),
                measurePolicy = remember(coordinator, render, ids, applets) {
                    WorkspaceSlotMeasurePolicy(
                        coordinator = coordinator,
                        render = render,
                        slotOrder = ids.map { WorkspaceSlot.Window(it) } + applets,
                    )
                },
            ) {
                ids.forEach { id ->
                    androidx.compose.runtime.key(id) {
                        slot { probes.getValue(id).Content() }
                    }
                }
                applets.forEach { applet ->
                    androidx.compose.runtime.key(applet) {
                        slot { appletProbe.Content() }
                    }
                }
            }
        }
    }

    private fun DpRect.px() = IntRect(
        left.value.roundToInt(),
        top.value.roundToInt(),
        right.value.roundToInt(),
        bottom.value.roundToInt(),
    )

    @Test
    fun anAppletTakesALayoutSlotNextToWindows() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        wm.sync(listOf(a, b))
        assertTrue(wm.placeApplet(AppletKind.Brightness))
        val probes = mapOf(a to Probe(), b to Probe())
        val appletProbe = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene(1000, 600) { HostWithApplet(wm, coordinator, probes, appletProbe) }
        try {
            scene.frame()
            scene.frame()
            val expected = mainSubRects(3, Layout.MainSub(), DpSize(1000.dp, 600.dp), 8.dp).map { it.px() }
            assertEquals(expected[0], probes.getValue(a).bounds, "window a keeps the main slot")
            assertEquals(expected[1], probes.getValue(b).bounds, "window b keeps its stack slot")
            assertEquals(expected[2], appletProbe.bounds, "the applet is measured and placed in the third slot")
        } finally {
            scene.close()
        }
    }

    private fun scene(width: Int = 1000, height: Int = 600, content: @Composable () -> Unit): ImageComposeScene =
        ImageComposeScene(width, height, content = content)

    private fun ImageComposeScene.frame() {
        render(0).close()
    }

    private fun windowId(value: Long): WindowId = WindowId(value)

    @Test
    fun oneKeyedPresentationSurvivesWorkspaceSwitchAndFullscreen() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        val probes = mapOf(a to Probe(), b to Probe())
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, probes, 0.dp) }
        try {
            val first = scene.render(0)
            first.close()
            assertEquals(1, probes.getValue(a).compositions)
            assertEquals(1, probes.getValue(b).compositions)

            wm.moveToWorkspace(b, WorkspaceId(2))
            scene.frame()
            wm.activate(WorkspaceId(2))
            scene.frame()
            wm.setFullscreen(b, true)
            scene.frame()
            wm.setFullscreen(b, false)
            scene.frame()
            wm.activate(WorkspaceId(1))
            scene.frame()

            assertEquals(1, probes.getValue(a).compositions)
            assertEquals(1, probes.getValue(b).compositions)
            assertEquals(0, probes.getValue(a).disposals)
            assertEquals(0, probes.getValue(b).disposals)
        } finally {
            scene.close()
        }
    }

    @Test
    fun onlyActiveNonMinimizedWindowsAreMeasuredAndHiddenOnUnplace() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        wm.moveToWorkspace(b, WorkspaceId(2))
        val pa = Probe()
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp) }
        try {
            scene.frame()
            assertEquals(1, pa.measures)
            assertEquals(0, pb.measures)
            assertTrue(coordinator.isDisplayed(a))
            assertFalse(coordinator.isDisplayed(b))

            val beforeHide = pa.measures
            wm.minimize(a)
            scene.frame()
            assertEquals(beforeHide, pa.measures)
            assertTrue(coordinator.displayedIds().isEmpty())

            wm.restore(a)
            scene.frame()
            assertEquals(IntRect(0, 0, 1000, 600), pa.bounds)
            assertTrue(coordinator.isDisplayed(a))

            wm.activate(WorkspaceId(2))
            scene.frame()
            assertFalse(coordinator.isDisplayed(a))
            assertTrue(coordinator.isDisplayed(b))
            assertTrue(pb.measures >= 1)
        } finally {
            scene.close()
        }
    }

    @Test
    fun fullscreenUsesFullOutputAndMaximizedUsesTheNormalViewport() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        val pa = Probe()
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), wm.windowGap) }
        try {
            scene.frame()
            val normal = requireNotNull(pa.bounds)
            assertEquals(8, normal.left)
            assertEquals(8, normal.top)
            assertTrue(normal.width in 500..650)
            assertTrue(pb.bounds != null)
            val bMeasures = pb.measures

            wm.setFullscreen(a, true)
            scene.frame()
            assertEquals(IntRect(0, 0, 1000, 600), pa.bounds)
            assertEquals(bMeasures, pb.measures)
            assertTrue(coordinator.displayedIds().contains(a))
            assertFalse(coordinator.isDisplayed(b))

            wm.setFullscreen(a, false)
            wm.setMaximized(a, true)
            scene.frame()
            assertEquals(IntRect(8, 8, 992, 592), pa.bounds)
            assertEquals(bMeasures, pb.measures)

            wm.setMaximized(a, false)
            scene.frame()
            assertEquals(IntRect(602, 8, 992, 592), pb.bounds)
            assertTrue(coordinator.isDisplayed(b))
        } finally {
            scene.close()
        }
    }

    @Test
    fun niriPlacesColumnsBeyondTheViewportWithoutRejectingThem() {
        val a = windowId(1)
        val b = windowId(2)
        val c = windowId(3)
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        val inventory = mutableStateOf(listOf(a, b, c))
        wm.sync(inventory.value)
        wm.setWindowGap(0.dp)
        wm.selectLayout(LayoutKind.Niri)
        wm.setNiriColumnWidth(0.5f)
        wm.setNiriFirstVisible(0)
        val probes = mapOf(a to Probe(), b to Probe(), c to Probe())
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, probes, 0.dp) }
        try {
            scene.frame()
            assertEquals(0, probes.getValue(a).bounds?.left)
            assertEquals(500, probes.getValue(b).bounds?.left)
            assertEquals(1000, probes.getValue(c).bounds?.left)
            assertEquals(500, probes.getValue(a).bounds?.width)
            assertEquals(500, probes.getValue(c).bounds?.width)
            assertTrue(coordinator.isDisplayed(c))
        } finally {
            scene.close()
        }
    }

    @Test
    fun floatRectsStayKeyedByIdentityAndDragStartsFromTheActualRect() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        wm.selectLayout(LayoutKind.Float)
        wm.rememberFloatRects(
            WorkspaceId(1),
            mapOf(
                a to DpRect(300.dp, 50.dp, 900.dp, 450.dp),
                b to DpRect(400.dp, 100.dp, 1000.dp, 500.dp),
            ),
        )
        val pa = Probe(natural = IntSize(400, 300))
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp) }
        try {
            scene.frame()
            val actual = coordinator.displayedRect(a)
            assertEquals(IntRect(300, 50, 700, 350), actual)

            wm.moveInOrder(a, 1)
            scene.frame()
            assertEquals(IntRect(300, 50, 700, 350), coordinator.displayedRect(a))
            assertEquals(DpRect(300.dp, 50.dp, 900.dp, 450.dp), wm.floatRects.getValue(a))

            val density = Density(1f, 1f)
            val actualDp = with(density) {
                DpRect(
                    actual!!.left.toDp(),
                    actual.top.toDp(),
                    actual.right.toDp(),
                    actual.bottom.toDp(),
                )
            }
            wm.beginFloatMove(a, actualDp)
            wm.dragFloat(a, 20.dp, 10.dp, DpSize(1000.dp, 600.dp))
            val moved = wm.floatRects.getValue(a)
            assertEquals(320f, moved.left.value)
            assertEquals(60f, moved.top.value)
            assertEquals(400f, (moved.right - moved.left).value)
            assertEquals(300f, (moved.bottom - moved.top).value)
            wm.endFloatMove()
        } finally {
            scene.close()
        }
    }

    @Test
    fun invalidClientHintsAreNeverQueriedOrMeasured() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        val pa = Probe()
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene {
            Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp, invalidHints = setOf(a))
        }
        try {
            scene.frame()
            assertEquals(0, pa.measures)
            assertTrue(pb.measures >= 1)
            assertFalse(coordinator.isDisplayed(a))
            assertTrue(coordinator.isDisplayed(b))
        } finally {
            scene.close()
        }
    }

    @Test
    fun invalidPhysicalViewportMeasuresAndPlacesNothing() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        wm.setWindowGap(2000.dp)
        val pa = Probe()
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp) }
        try {
            scene.frame()
            assertEquals(0, pa.measures)
            assertEquals(0, pb.measures)
            assertTrue(coordinator.displayedIds().isEmpty())
            assertNull(pa.bounds)
            assertNull(pb.bounds)
        } finally {
            scene.close()
        }
    }

    @Test
    fun floatFinalOffersPersistMinimumExpansionAndOriginForReorder() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 1)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        wm.selectLayout(LayoutKind.Float)
        wm.rememberFloatRects(
            WorkspaceId(1),
            mapOf(
                a to DpRect(0.dp, 0.dp, 100.dp, 80.dp),
                b to DpRect(50.dp, 100.dp, 500.dp, 400.dp),
            ),
        )
        val pa = Probe(min = IntSize(300, 200), natural = IntSize(400, 300))
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp) }
        try {
            scene.frame()
            val plan = assertNotNull(coordinator.floatPlans.tryReceive().getOrNull())
            assertEquals(DpRect(0.dp, 0.dp, 300.dp, 200.dp), plan.offers[a])
            assertEquals(DpRect(0.dp, 0.dp, 100.dp, 80.dp), plan.basedOn[a])

            wm.rememberFloatRects(plan.workspaceId, plan.offers)
            assertEquals(DpRect(0.dp, 0.dp, 300.dp, 200.dp), wm.floatRects.getValue(a))

            wm.moveInOrder(a, 1)
            scene.frame()
            assertEquals(IntRect(0, 0, 300, 200), coordinator.displayedRect(a))
        } finally {
            scene.close()
        }
    }

    @Test
    fun focusIsConsumedOnlyAfterTheWindowIsActuallyPlaced() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        wm.moveToWorkspace(b, WorkspaceId(2))
        val pa = Probe()
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp) }
        try {
            scene.frame()
            assertTrue(wm.requestActivateWindow(b))
            assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
            // The currently displayed ids still belong to the previous workspace.
            assertNull(wm.consumeFocusAfterCommit(coordinator.displayedIds()))

            scene.frame()
            assertTrue(coordinator.isDisplayed(b))
            assertTrue(wm.requestActivateWindow(b))
            assertEquals(b, wm.consumeFocusAfterCommit(coordinator.displayedIds()))
            assertNull(wm.consumeFocusAfterCommit(coordinator.displayedIds()))
        } finally {
            scene.close()
        }
    }

    @Test
    fun perWorkspaceLayoutAndFloatStateAreIndependentAndMoveDoesNotOverwriteTarget() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(a, b))
        wm.selectLayout(LayoutKind.Grid)
        wm.selectLayout(LayoutKind.Float)
        wm.rememberFloatRects(WorkspaceId(1), mapOf(a to DpRect(10.dp, 10.dp, 300.dp, 200.dp)))

        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Niri)
        wm.setNiriColumnWidth(0.4f)
        assertEquals(2, wm.workspaces.size)

        wm.activate(WorkspaceId(1))
        val first = workspaceRenderRecord(wm)
        assertEquals(Layout.Float, first.layout)
        assertEquals(DpRect(10.dp, 10.dp, 300.dp, 200.dp), first.floatRects[a])

        wm.moveToWorkspace(a, WorkspaceId(2))
        val target = wm.workspaces.first { it.id == WorkspaceId(2) }
        val targetLayout = assertIs<Layout.Niri>(target.layout)
        assertEquals(0.4f, targetLayout.columnWidthFraction)
        assertTrue(target.floatRects.isEmpty())

        wm.activate(WorkspaceId(2))
        val second = workspaceRenderRecord(wm)
        val secondLayout = assertIs<Layout.Niri>(second.layout)
        assertEquals(0.4f, secondLayout.columnWidthFraction)
        assertTrue(second.floatRects.isEmpty())
        assertTrue(second.activeWindows.contains(a))
        assertFalse(second.activeWindows.contains(b))
    }
}

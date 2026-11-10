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
import uk.yurin.kons.layout.SlotLayout
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.mainSubRects
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.shell.workspace.WorkspaceLayoutCoordinator
import uk.yurin.kons.shell.workspace.WorkspaceSlotMeasurePolicy
import uk.yurin.kons.shell.workspace.workspaceRenderRecord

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
                        slotOrder = ids.map { wm.sid(it) },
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
        edgeInset: Dp = 0.dp,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val ids = probes.keys.toList()
            val render = workspaceRenderRecord(wm)
            val applets = render.slots.filter { wm.entry(it)?.content is WorkspaceContent.Applet }
            val pad = if (render.fullscreen) 0.dp else edgeInset
            SlotLayout(
                modifier = Modifier.offset(pad, pad).size(maxWidth - pad * 2, maxHeight - pad * 2),
                measurePolicy = remember(coordinator, render, ids, applets) {
                    WorkspaceSlotMeasurePolicy(
                        coordinator = coordinator,
                        render = render,
                        slotOrder = ids.map { wm.sid(it) } + applets,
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
        assertNotNull(wm.addApplet(BrightnessApplet))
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

    private fun WindowManagerState.sid(id: WindowId): SlotId = assertNotNull(slotId(id))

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

            wm.moveSlotToWorkspace(wm.sid(b), WorkspaceId(2))
            scene.frame()
            wm.activate(WorkspaceId(2))
            scene.frame()
            wm.setFullscreen(wm.sid(b), true)
            scene.frame()
            wm.setFullscreen(wm.sid(b), false)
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
        wm.moveSlotToWorkspace(wm.sid(b), WorkspaceId(2))
        val pa = Probe()
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp) }
        try {
            scene.frame()
            assertEquals(1, pa.measures)
            assertEquals(0, pb.measures)
            assertTrue(coordinator.isDisplayed(wm.sid(a)))
            assertFalse(coordinator.isDisplayed(wm.sid(b)))

            val beforeHide = pa.measures
            wm.minimize(a)
            scene.frame()
            assertEquals(beforeHide, pa.measures)
            assertTrue(coordinator.displayedIds().isEmpty())

            wm.restore(a)
            scene.frame()
            assertEquals(IntRect(0, 0, 1000, 600), pa.bounds)
            assertTrue(coordinator.isDisplayed(wm.sid(a)))

            wm.activate(WorkspaceId(2))
            scene.frame()
            assertFalse(coordinator.isDisplayed(wm.sid(a)))
            assertTrue(coordinator.isDisplayed(wm.sid(b)))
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

            wm.setFullscreen(wm.sid(a), true)
            scene.frame()
            assertEquals(IntRect(0, 0, 1000, 600), pa.bounds)
            assertEquals(bMeasures, pb.measures)
            assertTrue(coordinator.displayedIds().contains(wm.sid(a)))
            assertFalse(coordinator.isDisplayed(wm.sid(b)))

            wm.setFullscreen(wm.sid(a), false)
            wm.setMaximized(wm.sid(a), true)
            scene.frame()
            assertEquals(IntRect(8, 8, 992, 592), pa.bounds)
            assertEquals(bMeasures, pb.measures)

            wm.setMaximized(wm.sid(a), false)
            scene.frame()
            assertEquals(IntRect(602, 8, 992, 592), pb.bounds)
            assertTrue(coordinator.isDisplayed(wm.sid(b)))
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
        wm.setLayout((wm.layout as Layout.Niri).copy(columnWidthFraction = 0.5f))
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
            assertTrue(coordinator.isDisplayed(wm.sid(c)))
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
            assertFalse(coordinator.isDisplayed(wm.sid(a)))
            assertTrue(coordinator.isDisplayed(wm.sid(b)))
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
    fun focusIsConsumedOnlyAfterTheWindowIsActuallyPlaced() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        val inventory = mutableStateOf(listOf(a, b))
        wm.sync(inventory.value)
        wm.moveSlotToWorkspace(wm.sid(b), WorkspaceId(2))
        val pa = Probe()
        val pb = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene { Host(wm, coordinator, inventory, mapOf(a to pa, b to pb), 0.dp) }
        try {
            scene.frame()
            assertTrue(wm.requestActivateSlot(wm.sid(b)))
            assertEquals(WorkspaceId(2), wm.activeWorkspaceId)
            // The displayed ids still belong to the previous workspace; request stays pending.
            assertNull(wm.consumeSlotFocusRequest(coordinator.displayedIds()))
            assertEquals(wm.sid(b), wm.slotFocusRequest?.slotId)

            scene.frame()
            assertTrue(coordinator.isDisplayed(wm.sid(b)))
            assertEquals(wm.sid(b), wm.consumeSlotFocusRequest(coordinator.displayedIds()))
            assertNull(wm.consumeSlotFocusRequest(coordinator.displayedIds()))
        } finally {
            scene.close()
        }
    }

    @Test
    fun perWorkspaceLayoutStateIsIndependentAndMoveDoesNotOverwriteTarget() {
        val a = windowId(1)
        val b = windowId(2)
        val wm = WindowManagerState(initialWorkspaceCount = 2)
        wm.sync(listOf(a, b))
        wm.selectLayout(LayoutKind.Grid)
        wm.selectLayout(LayoutKind.MainSub)
        wm.setLayout(Layout.MainSub(mainRatio = 0.65f))

        wm.activate(WorkspaceId(2))
        wm.selectLayout(LayoutKind.Niri)
        wm.setLayout((wm.layout as Layout.Niri).copy(columnWidthFraction = 0.4f))
        assertEquals(2, wm.workspaces.size)

        wm.activate(WorkspaceId(1))
        val first = workspaceRenderRecord(wm)
        assertEquals(Layout.MainSub(mainRatio = 0.65f), first.layout)

        wm.moveSlotToWorkspace(wm.sid(a), WorkspaceId(2))
        val target = wm.workspaces.first { it.id == WorkspaceId(2) }
        val targetLayout = assertIs<Layout.Niri>(target.layout)
        assertEquals(0.4f, targetLayout.columnWidthFraction)

        wm.activate(WorkspaceId(2))
        val second = workspaceRenderRecord(wm)
        val secondLayout = assertIs<Layout.Niri>(second.layout)
        assertEquals(0.4f, secondLayout.columnWidthFraction)
        assertTrue(second.slots.contains(wm.sid(a)))
        assertFalse(second.slots.contains(wm.sid(b)))
    }

    @Test
    fun appletExclusiveModesUseTheSameViewportAndDoNotMeasureHiddenWindows() {
        val a = windowId(1)
        val wm = WindowManagerState(1)
        wm.sync(listOf(a))
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val nativeProbe = Probe()
        val appletProbe = Probe()
        val coordinator = WorkspaceLayoutCoordinator(wm)
        val scene = scene {
            HostWithApplet(wm, coordinator, mapOf(a to nativeProbe), appletProbe, 8.dp)
        }
        try {
            scene.frame()
            val normal = assertNotNull(appletProbe.bounds)
            val nativeMeasures = nativeProbe.measures
            wm.setMaximized(applet, true)
            scene.frame()
            assertEquals(IntRect(8, 8, 992, 592), appletProbe.bounds)
            assertEquals(listOf(applet), coordinator.displayedIds())
            assertEquals(nativeMeasures, nativeProbe.measures)
            wm.setFullscreen(applet, true)
            scene.frame()
            assertEquals(IntRect(0, 0, 1000, 600), appletProbe.bounds)
            assertEquals(listOf(applet), coordinator.displayedIds())
            assertEquals(nativeMeasures, nativeProbe.measures)
            wm.setFullscreen(applet, false)
            scene.frame()
            assertEquals(normal, appletProbe.bounds)
            assertTrue(coordinator.isDisplayed(wm.sid(a)))
        } finally {
            scene.close()
        }
    }
}

package uk.yurin.kons.shell

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.layout.Layout as ComposeLayout
import androidx.compose.ui.unit.*
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.layout.LayoutConstraintException
import kotlin.test.*
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.presentation.SlotFrame
import uk.yurin.kons.shell.window.WindowDecorator
import uk.yurin.kons.shell.workspace.WorkspaceId

@OptIn(ExperimentalComposeUiApi::class)
class LayoutSceneTest {
    @AfterEach fun resetClock() { SceneDispatcher.reset() }
    private class Probe(val min: IntSize = IntSize(10, 10), val max: IntSize = IntSize(10000, 10000), val strictMinimum: Boolean = true) {
        var measures = 0
        var bounds = IntRect.Zero
    }
    @Composable private fun Leaf(p: Probe) {
        ComposeLayout(modifier = Modifier.onGloballyPositioned {
            val position = it.positionInRoot()
            p.bounds = IntRect(position.x.toInt(), position.y.toInt(), position.x.toInt() + it.size.width, position.y.toInt() + it.size.height)
        }, content = {}, measurePolicy = remember(p) { object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                p.measures++
                val w = minOf(constraints.maxWidth, p.max.width)
                val h = minOf(constraints.maxHeight, p.max.height)
                if (p.strictMinimum) require(w >= p.min.width && h >= p.min.height)
                return layout(w, h) {}
            }
            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) = p.min.width
            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) = p.min.height
            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) = minOf(640, p.max.width)
            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) = minOf(480, p.max.height)
        } })
    }
    private fun scene(content: @Composable () -> Unit) {
        val scene = ImageComposeScene(1000, 600, content = content)
        try { scene.render(0).close() } finally { scene.close() }
    }

    @Test fun fourModesMeasureEverySlotOnceAndKeepGeometry() {
        val expected = listOf(
            Layout.MainSub() to listOf(IntRect(0, 0, 594, 600), IntRect(604, 0, 1000, 295), IntRect(604, 305, 1000, 600)),
            Layout.Bsp() to listOf(IntRect(0, 0, 495, 600), IntRect(505, 0, 1000, 295), IntRect(505, 305, 1000, 600)),
            Layout.Niri(firstVisible = 1) to listOf(IntRect(-505, 0, -10, 600), IntRect(0, 0, 495, 600), IntRect(505, 0, 1000, 600)),
            Layout.Grid() to listOf(IntRect(0, 0, 495, 295), IntRect(505, 0, 1000, 295), IntRect(0, 305, 495, 600)),
        )
        for ((spec, bounds) in expected) {
            val probes = List(3) { Probe() }
            scene {
                spec.Content(state = spec, gap = 10.dp, modifier = Modifier.fillMaxSize()) {
                    probes.forEach { slot { Leaf(it) } }
                }
            }
            assertEquals(bounds, probes.map { it.bounds }, "$spec")
            assertEquals(listOf(1, 1, 1), probes.map { it.measures })
        }
    }

    @Test fun contentMeasuresFromExplicitStateNotTheReceiver() {
        val spec = Layout.MainSub(mainRatio = 0.6f)
        val first = Probe()
        val second = Probe()
        var state by mutableStateOf<Layout>(Layout.MainSub(mainRatio = 0.4f))
        val scene = ImageComposeScene(1000, 600) {
            spec.Content(state = state, gap = 10.dp, modifier = Modifier.fillMaxSize()) {
                slot { Leaf(first) }
                slot { Leaf(second) }
            }
        }
        try {
            scene.render(0).close()
            assertEquals(IntRect(0, 0, 396, 600), first.bounds)
            assertEquals(406, second.bounds.left)

            state = Layout.MainSub(mainRatio = 0.7f)
            scene.render(16_000_000).close()
            assertEquals(IntRect(0, 0, 693, 600), first.bounds)
            assertEquals(703, second.bounds.left)
            assertTrue(first.measures >= 2, "state change must re-measure the slots")
            assertTrue(second.measures >= 2)
        } finally {
            scene.close()
        }
    }

    @Test fun fixedTilingOffersCellsEvenWhenPreferredMinimumIsLarger() {
        val main = Probe()
        val sub = Probe(IntSize(638, 120), strictMinimum = false)
        scene {
            Layout.MainSub().Content(state = Layout.MainSub(), gap = 10.dp, modifier = Modifier.fillMaxSize()) {
                slot { Leaf(main) }
                slot { Leaf(sub) }
            }
        }
        assertEquals(IntRect(604, 0, 1000, 600), sub.bounds)
        assertEquals(1, main.measures)
        assertEquals(1, sub.measures)
    }

    @Test fun expandedWindowCardIsAnOverlayAndCannotEnlargeTheNativeLeafFrame() {
        val p = Probe(IntSize(100, 80), IntSize(140, 100))
        var frame = IntSize.Zero
        scene {
            Layout.Niri().Content(
                state = Layout.Niri(),
                gap = 0.dp,
                modifier = Modifier.fillMaxSize(),
            ) {
                slot {
                    SlotFrame(
                        focused = true,
                        modifier = Modifier.onGloballyPositioned { frame = it.size },
                        overlay = {
                            WindowDecorator(
                                title = "Terminal",
                                focused = true,
                                maximized = false,
                                fullscreen = false,
                                workspaceId = WorkspaceId(1),
                                workspaces = emptyList(),
                                pinned = true,
                                onPinnedChange = {},
                                onFocus = {},
                                onMove = { _, _, _ -> },
                                onClose = {},
                                onMaximizedChange = {},
                                onFullscreenChange = {},
                                onMoveToWorkspace = {},
                                badge = {},
                                modifier = Modifier.align(Alignment.TopCenter),
                            )
                        },
                    ) { Leaf(p) }
                }
            }
        }
        assertEquals(IntSize(140, 100), frame)
        assertEquals(IntRect(0, 0, 140, 100), p.bounds)
        assertEquals(1, p.measures)
    }

    @Test fun slotWrapperKeepsEmptyAndMultipleRootsAtOneIndex() {
        val a = Probe(); val b = Probe(); val c = Probe()
        scene {
            Layout.MainSub().Content(state = Layout.MainSub(), gap = 10.dp, modifier = Modifier.fillMaxSize()) {
                slot {}
                slot { Leaf(a); Leaf(b) }
                slot { Leaf(c) }
            }
        }
        assertEquals(IntRect(604, 0, 1000, 295), a.bounds)
        assertEquals(a.bounds, b.bounds)
        assertEquals(IntRect(604, 305, 1000, 600), c.bounds)
        assertEquals(listOf(1, 1, 1), listOf(a.measures, b.measures, c.measures))
    }

    @Test fun standardMinimumModifiersRemainPreferencesInFixedTiling() {
        for (modifier in listOf(Modifier.sizeIn(minWidth = 638.dp), Modifier.defaultMinSize(minWidth = 638.dp))) {
            val a = Probe(); val b = Probe()
            scene {
                Layout.MainSub().Content(state = Layout.MainSub(), gap = 10.dp, modifier = Modifier.fillMaxSize()) {
                    slot { Leaf(a) }
                    slot { Box(modifier) { Leaf(b) } }
                }
            }
            assertEquals(IntRect(604, 0, 1000, 600), b.bounds)
            assertEquals(1, a.measures); assertEquals(1, b.measures)
        }
    }

    @Test fun niriExpandsColumnsWithoutRejectingTheWorkspace() {
        val a = Probe(IntSize(1200, 100)); val b = Probe(IntSize(638, 120))
        val spec = Layout.Niri(firstVisible = 1)
        scene {
            spec.Content(state = spec, gap = 10.dp, modifier = Modifier.fillMaxSize()) {
                slot { Leaf(a) }; slot { Leaf(b) }
            }
        }
        assertEquals(IntRect(-1210, 0, -10, 600), a.bounds)
        assertEquals(IntRect(0, 0, 638, 600), b.bounds)
        assertEquals(1, a.measures); assertEquals(1, b.measures)
    }


    @Test fun boundedWorkspaceDoesNotInventANaturalSize() {
        for (query in 0..4) {
            assertFailsWith<LayoutConstraintException> {
                scene {
                    ComposeLayout(
                        content = {
                            Layout.Grid().Content(state = Layout.Grid(), gap = 10.dp) {
                                slot { Leaf(Probe()) }
                            }
                        },
                    ) { children, _ ->
                        val child = children.single()
                        when (query) {
                            0 -> child.minIntrinsicWidth(600)
                            1 -> child.maxIntrinsicWidth(600)
                            2 -> child.minIntrinsicHeight(1000)
                            3 -> child.maxIntrinsicHeight(1000)
                            else -> child.measure(Constraints())
                        }
                        layout(1000, 600) {}
                    }
                }
            }
        }
    }

    @Test fun gapCannotManufactureOnePixelOutOfBoundsCells() {
        for (spec in listOf(Layout.MainSub(), Layout.Bsp(), Layout.Grid())) {
            val probes = List(3) { Probe() }
            assertFailsWith<LayoutConstraintException> {
                scene {
                    spec.Content(state = spec, gap = 1000.dp, modifier = Modifier.fillMaxSize()) {
                        probes.forEach { slot { Leaf(it) } }
                    }
                }
            }
            assertEquals(listOf(0, 0, 0), probes.map { it.measures })
        }
        scene {
            Layout.Grid().Content(state = Layout.Grid(), gap = 8.dp, modifier = Modifier.fillMaxSize()) {}
        }
    }
}

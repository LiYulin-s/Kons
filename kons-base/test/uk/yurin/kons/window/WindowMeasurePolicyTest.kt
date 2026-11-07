package uk.yurin.kons.window

import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import org.junit.jupiter.api.AfterEach
import org.jetbrains.skiko.SceneDispatcher
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.*
import org.junit.jupiter.api.Test
import uk.yurin.wlroots.DecorationMode
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class WindowMeasurePolicyTest {
    @AfterEach fun resetClock() { SceneDispatcher.reset() }

    private class Handle : WindowHandle {
        override val id = WindowId(1)
        override val title = "fixture"
        override val appId: String? = null
        override val decoration = DecorationMode.None
        override val isFocused = false
        override val isMapped = true
        override val isAlive = true
        override var minSize by mutableStateOf(IntSize.Zero)
        override var maxSize by mutableStateOf(IntSize.Zero)
        override var contentGeometry by mutableStateOf(IntRect(0, 0, 640, 480))
        override val surfaces: List<WindowSurface> get() = error("Measurement must not read surfaces")
        override fun requestClose() = false
        override fun requestFocus() = false
    }

    private class Probe {
        var size = IntSize.Zero
        var childConstraints: Constraints? = null
        var measures = 0
        var intrinsic = emptyList<Int>()
    }

    @Composable
    private fun Scenario(handle: Handle, constraints: () -> Constraints, probe: Probe, query: Boolean = false, sizing: WindowSizing = WindowSizing.RespectHints) {
        val policy = remember(handle, sizing) { WindowMeasurePolicy(handle, sizing) }
        Layout(content = {
            Layout(content = {
                Layout(content = {}) { _, c ->
                    probe.measures++
                    probe.childConstraints = c
                    layout(c.maxWidth, c.maxHeight) {}
                }
            }, measurePolicy = policy)
        }) { children, _ ->
            val child = children.single()
            if (query) probe.intrinsic = listOf(child.minIntrinsicWidth(100), child.minIntrinsicHeight(100),
                child.maxIntrinsicWidth(100), child.maxIntrinsicHeight(100))
            val p = child.measure(constraints())
            probe.size = IntSize(p.width, p.height)
            layout(1000, 800) { p.place(0, 0) }
        }
    }

    private fun checkSize(c: Constraints, expected: IntSize, handle: Handle = Handle(), query: Boolean = false, sizing: WindowSizing = WindowSizing.RespectHints): Probe {
        val p = Probe()
        val scene = ImageComposeScene(1000, 800) { Scenario(handle, { c }, p, query, sizing) }
        try { scene.render(0).close() } finally { scene.close() }
        assertEquals(expected, p.size)
        assertEquals(if (expected.width == 0 || expected.height == 0) 0 else 1, p.measures)
        if (p.measures > 0) assertEquals(Constraints.fixed(expected.width, expected.height), p.childConstraints)
        return p
    }

    @Test fun incompatibleMinimumMustNotBeCompressed() {
        val h = Handle().apply { minSize = IntSize(638, 120) }
        assertFailsWith<WindowMeasureContractException> { checkSize(Constraints.fixed(389, 720), IntSize(389, 720), h) }
        assertFailsWith<WindowMeasureContractException> { checkSize(Constraints(maxWidth = 389, maxHeight = 720), IntSize(389, 720), h) }
    }

    @Test fun explicitLayoutPolicyOverridesHintsWithoutScaling() {
        val h = Handle().apply { minSize = IntSize(638, 120); maxSize = IntSize(800, 600) }
        val result = checkSize(Constraints.fixed(389, 720), IntSize(389, 720), h, true, WindowSizing.LayoutBounds)
        assertEquals(listOf(0, 0, 640, 480), result.intrinsic)
        h.maxSize = IntSize(800, 600)
        checkSize(Constraints.fixed(1000, 600), IntSize(1000, 600), h, sizing = WindowSizing.LayoutBounds)
        h.minSize = IntSize(900, 120)
        assertFailsWith<WindowMeasureContractException> {
            checkSize(Constraints.fixed(1000, 600), IntSize(1000, 600), h, sizing = WindowSizing.LayoutBounds)
        }
    }

    @Test fun boundedLooseAndFixedSizes() {
        checkSize(Constraints(maxWidth = 1000, maxHeight = 600), IntSize(400, 300), Handle().apply {
            minSize = IntSize(200, 100); maxSize = IntSize(400, 300)
        })
        checkSize(Constraints.fixed(800, 600), IntSize(800, 600))
        assertFailsWith<WindowMeasureContractException> {
            checkSize(Constraints.fixed(1000, 600), IntSize(1000, 600), Handle().apply { maxSize = IntSize(400, 0) })
        }
    }

    @Test fun unboundedDimensionsUseFiniteNaturalSize() {
        checkSize(Constraints(), IntSize(640, 480))
        checkSize(Constraints(maxHeight = 600), IntSize(640, 600))
        checkSize(Constraints(maxWidth = 800), IntSize(800, 480))
        val error = assertFailsWith<WindowMeasureContractException> {
            checkSize(Constraints(), IntSize(200000, 200000), Handle().apply { contentGeometry = IntRect(0, 0, 200000, 200000) })
        }
        assertIs<IllegalArgumentException>(error.cause)
    }

    @Test fun intrinsicQueriesUseHintsAndClampedNaturalSize() {
        val h = Handle().apply { minSize = IntSize(200, 100); contentGeometry = IntRect.Zero }
        assertEquals(listOf(200, 100, 200, 100), checkSize(Constraints(), IntSize(200, 100), h, true).intrinsic)
        h.contentGeometry = IntRect(0, 0, 900, 700); h.maxSize = IntSize(400, 300)
        assertEquals(listOf(200, 100, 400, 300), checkSize(Constraints(), IntSize(400, 300), h, true).intrinsic)
        assertEquals(listOf(0, 0, 640, 480), checkSize(Constraints(), IntSize(640, 480), query = true).intrinsic)
    }

    @Test fun invalidHintsFailBeforeMeasuringChildren() {
        for ((min, max) in listOf(IntSize(638, 0) to IntSize(500, 0), IntSize(-1, 0) to IntSize.Zero)) {
            for (query in listOf(false, true)) assertFailsWith<WindowMeasureContractException> {
                checkSize(Constraints(), IntSize(640, 480), Handle().apply { minSize = min; maxSize = max }, query)
            }
        }
    }

    @Test fun collapsedAxisDoesNotHideAnInvalidOtherAxis() {
        assertFailsWith<WindowMeasureContractException> {
            checkSize(Constraints.fixed(0, 400), IntSize(0, 400), Handle().apply { minSize = IntSize(0, 500) })
        }
    }

    @Test fun zeroSizeSkipsSurfaceMeasurementAndDynamicHintsAreObserved() {
        val h = Handle()
        var c by mutableStateOf(Constraints.fixed(800, 600))
        val p = Probe()
        val scene = ImageComposeScene(1000, 800) { Scenario(h, { c }, p, true) }
        try {
            scene.render(0).close()
            for ((index, size) in listOf(IntSize(0, 400), IntSize(400, 0), IntSize.Zero).withIndex()) {
                p.measures = 0; c = Constraints.fixed(size.width, size.height); Snapshot.sendApplyNotifications()
                scene.render((index + 1) * 16666667L).close()
                assertEquals(size, p.size); assertEquals(0, p.measures)
            }
            c = Constraints(maxWidth = 1000, maxHeight = 600)
            h.minSize = IntSize(200, 100); h.maxSize = IntSize(400, 300)
            Snapshot.sendApplyNotifications(); scene.render(66666668).close()
            assertEquals(IntSize(400, 300), p.size)
            assertEquals(listOf(200, 100, 400, 300), p.intrinsic)
        } finally { scene.close() }
    }
    @Test fun ordinaryComposeWrappersPropagateIntrinsicAndActualSizes() {
        for (kind in 0..2) for (intrinsicSize in listOf(IntrinsicSize.Min, IntrinsicSize.Max)) {
            val h = Handle().apply { minSize = IntSize(200, 100); maxSize = IntSize(400, 300) }
            var actual = IntSize.Zero
            var intrinsic = emptyList<Int>()
            val scene = ImageComposeScene(1000, 800) {
                val policy = remember { WindowMeasurePolicy(h) }
                val leaf: @Composable () -> Unit = {
                    Layout(content = { Layout(content = {}) { _, c -> layout(c.maxWidth, c.maxHeight) {} } }, measurePolicy = policy)
                }
                Layout(content = {
                    val modifier = Modifier.padding(10.dp).width(intrinsicSize).height(intrinsicSize)
                    when (kind) {
                        0 -> Box(modifier, propagateMinConstraints = true) { leaf() }
                        1 -> Row(modifier) { leaf() }
                        else -> Column(modifier) { leaf() }
                    }
                }) { children, _ ->
                    val child = children.single()
                    intrinsic = listOf(child.minIntrinsicWidth(500), child.minIntrinsicHeight(500),
                        child.maxIntrinsicWidth(500), child.maxIntrinsicHeight(500))
                    val p = child.measure(Constraints(maxWidth = 1000, maxHeight = 800))
                    actual = IntSize(p.width, p.height)
                    layout(1000, 800) { p.place(0, 0) }
                }
            }
            try { scene.render(0).close() } finally { scene.close() }
            val expected = if (intrinsicSize == IntrinsicSize.Min) IntSize(220, 120) else IntSize(420, 320)
            assertEquals(expected, actual, "wrapper=$kind intrinsic=$intrinsicSize")
            assertEquals(listOf(expected.width, expected.height, expected.width, expected.height), intrinsic)
        }
    }

    @Test fun weightedParentsMustRespectTheNativeInterval() {
        fun render(maximum: Int): IntSize {
            var measured = IntSize.Zero
            val h = Handle().apply { maxSize = IntSize(maximum, 0) }
            val scene = ImageComposeScene(1000, 600) {
                Row(Modifier.fillMaxSize()) {
                    Layout(
                        modifier = Modifier.weight(1f),
                        content = {
                            Layout(content = {}) { _, c ->
                                measured = IntSize(c.maxWidth, c.maxHeight)
                                layout(c.maxWidth, c.maxHeight) {}
                            }
                        },
                        measurePolicy = remember { WindowMeasurePolicy(h) },
                    )
                    Spacer(Modifier.weight(1f))
                }
            }
            try { scene.render(0).close() } finally { scene.close() }
            return measured
        }
        assertEquals(IntSize(500, 600), render(600))
        assertFailsWith<WindowMeasureContractException> { render(400) }
    }

    @Test fun delayedCommitDoesNotScaleOrCenterOnePixelPattern() {
        val h = Handle().apply { contentGeometry = IntRect(0, 0, 400, 300) }
        val scene = ImageComposeScene(800, 600) {
            Layout(content = {
                Layout(modifier = Modifier.drawBehind {
                    drawRect(Color.Red, size = Size(1f, 20f))
                }, content = {}) { _, c -> layout(c.maxWidth, c.maxHeight) {} }
            }, measurePolicy = remember { WindowMeasurePolicy(h) })
        }
        try {
            scene.render(0).use { image ->
                val pixels = image.toComposeImageBitmap().toPixelMap()
                assertEquals(Color.Red, pixels[0, 10])
                assertEquals(0f, pixels[1, 10].alpha)
                assertEquals(0f, pixels[200, 160].alpha)
            }
        } finally { scene.close() }
    }
}

package uk.yurin.kons.shell

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import uk.yurin.kons.layout.Axis
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.SplitAxis
import uk.yurin.kons.shell.layout.bspRects
import uk.yurin.kons.shell.layout.gridColumns
import uk.yurin.kons.shell.layout.gridRects
import uk.yurin.kons.shell.layout.gridRows
import uk.yurin.kons.shell.layout.mainSubRects
import uk.yurin.kons.shell.layout.niriColumnsPerScreen
import uk.yurin.kons.shell.layout.niriRects
import uk.yurin.kons.shell.workspace.Direction
import uk.yurin.kons.shell.workspace.directionalNeighborIndex

class LayoutTest {
    private val area = DpSize(1000.dp, 600.dp)

    @Test
    fun gridHelpersPickColumnsAndRows() {
        assertEquals(1, gridColumns(0))
        assertEquals(1, gridColumns(1))
        assertEquals(2, gridColumns(4))
        assertEquals(3, gridColumns(5))
        assertEquals(0, gridRows(0))
        assertEquals(1, gridRows(1))
        assertEquals(2, gridRows(5))
    }

    @Test
    fun focusTransitionsFollowEachLayoutsTopology() {
        fun Layout.move(from: Int, to: Int, count: Int = 4) = focusTransition(this, from, to, count)
        val h = Axis.Horizontal
        val v = Axis.Vertical
        // Main/Sub: main↔stack crosses the split axis; inside the stack the stack axis.
        assertEquals(FocusTransition.Directional(h, 1), Layout.MainSub().move(0, 2))
        assertEquals(FocusTransition.Directional(v, -1), Layout.MainSub().move(3, 1))
        assertEquals(FocusTransition.Directional(v, 1), Layout.MainSub(horizontal = false).move(0, 1))
        assertEquals(FocusTransition.Directional(h, 1), Layout.MainSub(horizontal = false).move(1, 2))
        // BSP (vertical first, 4 leaves: [0/1] | [2/3]): the separating split decides.
        assertEquals(FocusTransition.Directional(v, 1), Layout.Bsp().move(0, 1))
        assertEquals(FocusTransition.Directional(h, 1), Layout.Bsp().move(1, 2))
        assertEquals(FocusTransition.Directional(h, -1), Layout.Bsp(SplitAxis.Horizontal).move(3, 2))
        assertEquals(FocusTransition.Directional(v, 1), Layout.Bsp(SplitAxis.Horizontal).move(0, 3))
        // Grid 3×2 for five slots: row, column, or an ordered diagonal jump.
        assertEquals(FocusTransition.Directional(h, 1), Layout.Grid.move(0, 2, count = 5))
        assertEquals(FocusTransition.Directional(v, 1), Layout.Grid.move(1, 4, count = 5))
        assertEquals(FocusTransition.Ordered(0, 4), Layout.Grid.move(0, 4, count = 5))
        assertEquals(FocusTransition.Directional(h, -1), Layout.Niri().move(3, 0))
        assertEquals(FocusTransition.Instant, Layout.Grid.focusTransition(Layout.Grid, null, 1, 5))
        assertEquals(FocusTransition.Instant, Layout.Grid.focusTransition(Layout.Grid, 0, 4, 2))
    }

    @Test
    fun focusTransitionsFollowThePassedStateNotTheReceiver() {
        val receiver = Layout.MainSub(horizontal = true)
        assertEquals(
            FocusTransition.Directional(Axis.Horizontal, 1),
            receiver.focusTransition(Layout.MainSub(horizontal = true), 0, 1, 4),
        )
        assertEquals(
            FocusTransition.Directional(Axis.Vertical, 1),
            receiver.focusTransition(Layout.MainSub(horizontal = false), 0, 1, 4),
        )
    }

    @Test
    fun directionalNeighbourPrefersOverlapThenDistance() {
        val rects = mainSubRects(3, Layout.MainSub(), area, 10.dp)
        assertEquals(1, directionalNeighborIndex(rects, 0, Direction.Right))
        assertEquals(2, directionalNeighborIndex(rects, 1, Direction.Down))
        assertEquals(0, directionalNeighborIndex(rects, 2, Direction.Left))
        assertEquals(null, directionalNeighborIndex(rects, 0, Direction.Left))
        assertEquals(null, directionalNeighborIndex(rects, 1, Direction.Up))
        // A far slot that overlaps beats a nearer diagonal one.
        val row = listOf(
            DpRect(0.dp, 0.dp, 100.dp, 100.dp),
            DpRect(120.dp, 200.dp, 220.dp, 300.dp),
            DpRect(500.dp, 50.dp, 600.dp, 150.dp),
        )
        assertEquals(2, directionalNeighborIndex(row, 0, Direction.Right))
    }

    @Test
    fun mainSubPlacesMainColumnLeftOfTheStack() {
        val rects = mainSubRects(3, Layout.MainSub(mainRatio = 0.6f), area, 10.dp)
        assertEquals(3, rects.size)
        assertRect(DpRect(0f.dp, 0f.dp, 594f.dp, 600f.dp), rects[0])
        assertRect(DpRect(604f.dp, 0f.dp, 1000f.dp, 295f.dp), rects[1])
        assertRect(DpRect(604f.dp, 305f.dp, 1000f.dp, 600f.dp), rects[2])
    }

    @Test
    fun mainSubCanStackUnderTheMainRow() {
        val rects = mainSubRects(2, Layout.MainSub(horizontal = false), area, 10.dp)
        assertRect(DpRect(0f.dp, 0f.dp, 1000f.dp, 354f.dp), rects[0])
        assertRect(DpRect(0f.dp, 364f.dp, 1000f.dp, 600f.dp), rects[1])
    }

    @Test
    fun bspSplitsAlternately() {
        val vertical = bspRects(3, Layout.Bsp(SplitAxis.Vertical), area, 10.dp)
        assertRect(DpRect(0f.dp, 0f.dp, 495f.dp, 600f.dp), vertical[0])
        assertRect(DpRect(505f.dp, 0f.dp, 1000f.dp, 295f.dp), vertical[1])
        assertRect(DpRect(505f.dp, 305f.dp, 1000f.dp, 600f.dp), vertical[2])

        val horizontal = bspRects(3, Layout.Bsp(SplitAxis.Horizontal), area, 10.dp)
        assertRect(DpRect(0f.dp, 0f.dp, 1000f.dp, 295f.dp), horizontal[0])
        assertRect(DpRect(0f.dp, 305f.dp, 495f.dp, 600f.dp), horizontal[1])
        assertRect(DpRect(505f.dp, 305f.dp, 1000f.dp, 600f.dp), horizontal[2])
    }

    @Test
    fun niriColumnsAccountForGapsSoHalvesFitExactly() {
        val rects = niriRects(3, Layout.Niri(columnWidthFraction = 0.5f, firstVisible = 1), area, 10.dp)
        assertRect(DpRect((-505f).dp, 0f.dp, (-10f).dp, 600f.dp), rects[0])
        assertRect(DpRect(0f.dp, 0f.dp, 495f.dp, 600f.dp), rects[1])
        // The second visible column ends exactly at the viewport edge, not a gap past it.
        assertRect(DpRect(505f.dp, 0f.dp, 1000f.dp, 600f.dp), rects[2])
        assertEquals(2, niriColumnsPerScreen(Layout.Niri(0.5f), area.width, 10.dp))
        assertEquals(3, niriColumnsPerScreen(Layout.Niri(1f / 3f), area.width, 10.dp))
        assertEquals(1, niriColumnsPerScreen(Layout.Niri(0.8f), area.width, 10.dp))
    }

    @Test
    fun gridUsesThreeColumnsForFiveSlots() {
        val rects = gridRects(5, area, 10.dp)
        assertEquals(5, rects.size)
        assertEquals(326.667f, (rects[0].right - rects[0].left).value, 0.01f)
        assertEquals(295f, (rects[0].bottom - rects[0].top).value, 0.01f)
        assertEquals(0f, rects[0].left.value, 0.01f)
        assertEquals(336.667f, rects[1].left.value, 0.01f)
        assertEquals(673.333f, rects[2].left.value, 0.01f)
        assertEquals(305f, rects[3].top.value, 0.01f)
        assertEquals(0f, rects[3].left.value, 0.01f)
    }


    private fun assertRect(expected: DpRect, actual: DpRect) {
        assertEquals(expected.left.value, actual.left.value, 0.01f, "left of $actual")
        assertEquals(expected.top.value, actual.top.value, 0.01f, "top of $actual")
        assertEquals(expected.right.value, actual.right.value, 0.01f, "right of $actual")
        assertEquals(expected.bottom.value, actual.bottom.value, 0.01f, "bottom of $actual")
    }
}

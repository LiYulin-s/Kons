package uk.yurin.kons.extra.layouts

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.layout.LayoutDirection
import uk.yurin.kons.layout.LayoutGeometryContext

class ExtraLayoutsTest {
    @Test
    fun monocleStacksAllSlotsWithNormalizedInsetAndSupportsFocusWrapAndDeckPeek() {
        val rects = monocleRects(3, MonocleState(insetDp = 12), DpSize(1000.dp, 600.dp))
        assertEquals(3, rects.size)
        for (rect in rects) {
            assertEquals(12.dp, rect.left)
            assertEquals(12.dp, rect.top)
            assertEquals(988.dp, rect.right)
            assertEquals(588.dp, rect.bottom)
        }
        assertEquals(32, MonocleState(insetDp = 999).normalized().insetDp)

        // Focus neighbor wraps across stacked windows.
        val state = MonocleState(focusedIndex = 0)
        assertEquals(2, MonocleLayoutSpec.focusNeighbor(state, 0, LayoutDirection.Left, 3))
        assertEquals(1, MonocleLayoutSpec.focusNeighbor(state, 0, LayoutDirection.Right, 3))
        assertEquals(0, MonocleLayoutSpec.focusNeighbor(state, 2, LayoutDirection.Down, 3))

        // Scroll progress reflects active window in stack.
        val progress = assertNotNull(
            MonocleLayoutSpec.scrollProgress?.invoke(
                LayoutGeometryContext(3, DpSize(1000.dp, 600.dp), 8.dp),
                MonocleState(focusedIndex = 1),
            ),
        )
        assertEquals(1f / 3f, progress.offsetFraction, 0.01f)
        assertEquals(1f / 3f, progress.visibleFraction, 0.01f)

        // Deck peek differentiates focused vs background slot frames.
        val deckRects = monocleRects(3, MonocleState(deckPeek = true, focusedIndex = 1), DpSize(1000.dp, 600.dp))
        assertNotEquals(deckRects[1], deckRects[0])
        assertNotEquals(deckRects[1], deckRects[2])
    }

    @Test
    fun centeredMasterSupportsMultiCenterAndAlwaysCenterMode() {
        val area = DpSize(1200.dp, 800.dp)
        val gap = 10.dp
        val rects = centeredMasterRects(4, CenteredMasterState(centerRatio = 0.5f), area, gap)
        assertEquals(4, rects.size)
        val master = rects[0]
        val left1 = rects[1]
        val right1 = rects[2]
        val left2 = rects[3]

        assertTrue(left1.right < master.left, "Left stack sits left of center master")
        assertTrue(master.right < right1.left, "Right stack sits right of center master")
        assertEquals(left1.left, left2.left)
        assertTrue(left2.top > left1.bottom, "Second left slot stacks vertically below first")

        // Always center keeps a single window centered with side margins.
        val singleCentered = centeredMasterRects(1, CenteredMasterState(centerRatio = 0.5f, alwaysCenter = true), area, gap)
        assertEquals(300f, singleCentered[0].left.value, 0.5f)
        assertEquals(900f, singleCentered[0].right.value, 0.5f)

        // Multi-master stacks two windows vertically in the center column.
        val multiCenter = centeredMasterRects(4, CenteredMasterState(centerRatio = 0.5f, centerCount = 2), area, gap)
        assertEquals(multiCenter[0].left, multiCenter[1].left)
        assertTrue(multiCenter[1].top > multiCenter[0].bottom)
        assertTrue(multiCenter[2].right < multiCenter[0].left)
        assertTrue(multiCenter[3].left > multiCenter[0].right)
    }
}

package uk.yurin.kons.extra.layouts

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class ExtraLayoutsTest {
    @Test
    fun monocleStacksAllSlotsWithNormalizedInset() {
        val rects = monocleRects(3, MonocleState(insetDp = 12), DpSize(1000.dp, 600.dp))
        assertEquals(3, rects.size)
        for (rect in rects) {
            assertEquals(12.dp, rect.left)
            assertEquals(12.dp, rect.top)
            assertEquals(988.dp, rect.right)
            assertEquals(588.dp, rect.bottom)
        }
        assertEquals(32, MonocleState(insetDp = 999).normalized().insetDp)
    }

    @Test
    fun centeredMasterPlacesMasterInCenterForThreeOrMoreSlots() {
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
    }
}

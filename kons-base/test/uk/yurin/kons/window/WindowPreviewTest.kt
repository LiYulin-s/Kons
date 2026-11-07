package uk.yurin.kons.window

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WindowPreviewTest {
    private fun assertFit(expected: PreviewFit, actual: PreviewFit?) {
        assertNotNull(actual)
        assertEquals(expected.scale, actual.scale, 1e-5f)
        assertEquals(expected.dx, actual.dx, 1e-3f)
        assertEquals(expected.dy, actual.dy, 1e-3f)
    }

    @Test
    fun contentIsContainFittedAndCentred() {
        // 4:3 content in a 16:9 box: height-bound, pillarboxed.
        assertFit(PreviewFit(scale = 0.1125f, dx = 12f, dy = 0f), previewFit(IntSize(640, 480), Size(96f, 54f)))
        // Wide content in a square box: width-bound, letterboxed.
        assertFit(PreviewFit(scale = 0.05f, dx = 0f, dy = 25f), previewFit(IntSize(2000, 1000), Size(100f, 100f)))
    }

    @Test
    fun emptyContentOrBoxDrawsNothing() {
        assertNull(previewFit(IntSize(0, 480), Size(96f, 54f)))
        assertNull(previewFit(IntSize(640, 480), Size(0f, 54f)))
        assertNull(previewFit(IntSize(640, 480), Size(Float.NaN, 54f)))
    }
}

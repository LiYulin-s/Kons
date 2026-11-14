package uk.yurin.kons.portal.screenshot

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test

class PortalFrozenFrameViewTest {
    @Test
    fun monitorViewsShareTheOriginalPixelsAndSampleTheirGlobalSourceCoordinates() {
        Surface.makeRasterN32Premul(4, 2).use { surface ->
            surface.canvas.clear(0xffff0000.toInt())
            Paint().use { paint ->
                paint.color = 0xff00ff00.toInt()
                surface.canvas.drawRect(Rect.makeXYWH(2f, 0f, 2f, 2f), paint)
            }
            val image = surface.makeImageSnapshot()
            val desktop = PortalFrozenFrame(image, IntRect(-2, -1, 2, 1))
            val monitor = desktop.view(IntRect(0, -1, 2, 1))
            val nested = monitor.view(IntRect(1, 0, 2, 1))
            try {
                assertSame(desktop.bitmap, monitor.bitmap, "selecting a monitor must not copy/re-record authorization pixels")
                assertSame(desktop.bitmap, nested.bitmap)
                assertEquals(IntOffset(2, 0), monitor.pixelOffset)
                assertEquals(IntSize(2, 2), monitor.size)
                assertEquals(IntOffset(3, 1), nested.pixelOffset)
                assertEquals(IntSize(1, 1), nested.size)
                assertEquals(PortalColor(1.0, 0.0, 0.0), desktop.sample(IntOffset(-2, -1)))
                assertEquals(PortalColor(0.0, 1.0, 0.0), monitor.sample(IntOffset(0, -1)))
                assertEquals(PortalColor(0.0, 1.0, 0.0), nested.sample(IntOffset(1, 0)))
                desktop.close()
                monitor.close()
                assertFalse(image.isClosed, "a live cropped preview still owns the shared CPU pixels")
                assertEquals(PortalColor(0.0, 1.0, 0.0), nested.sample(IntOffset(1, 0)))
            } finally {
                nested.close()
                monitor.close()
                desktop.close()
            }
            assertTrue(image.isClosed)
        }
    }

    @Test
    fun aControllerLeaseCanReuseItsClosedPresentationWithoutRevivingADisposedImage() {
        Surface.makeRasterN32Premul(3, 2).use { surface ->
            surface.canvas.clear(0xff123456.toInt())
            val image = surface.makeImageSnapshot()
            val desktop = PortalFrozenFrame(image, IntRect(-1, -1, 2, 1))
            val controllerLease = desktop.retain()
            desktop.close()
            val next = desktop.view(IntRect(0, -1, 2, 1))
            val uiLease = next.retain()
            try {
                controllerLease.close()
                assertFailsWith<IllegalStateException> { desktop.view(IntRect(0, 0, 1, 1)) }
                assertFalse(image.isClosed)
                next.close()
                assertFalse(image.isClosed, "cancelling a request cannot free the pixels still displayed by Compose")
                assertEquals(PortalColor(0x12 / 255.0, 0x34 / 255.0, 0x56 / 255.0), next.sample(IntOffset(0, -1)))
            } finally {
                controllerLease.close()
                next.close()
                uiLease.close()
                desktop.close()
            }
            assertTrue(image.isClosed)
            assertFailsWith<IllegalStateException> { next.sample(IntOffset(0, -1)) }
        }
    }

    @Test
    fun emptyOrOutsideCropsNeverYieldSyntheticPixels() {
        Surface.makeRasterN32Premul(3, 2).use { surface ->
            surface.canvas.clear(0xffabcdef.toInt())
            val desktop = PortalFrozenFrame(surface.makeImageSnapshot(), IntRect(-1, -1, 2, 1))
            try {
                for (bounds in listOf(IntRect(-2, -1, 0, 1), IntRect(-1, -2, 2, 1),
                    IntRect(-1, -1, 3, 1), IntRect(-1, -1, 2, 2), IntRect(0, 0, 0, 1))) {
                    assertFailsWith<IllegalArgumentException> { desktop.view(bounds) }
                }
            } finally { desktop.close() }
        }
    }
}

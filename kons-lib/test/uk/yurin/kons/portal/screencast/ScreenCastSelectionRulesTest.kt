package uk.yurin.kons.portal.screencast

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.IntRect
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import uk.yurin.kons.capture.CaptureInventory
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.OutputId

/** Pure rules used by the real CaptureService-backed model; no substitute capture provider. */
class ScreenCastSelectionRulesTest {
    private val monitor = CaptureSource.Monitor(OutputId(1))
    private val window = CaptureSource.Window(WindowId(2))
    private val otherWindow = CaptureSource.Window(WindowId(3))

    private fun snapshot(
        source: CaptureSource? = monitor,
        generation: Long = 1L,
        sizeGeneration: Long = 1L,
        bounds: IntRect = IntRect(0, 0, 640, 360),
    ) = CaptureSourceSnapshot(source, "Source", "org.example.Source", bounds, generation, sizeGeneration, 1L)

    @Test
    fun sourceMasksIncludeOnlyRequestedLiveMonitorsOrWindowsAndNeverDesktopOrZeroSizedSources() {
        val monitorSnapshot = snapshot(monitor)
        val windowSnapshot = snapshot(window)
        val inventory = CaptureInventory(sources = listOf(
            monitorSnapshot,
            windowSnapshot,
            snapshot(null),
            snapshot(otherWindow, bounds = IntRect.Zero),
            monitorSnapshot,
        ))
        assertEquals(listOf(monitorSnapshot), screenCastAvailableSources(inventory, 1u))
        assertEquals(listOf(windowSnapshot), screenCastAvailableSources(inventory, 2u))
        assertEquals(listOf(monitorSnapshot, windowSnapshot), screenCastAvailableSources(inventory, 3u))
        for (types in listOf(0u, 4u, 5u, UInt.MAX_VALUE)) {
            assertFalse(screenCastTypesSupported(types))
            assertTrue(screenCastAvailableSources(inventory, types).isEmpty())
        }
    }

    @Test
    fun noSourceIsImplicitlySelectedAndSingleSelectionReplacesRatherThanAccumulates() {
        val snapshots = listOf(snapshot(monitor), snapshot(window))
        var selected = emptySet<CaptureSource>()
        assertTrue(screenCastValidatedSelection(snapshots, selected, 3u, multiple = false).isEmpty())
        selected = screenCastToggledSelection(selected, monitor, multiple = false)
        assertEquals(listOf(monitor), screenCastValidatedSelection(snapshots, selected, 3u, multiple = false))
        selected = screenCastToggledSelection(selected, window, multiple = false)
        assertEquals(setOf(window), selected)
        assertEquals(listOf(window), screenCastValidatedSelection(snapshots, selected, 3u, multiple = false))
        selected = screenCastToggledSelection(selected, window, multiple = false)
        assertTrue(selected.isEmpty())
        assertTrue(screenCastValidatedSelection(snapshots, selected, 3u, multiple = false).isEmpty())
        assertTrue(screenCastValidatedSelection(snapshots, setOf(monitor, window), 3u, multiple = false).isEmpty())
    }

    @Test
    fun multipleSelectionRequiresAtLeastOneAndReturnsInventoryOrderNotClickOrder() {
        val snapshots = listOf(snapshot(monitor), snapshot(window))
        var selected = screenCastToggledSelection(emptySet(), window, multiple = true)
        selected = screenCastToggledSelection(selected, monitor, multiple = true)
        assertEquals(listOf(monitor, window), screenCastValidatedSelection(snapshots, selected, 3u, multiple = true))
        selected = screenCastToggledSelection(selected, window, multiple = true)
        assertEquals(listOf(monitor), screenCastValidatedSelection(snapshots, selected, 3u, multiple = true))
        selected = screenCastToggledSelection(selected, monitor, multiple = true)
        assertTrue(screenCastValidatedSelection(snapshots, selected, 3u, multiple = true).isEmpty())
    }

    @Test
    fun unmapDestroyAndRecreatedIdentityRemoveConsentButResizeDoesNotAuthorizeAReplacement() {
        val previous = listOf(snapshot(monitor), snapshot(window))
        val selected = setOf<CaptureSource>(monitor, window)
        assertEquals(setOf(monitor), screenCastRetainedSelection(previous, selected, listOf(snapshot(monitor))))
        assertTrue(screenCastRetainedSelection(previous, selected, emptyList()).isEmpty())
        assertEquals(
            setOf(monitor),
            screenCastRetainedSelection(previous, selected, listOf(snapshot(monitor), snapshot(window, generation = 2L))),
            "a remapped source cannot inherit the earlier generation's selection",
        )
        assertEquals(
            selected,
            screenCastRetainedSelection(previous, selected, listOf(snapshot(monitor), snapshot(window, sizeGeneration = 2L))),
        )
    }

    @Test
    fun confirmationRejectsWholeInvalidSelectionRatherThanSilentlyReturningAnAllowedSubset() {
        val snapshots = listOf(snapshot(monitor), snapshot(window))
        assertTrue(screenCastValidatedSelection(snapshots, setOf(window), 1u, multiple = false).isEmpty())
        assertTrue(screenCastValidatedSelection(snapshots, setOf(monitor), 2u, multiple = false).isEmpty())
        assertTrue(screenCastValidatedSelection(snapshots, setOf(monitor, otherWindow), 3u, multiple = true).isEmpty())
        assertTrue(screenCastValidatedSelection(listOf(snapshot(monitor)), setOf(monitor, window), 3u, multiple = true).isEmpty())
        assertTrue(screenCastValidatedSelection(listOf(snapshot(window, bounds = IntRect.Zero)), setOf(window), 2u, multiple = false).isEmpty())
        assertTrue(screenCastValidatedSelection(snapshots, setOf(monitor), 5u, multiple = false).isEmpty())
        assertEquals(listOf(monitor), screenCastValidatedSelection(snapshots + snapshots, setOf(monitor), 3u, multiple = false))
    }

    @Test
    fun previewCopiesActualPixelsIntoABoundedAspectPreservingBitmap() {
        val preview = Surface.makeRasterN32Premul(640, 360).use { surface ->
            surface.canvas.clear(0xffff0000.toInt())
            Paint().use { paint ->
                paint.color = 0xff0000ff.toInt()
                surface.canvas.drawRect(Rect.makeXYWH(320f, 0f, 320f, 360f), paint)
            }
            surface.makeImageSnapshot().use(::screenCastPreview)
        }
        try {
            assertEquals(320, preview.width)
            assertEquals(180, preview.height)
            val pixels = preview.toPixelMap()
            assertEquals(Color.Red, pixels[30, 90])
            assertEquals(Color.Blue, pixels[290, 90])
        } finally {
            preview.asSkiaBitmap().close()
        }
    }

    @Test
    fun smallPortraitPreviewsAreNotUpscaledOrCropped() {
        val preview = Surface.makeRasterN32Premul(40, 80).use { surface ->
            surface.canvas.clear(0xff00ff00.toInt())
            surface.makeImageSnapshot().use(::screenCastPreview)
        }
        try {
            assertEquals(40, preview.width)
            assertEquals(80, preview.height)
            assertEquals(Color.Green, preview.toPixelMap()[20, 40])
        } finally {
            preview.asSkiaBitmap().close()
        }
    }
}

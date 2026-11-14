package uk.yurin.kons.portal.screenshot

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import uk.yurin.kons.capture.CaptureInventory
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.OutputId
import uk.yurin.kons.portal.support.PortalLifecycleTestOwner

class ScreenshotModelTest {
    @Test
    fun activeWindowIsCapturedBeforeAnyUiAndDoesNotFollowLaterFocus() = PortalLifecycleTestOwner().use { owner ->
        val inventory = MutableStateFlow(inventory())
        val frames = CpuFrames()
        val requested = mutableListOf<CaptureSelection>()
        var unavailable = 0
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.ActiveWindow), inventory, {
                requested += it
                frames.create().frame
            }, { unavailable++ })
        }
        try {
            owner.onOwner {
                assertEquals(FirstWindow.window, model.activeWindow)
                assertEquals<List<CaptureSelection>>(listOf(firstSelection), requested)
                assertEquals(firstSelection, model.selected())
                assertTrue(model.state.value.canConfirm)
                inventory.value = inventory.value.copy(activeWindow = SecondWindow.window)
            }
            owner.onOwner {
                assertEquals(SecondWindow.window, model.state.value.inventory.activeWindow)
                assertEquals(FirstWindow.window, model.activeWindow)
                assertEquals(firstSelection, model.selected())
                model.select(secondSelection)
                assertEquals(firstSelection, model.selected(), "focus changes must not retarget the frozen active window")
                assertEquals<List<CaptureSelection>>(listOf(firstSelection), requested)
                assertEquals(0, unavailable)
            }
        } finally {
            owner.onOwner { model.close(); frames.close() }
        }
    }

    @Test
    fun missingInitialActiveWindowNeverBecomesTheWindowFocusedWhileThePromptIsOpen() = PortalLifecycleTestOwner().use { owner ->
        val inventory = MutableStateFlow(inventory().copy(activeWindow = null))
        val frames = CpuFrames()
        var captures = 0
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.ActiveWindow), inventory, {
                captures++
                frames.create().frame
            }, {})
        }
        try {
            owner.onOwner { inventory.value = inventory.value.copy(activeWindow = FirstWindow.window) }
            owner.onOwner {
                model.select(firstSelection)
                assertNull(model.activeWindow)
                assertNull(model.state.value.selection)
                assertNull(model.selected())
                assertFalse(model.state.value.canConfirm)
                assertEquals(0, captures)
            }
        } finally {
            owner.onOwner { model.close(); frames.close() }
        }
    }

    @Test
    fun disappearingSelectedSourceRevokesConfirmationWithoutSelectingAnotherWindow() = PortalLifecycleTestOwner().use { owner ->
        val inventory = MutableStateFlow(inventory())
        val frames = CpuFrames()
        var unavailable = 0
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.Window), inventory,
                { frames.create().frame }, { unavailable++ })
        }
        try {
            owner.onOwner { model.select(firstSelection) }
            owner.onOwner {
                assertEquals(firstSelection, model.selected())
                inventory.value = inventory.value.copy(sources = inventory.value.sources.filterNot { it.source == FirstWindow })
            }
            owner.onOwner {
                assertEquals(1, unavailable)
                assertEquals(firstSelection, model.state.value.selection)
                assertNull(model.selected())
                assertFalse(model.state.value.canConfirm)
                assertNotNull(model.state.value.error)
                assertFailsWith<IllegalArgumentException> { model.validate(firstSelection) }
            }
        } finally {
            owner.onOwner { model.close(); frames.close() }
        }
    }

    @Test
    fun sourceDisappearanceCancellationStopsAnInFlightPreview() = PortalLifecycleTestOwner().use { owner ->
        val inventory = MutableStateFlow(inventory())
        var captures = 0
        var cancelled = false
        var unavailable = 0
        lateinit var model: PortalScreenshotModel
        owner.onOwner {
            model = PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.Window), inventory, {
                captures++
                try { awaitCancellation() } finally { cancelled = true }
            }, { unavailable++; model.close() })
        }
        try {
            owner.onOwner { model.select(firstSelection) }
            assertEquals(1, captures)
            owner.onOwner {
                inventory.value = inventory.value.copy(sources = inventory.value.sources.filterNot { it.source == FirstWindow })
            }
            owner.onOwner {
                assertEquals(1, unavailable)
                assertTrue(cancelled)
                assertNull(model.state.value.preview)
                assertNull(model.selected())
                assertFalse(model.state.value.canConfirm)
                assertTrue(owner.scope.isActive, "request cancellation must not cancel the compositor owner")
            }
        } finally {
            owner.onOwner { model.close() }
        }
    }

    @Test
    fun areaSelectionUsesGlobalDesktopBoundsAndReusesTheFrozenDesktopPreview() = PortalLifecycleTestOwner().use { owner ->
        val frames = CpuFrames()
        val requested = mutableListOf<CaptureSelection>()
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.Area), MutableStateFlow(inventory()), {
                requested += it
                frames.create().frame
            }, {})
        }
        val invalid = listOf(
            IntRect(-5, -2, 0, 0), IntRect(-4, -3, 0, 0),
            IntRect(-4, -2, 5, 0), IntRect(-4, -2, 0, 3),
            IntRect(-2, -1, -2, 0), IntRect(-2, -1, 0, -1),
            IntRect(0, 0, -1, 1),
        ).map { CaptureSelection.Area(it) }
        val negativeArea = CaptureSelection.Area(IntRect(-4, -2, -1, 0))
        try {
            owner.onOwner {
                val preview = assertNotNull(model.state.value.preview)
                assertNull(model.selected(), "the desktop preview is not itself an approved area")
                assertFalse(model.state.value.canConfirm)
                for (selection in invalid) {
                    model.select(selection)
                    assertNull(model.state.value.selection)
                    assertNull(model.selected())
                    assertFailsWith<IllegalArgumentException> { model.validate(selection) }
                }
                model.select(negativeArea)
                assertEquals(negativeArea, model.selected())
                model.validate(negativeArea)
                assertSame(preview, model.state.value.preview)
                assertEquals<List<CaptureSelection>>(listOf(CaptureSelection.Desktop), requested)
                invalid.forEach(model::select)
                assertEquals(negativeArea, model.selected(), "an invalid drag must not replace a valid global rectangle")
                val entireDesktop = CaptureSelection.Area(DesktopBounds)
                model.select(entireDesktop)
                assertEquals(entireDesktop, model.selected())
                model.validate(entireDesktop)
                assertSame(preview, model.state.value.preview)
                assertEquals<List<CaptureSelection>>(listOf(CaptureSelection.Desktop), requested)
            }
        } finally {
            owner.onOwner { model.close(); frames.close() }
        }
    }

    @Test
    fun aLateCancelledPreviewCannotReplaceTheNewSelectionAndItsRealImageIsClosed() = PortalLifecycleTestOwner().use { owner ->
        val frames = CpuFrames()
        val pending = mutableListOf<PendingPreview>()
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.Window), MutableStateFlow(inventory()), { selection ->
                val capture = frames.create()
                suspendCoroutine { pending += PendingPreview(selection, capture, it) }
            }, {})
        }
        try {
            owner.onOwner { model.select(firstSelection) }
            owner.onOwner {
                assertTrue(model.state.value.loadingPreview)
                assertNull(model.selected())
                model.select(secondSelection)
            }
            owner.onOwner {
                assertEquals(listOf(firstSelection, secondSelection), pending.map { it.selection })
                pending[1].deliver()
            }
            owner.onOwner {
                assertSame(pending[1].capture.frame, model.state.value.preview)
                assertEquals(secondSelection, model.selected())
                pending[0].deliver()
            }
            owner.onOwner {
                assertSame(pending[1].capture.frame, model.state.value.preview)
                assertEquals(secondSelection, model.selected())
                assertTrue(pending[0].capture.image.isClosed, "a stale CPU image must be released, not merely hidden")
                assertFalse(pending[1].capture.image.isClosed)
                assertFalse(model.state.value.loadingPreview)
                assertNull(model.state.value.error)
            }
        } finally {
            owner.onOwner {
                model.close()
                pending.filterNot { it.delivered }.forEach(PendingPreview::deliver)
            }
            owner.onOwner { frames.close() }
        }
    }

    @Test
    fun aPreviewFailureCannotApproveTheSelectionOrReuseThePreviousSuccessfulImage() = PortalLifecycleTestOwner().use { owner ->
        val frames = CpuFrames()
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.Window), MutableStateFlow(inventory()), {
                if (it == secondSelection) throw IOException("preview pixels unavailable")
                frames.create().frame
            }, {})
        }
        try {
            owner.onOwner { model.select(firstSelection) }
            val previous = owner.onOwner { assertNotNull(model.state.value.preview) }
            owner.onOwner { model.select(secondSelection) }
            owner.onOwner {
                assertEquals("preview pixels unavailable", model.state.value.error)
                assertEquals(secondSelection, model.state.value.selection)
                assertNull(model.state.value.preview)
                assertNull(model.selected())
                assertFalse(model.state.value.loadingPreview)
                assertFalse(model.state.value.canConfirm)
                assertFailsWith<IllegalStateException> { previous.sample(IntOffset(-4, -2)) }
            }
        } finally {
            owner.onOwner { model.close(); frames.close() }
        }
    }

    @Test
    fun replacingAPreviewDefersDisposalUntilItsUiLeaseIsReleased() = PortalLifecycleTestOwner().use { owner ->
        val frames = CpuFrames()
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(ScreenshotTarget.Window), MutableStateFlow(inventory()),
                { frames.create().frame }, {})
        }
        var lease: AutoCloseable? = null
        try {
            owner.onOwner { model.select(firstSelection) }
            val previous = owner.onOwner { assertNotNull(model.state.value.preview).also { lease = it.retain() } }
            owner.onOwner { model.select(secondSelection) }
            owner.onOwner {
                val current = assertNotNull(model.state.value.preview)
                assertTrue(current !== previous)
                assertEquals(secondSelection, model.selected())
                assertEquals(PortalColor(0x13 / 255.0, 0x57 / 255.0, 0x9b / 255.0), previous.sample(IntOffset(-4, -2)))
                assertFailsWith<IllegalStateException> { previous.retain() }
                lease!!.close()
                assertFailsWith<IllegalStateException> { previous.sample(IntOffset(-4, -2)) }
                assertNotNull(current.sample(IntOffset(-4, -2)))
            }
        } finally {
            owner.onOwner { model.close(); lease?.close(); frames.close() }
        }
    }

    @Test
    fun cancellationKeepsEveryUiLeaseReadableUntilTheLastIdempotentRelease() = PortalLifecycleTestOwner().use { owner ->
        val frames = CpuFrames()
        lateinit var capture: CpuFrame
        val model = owner.onOwner {
            PortalScreenshotModel(owner.scope, ScreenshotParameters(), MutableStateFlow(inventory()), {
                frames.create().also { capture = it }.frame
            }, {})
        }
        var firstLease: AutoCloseable? = null
        var secondLease: AutoCloseable? = null
        try {
            owner.onOwner {
                firstLease = capture.frame.retain()
                secondLease = capture.frame.retain()
                val bitmap = capture.frame.bitmap.asSkiaBitmap()
                model.close()
                model.close()
                assertNull(model.state.value.preview)
                assertNull(model.selected())
                assertFalse(capture.image.isClosed)
                assertFalse(bitmap.isClosed)
                assertNotNull(capture.frame.sample(IntOffset(-4, -2)))
                assertFailsWith<IllegalStateException> { capture.frame.retain() }
                firstLease!!.close()
                firstLease!!.close()
                assertFalse(capture.image.isClosed)
                assertNotNull(capture.frame.sample(IntOffset(-4, -2)))
                secondLease!!.close()
                secondLease!!.close()
                assertTrue(capture.image.isClosed)
                assertTrue(bitmap.isClosed)
                assertFailsWith<IllegalStateException> { capture.frame.sample(IntOffset(-4, -2)) }
                assertTrue(owner.scope.isActive)
            }
        } finally {
            owner.onOwner { model.close(); firstLease?.close(); secondLease?.close(); frames.close() }
        }
    }

    @Test
    fun frozenSamplingReturnsExactOpaqueSrgbAtNegativeGlobalCoordinatesAndPixelEdges() = PortalLifecycleTestOwner().use { owner ->
        val frames = CpuFrames()
        try {
            owner.onOwner {
                val colors = intArrayOf(0xffff0000.toInt(), 0xff00ff00.toInt(), 0xff0000ff.toInt(),
                    0xff123456.toInt(), 0xff000000.toInt(), 0xffffffff.toInt())
                val bounds = IntRect(-4, -3, 2, 1)
                val capture = frames.create(bounds, IntSize(3, 2), colors)
                val frame = capture.frame
                assertEquals(IntSize(3, 2), frame.size)
                assertEquals(bounds, frame.logicalBounds)
                assertEquals(PortalColor(1.0, 0.0, 0.0), frame.sample(IntOffset(-4, -3)))
                assertEquals(PortalColor(1.0, 0.0, 0.0), frame.sample(IntOffset(-3, -2)))
                assertEquals(PortalColor(0.0, 1.0, 0.0), frame.sample(IntOffset(-2, -3)))
                assertEquals(PortalColor(0.0, 0.0, 1.0), frame.sample(IntOffset(1, -2)))
                assertEquals(PortalColor(0x12 / 255.0, 0x34 / 255.0, 0x56 / 255.0), frame.sample(IntOffset(-4, -1)))
                assertEquals(PortalColor(0.0, 0.0, 0.0), frame.sample(IntOffset(-1, 0)))
                assertEquals(PortalColor(1.0, 1.0, 1.0), frame.sample(IntOffset(1, 0)))
                val bitmapPixels = IntArray(6)
                frame.bitmap.readPixels(bitmapPixels)
                assertContentEquals(colors, bitmapPixels, "the displayed frozen bitmap must keep full alpha and the captured sRGB channels")
                for (point in listOf(IntOffset(-5, -3), IntOffset(-4, -4), IntOffset(2, 0), IntOffset(1, 1))) {
                    assertFailsWith<IllegalArgumentException> { frame.sample(point) }
                }
            }
        } finally {
            owner.onOwner { frames.close() }
        }
    }

    @Test
    fun frozenCpuSnapshotNeverSamplesLaterChangesToTheSourceSurface() = PortalLifecycleTestOwner().use { owner ->
        owner.onOwner {
            Surface.makeRasterN32Premul(2, 2).use { surface ->
                surface.canvas.clear(0xff2468ac.toInt())
                val image = surface.makeImageSnapshot()
                val frame = try { PortalFrozenFrame(image, IntRect(-2, -1, 0, 1)) } catch (error: Throwable) {
                    image.close()
                    throw error
                }
                try {
                    surface.canvas.clear(0xfffedcba.toInt())
                    assertEquals(PortalColor(0x24 / 255.0, 0x68 / 255.0, 0xac / 255.0), frame.sample(IntOffset(-2, -1)))
                    assertEquals(PortalColor(0x24 / 255.0, 0x68 / 255.0, 0xac / 255.0), frame.sample(IntOffset(-1, 0)))
                } finally { frame.close() }
                assertTrue(image.isClosed)
            }
        }
    }

    private data class CpuFrame(val image: Image, val frame: PortalFrozenFrame)

    private class CpuFrames : AutoCloseable {
        private val captures = mutableListOf<CpuFrame>()

        fun create(
            bounds: IntRect = DesktopBounds,
            size: IntSize = bounds.size,
            colors: IntArray = IntArray(size.width * size.height) { 0xff13579b.toInt() },
        ): CpuFrame {
            require(colors.size == size.width * size.height)
            val rgba = ByteArray(colors.size * 4)
            colors.forEachIndexed { index, argb ->
                rgba[index * 4] = (argb ushr 16).toByte()
                rgba[index * 4 + 1] = (argb ushr 8).toByte()
                rgba[index * 4 + 2] = argb.toByte()
                rgba[index * 4 + 3] = (argb ushr 24).toByte()
            }
            val image = Image.makeRaster(ImageInfo(size.width, size.height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL, ColorSpace.sRGB), rgba, size.width * 4)
            val frame = try { PortalFrozenFrame(image, bounds) } catch (error: Throwable) {
                image.close()
                throw error
            }
            return CpuFrame(image, frame).also(captures::add)
        }

        override fun close() { captures.forEach { it.frame.close() } }
    }

    private class PendingPreview(val selection: CaptureSelection, val capture: CpuFrame, private val continuation: Continuation<PortalFrozenFrame>) {
        var delivered = false
            private set

        fun deliver() {
            check(!delivered)
            delivered = true
            continuation.resume(capture.frame)
        }
    }

    private companion object {
        val DesktopBounds = IntRect(-4, -2, 4, 2)
        val Monitor = CaptureSource.Monitor(OutputId(1))
        val FirstWindow = CaptureSource.Window(WindowId(11))
        val SecondWindow = CaptureSource.Window(WindowId(12))
        val firstSelection = CaptureSelection.Source(FirstWindow)
        val secondSelection = CaptureSelection.Source(SecondWindow)

        fun inventory() = CaptureInventory(DesktopBounds, listOf(
            snapshot(Monitor, DesktopBounds), snapshot(FirstWindow, IntRect(0, 0, 3, 2)), snapshot(SecondWindow, IntRect(0, 0, 2, 2)),
        ), FirstWindow.window)

        fun snapshot(source: CaptureSource, bounds: IntRect) = CaptureSourceSnapshot(source, source.toString(), null, bounds, 1, 1, 1)
    }
}

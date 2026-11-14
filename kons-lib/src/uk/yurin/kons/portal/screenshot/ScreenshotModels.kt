package uk.yurin.kons.portal.screenshot

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.skia.Image
import org.jetbrains.skia.Pixmap
import uk.yurin.kons.capture.CaptureInventory
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureUnavailableException
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.portal.request.portalCleanup

/** XML version 3 defines individual values here, never combinations of target bits. */
enum class ScreenshotTarget(val wireValue: UInt) {
    Screen(1u), Window(2u), Area(4u), ActiveWindow(8u),
}

data class ScreenshotParameters(
    val target: ScreenshotTarget? = null,
    val interactive: Boolean = false,
    val modalHint: Boolean = true,
    val permissionStoreChecked: Boolean = false,
)

data class PortalColor(val red: Double, val green: Double, val blue: Double)

/**
 * A real CPU snapshot captured before the picker is drawn. Coordinates and samples always refer to
 * this immutable frame, not the live desktop, magnifier, crosshair or later scene recordings.
 * A composable retains a lease until disposal so cancelling a request cannot free a displayed image.
 */
class PortalFrozenFrame private constructor(
    private val pixels: FrozenPixels,
    val logicalBounds: IntRect,
    private val pixelBounds: IntRect,
) : AutoCloseable {
    constructor(image: Image, logicalBounds: IntRect) : this(
        FrozenPixels(image, logicalBounds), logicalBounds, IntRect(0, 0, image.width, image.height),
    )

    /** Immutable views share pixels; UI draws the selected rectangle without another readback/copy. */
    val bitmap: ImageBitmap get() = pixels.bitmap
    val pixelOffset: IntOffset = pixelBounds.topLeft
    val size: IntSize = pixelBounds.size
    private var leases = 0
    private var closing = false
    private var disposed = false

    init { pixels.references++ }

    internal fun view(bounds: IntRect): PortalFrozenFrame {
        assertOwner()
        check(!disposed) { "The frozen capture has ended" }
        require(size == logicalBounds.size) { "Preview views require one pixel per logical unit" }
        require(bounds.width > 0 && bounds.height > 0 && bounds.left >= logicalBounds.left &&
            bounds.top >= logicalBounds.top && bounds.right <= logicalBounds.right && bounds.bottom <= logicalBounds.bottom) {
            "The preview source lies outside the frozen desktop"
        }
        val left = pixelBounds.left + (bounds.left.toLong() - logicalBounds.left).toInt()
        val top = pixelBounds.top + (bounds.top.toLong() - logicalBounds.top).toInt()
        return PortalFrozenFrame(pixels, bounds, IntRect(left, top, left + bounds.width, top + bounds.height))
    }

    fun retain(): AutoCloseable {
        assertOwner()
        check(!closing) { "The frozen capture has ended" }
        leases++
        var released = false
        return AutoCloseable {
            assertOwner()
            if (!released) {
                released = true
                leases--
                disposeIfUnused()
            }
        }
    }

    fun sample(point: IntOffset): PortalColor {
        assertOwner()
        check(!disposed) { "The frozen capture has ended" }
        require(point.x >= logicalBounds.left && point.x < logicalBounds.right &&
            point.y >= logicalBounds.top && point.y < logicalBounds.bottom) { "The selected pixel is outside the captured desktop" }
        val x = pixelOffset.x + ((point.x.toLong() - logicalBounds.left) * size.width / logicalBounds.width).toInt()
        val y = pixelOffset.y + ((point.y.toLong() - logicalBounds.top) * size.height / logicalBounds.height).toInt()
        val argb = pixels.pixmap.getColor(x, y)
        return PortalColor(((argb ushr 16) and 255) / 255.0, ((argb ushr 8) and 255) / 255.0, (argb and 255) / 255.0)
    }

    override fun close() {
        assertOwner()
        closing = true
        disposeIfUnused()
    }

    private fun disposeIfUnused() {
        if (!closing || disposed || leases != 0) return
        disposed = true
        if (--pixels.references == 0) pixels.close()
    }

    private fun assertOwner() = check(Thread.currentThread() === pixels.owner) { "Capture images belong to the compositor owner" }

    private class FrozenPixels(private val image: Image, bounds: IntRect) : AutoCloseable {
        val owner: Thread = Thread.currentThread()
        init { require(bounds.width > 0 && bounds.height > 0 && image.width > 0 && image.height > 0) }
        val pixmap: Pixmap = image.peekPixels() ?: throw CaptureUnavailableException("The captured frame is not CPU-readable")
        val bitmap: ImageBitmap = try {
            image.toComposeImageBitmap()
        } catch (failure: Throwable) {
            pixmap.close()
            throw failure
        }
        var references = 0
        override fun close() {
            var failure: Throwable? = null
            failure = portalCleanup(failure) { pixmap.close() }
            failure = portalCleanup(failure) { bitmap.asSkiaBitmap().close() }
            failure = portalCleanup(failure) { image.close() }
            failure?.let { throw it }
        }
    }
}

data class PortalScreenshotState(
    val inventory: CaptureInventory,
    val target: ScreenshotTarget,
    val selection: CaptureSelection?,
    val preview: PortalFrozenFrame? = null,
    val loadingPreview: Boolean = false,
    val error: String? = null,
    val canConfirm: Boolean = false,
)

/** Selection state is owner-confined; live source identity is revalidated before final capture. */
class PortalScreenshotModel(
    private val scope: CoroutineScope,
    val parameters: ScreenshotParameters,
    inventory: StateFlow<CaptureInventory>,
    private val capturePreview: suspend (CaptureSelection) -> PortalFrozenFrame,
    private val sourceUnavailable: () -> Unit,
) : AutoCloseable {
    val activeWindow: WindowId? = inventory.value.activeWindow
    val selectableTargets: List<ScreenshotTarget> = if (parameters.target == null && parameters.interactive) ScreenshotTarget.entries
        else listOf(parameters.target ?: ScreenshotTarget.Screen)
    private val published = MutableStateFlow(PortalScreenshotState(
        inventory.value,
        parameters.target ?: ScreenshotTarget.Screen,
        defaultSelection(parameters.target ?: ScreenshotTarget.Screen),
    ))
    val state: StateFlow<PortalScreenshotState> = published.asStateFlow()
    private var previewJob: Job? = null
    private var previewKey: CaptureSelection? = null
    private var generation = 0L
    private var closed = false
    private val observer: Job

    init {
        refreshPreview()
        observer = scope.launch {
            inventory.collect { next ->
                if (closed) return@collect
                val old = published.value
                if (next == old.inventory) return@collect
                if (old.selection != null && !isAvailable(old.selection, next)) {
                    published.value = old.copy(inventory = next, canConfirm = false, error = "所选来源已不可用")
                    sourceUnavailable()
                } else {
                    published.value = old.copy(inventory = next)
                    updateConfirm()
                }
            }
        }
    }

    fun chooseTarget(target: ScreenshotTarget) {
        check(!closed)
        if (target !in selectableTargets || target == published.value.target) return
        published.value = published.value.copy(target = target, selection = defaultSelection(target), error = null)
        refreshPreview()
    }

    fun select(selection: CaptureSelection) {
        check(!closed)
        if (!allowed(selection, published.value.target) || !isAvailable(selection, published.value.inventory)) return
        published.value = published.value.copy(selection = selection, error = null)
        refreshPreview()
    }

    fun selected(): CaptureSelection? = published.value.selection?.takeIf {
        published.value.canConfirm && allowed(it, published.value.target) && isAvailable(it, published.value.inventory)
    }

    internal fun validate(selection: CaptureSelection) {
        require(allowed(selection, published.value.target)) { "The selected source does not match the screenshot target" }
        require(isAvailable(selection, published.value.inventory)) { "The selected capture source is unavailable" }
        require(published.value.selection == selection) { "The screenshot selection was not confirmed" }
        require(published.value.canConfirm) { "The screenshot preview is not ready for confirmation" }
    }

    private fun defaultSelection(target: ScreenshotTarget): CaptureSelection? = when (target) {
        ScreenshotTarget.Screen -> CaptureSelection.Desktop
        ScreenshotTarget.ActiveWindow -> activeWindow?.let { CaptureSelection.Source(CaptureSource.Window(it)) }
        ScreenshotTarget.Window, ScreenshotTarget.Area -> null
    }

    private fun allowed(selection: CaptureSelection, target: ScreenshotTarget): Boolean = when (target) {
        ScreenshotTarget.Screen -> selection == CaptureSelection.Desktop ||
            (parameters.interactive && (selection as? CaptureSelection.Source)?.source is CaptureSource.Monitor)
        ScreenshotTarget.Window -> (selection as? CaptureSelection.Source)?.source is CaptureSource.Window
        ScreenshotTarget.Area -> selection is CaptureSelection.Area
        ScreenshotTarget.ActiveWindow -> (selection as? CaptureSelection.Source)?.source == activeWindow?.let { CaptureSource.Window(it) }
    }

    private fun refreshPreview() {
        val current = published.value
        val selection = if (current.target == ScreenshotTarget.Area) CaptureSelection.Desktop else current.selection
        if (previewKey == selection && (current.loadingPreview || current.preview != null)) {
            updateConfirm()
            return
        }
        val version = ++generation
        previewJob?.cancel()
        previewKey = selection
        val previous = current.preview
        published.value = current.copy(preview = null, loadingPreview = selection != null, error = null, canConfirm = false)
        previous?.close()
        if (selection == null) return
        if (!isAvailable(selection, current.inventory)) {
            published.value = published.value.copy(loadingPreview = false, error = "没有可捕获的来源")
            return
        }
        previewJob = scope.launch {
            var frame: PortalFrozenFrame? = null
            try {
                frame = capturePreview(selection)
                if (closed || version != generation) return@launch
                published.value = published.value.copy(preview = frame, loadingPreview = false, error = null)
                frame = null
                updateConfirm()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                if (!closed && version == generation) published.value = published.value.copy(
                    loadingPreview = false, error = error.message ?: "无法读取预览", canConfirm = false,
                )
            } finally {
                frame?.close()
            }
        }
    }

    private fun updateConfirm() {
        val current = published.value
        published.value = current.copy(canConfirm = current.preview != null && !current.loadingPreview &&
            current.selection?.let { allowed(it, current.target) && isAvailable(it, current.inventory) } == true)
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        observer.cancel()
        previewJob?.cancel()
        published.value.preview?.close()
        published.value = published.value.copy(preview = null, canConfirm = false)
    }
}

internal fun isAvailable(selection: CaptureSelection, inventory: CaptureInventory): Boolean = when (selection) {
    is CaptureSelection.Source -> inventory.sources.any { it.source == selection.source && it.size.width > 0 && it.size.height > 0 }
    CaptureSelection.Desktop -> inventory.desktopBounds.width > 0 && inventory.desktopBounds.height > 0 &&
        inventory.sources.any { it.source is CaptureSource.Monitor }
    is CaptureSelection.Area -> selection.bounds.width > 0 && selection.bounds.height > 0 &&
        selection.bounds.left >= inventory.desktopBounds.left && selection.bounds.top >= inventory.desktopBounds.top &&
        selection.bounds.right <= inventory.desktopBounds.right && selection.bounds.bottom <= inventory.desktopBounds.bottom &&
        isAvailable(CaptureSelection.Desktop, inventory)
}

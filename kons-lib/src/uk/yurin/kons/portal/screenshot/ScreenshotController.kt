package uk.yurin.kons.portal.screenshot

import androidx.compose.ui.unit.IntRect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.skia.Image
import kotlinx.coroutines.suspendCancellableCoroutine
import uk.yurin.kons.capture.CaptureCursorMode
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureTarget
import uk.yurin.kons.capture.CaptureUnavailableException
import uk.yurin.kons.capture.encodeScreenshotPng
import uk.yurin.kons.portal.request.portalCleanup

/** Actual compositor capture is required; this controller has no desktop/image fallback. */
class ScreenshotController(
    private val scope: CoroutineScope,
    private val capture: CaptureService,
    internal val files: PortalScreenshotFiles = PortalScreenshotFiles(),
) : AutoCloseable {
    private val owner = Thread.currentThread()
    private val targets = LinkedHashSet<CaptureTarget>()
    private val models = LinkedHashSet<PortalScreenshotModel>()
    private val frozenFrames = LinkedHashSet<PortalFrozenFrame>()
    private var closed = false

    internal suspend fun <T> withScreenshotModel(
        requestScope: CoroutineScope,
        parameters: ScreenshotParameters,
        sourceUnavailable: () -> Unit,
        operation: suspend (PortalScreenshotModel) -> T,
    ): T {
        ensureOpen()
        val inventory = capture.inventory.value
        val requested = parameters.target ?: ScreenshotTarget.Screen
        val available = when (requested) {
            ScreenshotTarget.Screen, ScreenshotTarget.Area -> isAvailable(CaptureSelection.Desktop, inventory)
            ScreenshotTarget.Window -> inventory.sources.any { it.source is CaptureSource.Window }
            ScreenshotTarget.ActiveWindow -> inventory.activeWindow?.let {
                isAvailable(CaptureSelection.Source(CaptureSource.Window(it)), inventory)
            } == true
        }
        if (!available) throw CaptureUnavailableException("No source is available for the requested screenshot target")
        var desktopPreview: PortalFrozenFrame? = null
        var desktopLease: AutoCloseable? = null
        // activeWindow is snapshotted by this constructor, before any authorization UI is queued.
        val model = PortalScreenshotModel(requestScope, parameters, capture.inventory, { selection ->
            if ((selection as? CaptureSelection.Source)?.source is CaptureSource.Window) {
                snapshot(requestScope, selection, afterNextRecording = false)
            } else {
                val existing = desktopPreview
                val desktop = existing ?: snapshot(requestScope, CaptureSelection.Desktop, afterNextRecording = true).also {
                    desktopPreview = it
                    desktopLease = it.retain()
                }
                val bounds = when (selection) {
                    CaptureSelection.Desktop -> desktop.logicalBounds
                    is CaptureSelection.Area -> selection.bounds
                    is CaptureSelection.Source -> capture.inventory.value.sources.singleOrNull { it.source == selection.source }?.logicalBounds
                        ?: throw CaptureUnavailableException("The preview source disappeared")
                }
                if (existing == null && bounds == desktop.logicalBounds) desktop else desktop.view(bounds)
            }
        }, sourceUnavailable)
        models.add(model)
        try {
            // Finish the first clean preview before queueing UI. Later monitor/area choices use
            // immutable views of those same pixels, rather than recording this authorization.
            val initial = model.state.first { !it.loadingPreview }
            initial.error?.let { throw CaptureUnavailableException(it) }
            return operation(model)
        } finally {
            models.remove(model)
            var failure: Throwable? = null
            failure = portalCleanup(failure) { model.close() }
            failure = portalCleanup(failure) { desktopPreview?.close() }
            failure = portalCleanup(failure) { desktopLease?.close() }
            failure?.let { throw it }
        }
    }

    internal suspend fun screenshotPng(requestScope: CoroutineScope, selection: CaptureSelection): ByteArray =
        captureImage(requestScope, selection, afterNextRecording = true).use { encodeScreenshotPng(it.image) }

    internal suspend fun freezeDesktop(requestScope: CoroutineScope): PortalFrozenFrame =
        snapshot(requestScope, CaptureSelection.Desktop, afterNextRecording = true).also { frozenFrames.add(it) }

    internal fun releaseFrozen(frame: PortalFrozenFrame) {
        assertOwner()
        if (frozenFrames.remove(frame)) frame.close()
    }

    internal suspend fun <T> withFrozenDesktop(
        frame: PortalFrozenFrame,
        operation: suspend (PortalFrozenFrame) -> T,
    ): T = coroutineScope {
        ensureOpen()
        check(frame in frozenFrames) { "The frozen desktop has ended" }
        val monitors = capture.inventory.value.sources.mapNotNull { it.source as? CaptureSource.Monitor }.toSet()
        val sourceObserver = launch {
            capture.inventory.collect { inventory ->
                if (!isAvailable(CaptureSelection.Desktop, inventory) ||
                    monitors.any { source -> inventory.sources.none { it.source == source } }
                ) throw CaptureUnavailableException("A frozen desktop source disappeared")
            }
        }
        try {
            operation(frame)
        } finally {
            sourceObserver.cancel()
            releaseFrozen(frame)
        }
    }

    private suspend fun snapshot(
        requestScope: CoroutineScope,
        selection: CaptureSelection,
        afterNextRecording: Boolean,
    ): PortalFrozenFrame {
        val captured = captureImage(requestScope, selection, afterNextRecording)
        try {
            return PortalFrozenFrame(captured.image, captured.bounds)
        } catch (failure: Throwable) {
            captured.close()
            throw failure
        }
    }

    private suspend fun captureImage(
        requestScope: CoroutineScope,
        selection: CaptureSelection,
        afterNextRecording: Boolean,
    ): CapturedImage {
        ensureOpen()
        val target = capture.createTarget(requestScope, selection, CaptureCursorMode.Hidden)
        targets.add(target)
        try {
            // Materialize the one-shot CPU image inside the render-batch callback. A resumed
            // coroutine may run after focus/animation invalidates the live content generation.
            return suspendCancellableCoroutine { continuation ->
                target.requestFrame(afterNextRecording) { result ->
                    try {
                        val frame = result.getOrThrow()
                        check(frame.isCurrent()) { "The capture source changed before readback" }
                        val image = frame.snapshotImage() ?: throw CaptureUnavailableException("GPU capture readback failed")
                        val captured = try {
                            CapturedImage(image, frame.logicalBounds)
                        } catch (failure: Throwable) {
                            image.close()
                            throw failure
                        }
                        continuation.resume(captured) { _, discarded, _ -> discarded.close() }
                    } catch (failure: Throwable) {
                        continuation.resumeWith(Result.failure(failure))
                    }
                }
            }
        } finally {
            targets.remove(target)
            target.close()
        }
    }

    private class CapturedImage(val image: Image, val bounds: IntRect) : AutoCloseable {
        override fun close() = image.close()
    }

    override fun close() {
        assertOwner()
        if (closed) return
        closed = true
        var failure: Throwable? = null
        for (model in models.toList()) failure = portalCleanup(failure) { model.close() }
        models.clear()
        for (frame in frozenFrames.toList()) failure = portalCleanup(failure) { frame.close() }
        frozenFrames.clear()
        for (target in targets.toList()) failure = portalCleanup(failure) { target.close() }
        targets.clear()
        failure = portalCleanup(failure) { files.close() }
        failure?.let { throw it }
    }

    suspend fun awaitClosed() = files.awaitClosed()

    private fun ensureOpen() {
        assertOwner()
        check(!closed && scope.coroutineContext[Job]?.isActive == true) { "The screenshot controller is closed" }
    }

    private fun assertOwner() = check(Thread.currentThread() === owner) { "Screenshot operations belong to the compositor owner" }
}

package uk.yurin.kons.capture

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import java.lang.foreign.MemorySegment
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.skia.Image
import uk.yurin.skiko.wlroots.WlrootsCaptureTarget
import uk.yurin.wlroots.OutputId
import uk.yurin.wlroots.RendererLostException

/**
 * One scope-owned, reusable GPU target. Drawing happens in the normal shared render batch, outside
 * any consumer lock. A frame can subsequently be revalidated and read directly into a PipeWire
 * mapping while that consumer holds its loop lock. No native source object leaves the owner.
 */
class CaptureTarget internal constructor(
    private val service: CaptureService,
    internal val selection: CaptureSelection,
    internal val cursorMode: CaptureCursorMode,
) : AutoCloseable {
    private val published = MutableStateFlow(CaptureTargetState(null))
    val state: StateFlow<CaptureTargetState> = published.asStateFlow()
    private var gpu: WlrootsCaptureTarget? = null
    private var parent: DisposableHandle? = null
    private val locks = LinkedHashMap<OutputId, AutoCloseable>()
    private val pending = LinkedHashSet<FrameRequest>()
    private var drawn: CaptureSourceSnapshot? = null
    private var closed = false

    internal fun attach(job: Job) {
        parent = job.invokeOnCompletion {
            service.defer(Runnable { close() })
        }
    }

    internal fun refresh() {
        service.assertOwner()
        if (closed) return
        val snapshot = service.snapshot(selection, cursorMode, published.value.source)
        if (snapshot == null) {
            fail(CaptureUnavailableException("Capture source is unavailable"))
            return
        }
        if (published.value.source != snapshot || published.value.failure != null) {
            published.value = CaptureTargetState(snapshot)
        }
        syncCursorLocks()
    }

    internal fun syncCursorLocks() {
        if (closed || cursorMode != CaptureCursorMode.Embedded) return
        val source = (selection as? CaptureSelection.Source)?.source
        val outputs = service.outputs().filter { output ->
            output.isAlive && output.state.value.enabled &&
                (source !is CaptureSource.Monitor || output.id == source.output)
        }
        val ids = outputs.mapTo(HashSet()) { it.id }
        val stale = locks.keys.filter { it !in ids }
        for (id in stale) locks.remove(id)?.close()
        for (output in outputs) {
            if (output.id !in locks) locks[output.id] = output.lockSoftwareCursors()
        }
    }

    /**
     * Schedules, never synchronously records, a frame. afterNextRecording is the authorization-UI
     * removal barrier: even a cached/clean desktop must complete a subsequent normal recording.
     * Closing the returned handle cancels this request without closing the reusable target.
     */
    fun requestFrame(
        afterNextRecording: Boolean = false,
        callback: (Result<CaptureFrame>) -> Unit,
    ): AutoCloseable {
        service.assertOwner()
        if (closed) {
            callback(Result.failure(published.value.failure ?: CaptureUnavailableException("Capture target is closed")))
            return AutoCloseable { }
        }
        val request = FrameRequest(callback)
        pending.add(request)
        request.native = service.graphics.requestCapture(
            needsDesktop = (selection as? CaptureSelection.Source)?.source !is CaptureSource.Window,
            afterNextRecording = afterNextRecording,
        ) { batch ->
            if (!request.active || closed) return@requestCapture
            val result = batch.fold(
                onSuccess = { frame ->
                    runCatching {
                        val before = service.snapshot(selection, cursorMode, drawn ?: published.value.source)
                            ?: throw CaptureUnavailableException("Capture source disappeared")
                        val target = gpu ?: service.graphics.createCaptureTarget().also { gpu = it }
                        if (drawn != before || target.width != before.size.width || target.height != before.size.height) {
                            check(service.draw(this, target, before)) { "GPU capture could not draw the selected source" }
                            check(service.isCurrent(selection, cursorMode, before)) { "Capture source changed during drawing" }
                            drawn = before
                        }
                        if (published.value.source !== before || published.value.failure != null) {
                            published.value = CaptureTargetState(before)
                        }
                        service.frameCaptured(before.source, frame.frameTimeNanos)
                        CaptureFrame(this, before, target.allocationGeneration, frame.frameTimeNanos)
                    }
                },
                onFailure = { Result.failure(it) },
            )
            result.exceptionOrNull()?.let { failure ->
                if (failure is RendererLostException) service.rendererLost(failure)
                if (!closed) published.value = CaptureTargetState(published.value.source, failure = failure)
            }
            request.complete(result)
        }
        return AutoCloseable {
            service.assertOwner()
            request.cancel()
        }
    }

    suspend fun capture(afterNextRecording: Boolean = false): CaptureFrame = suspendCancellableCoroutine { continuation ->
        service.assertOwner()
        val request = requestFrame(afterNextRecording) { result ->
            continuation.resumeWith(result)
        }
        continuation.invokeOnCancellation {
            service.defer(Runnable { request.close() })
        }
    }

    internal fun isCurrent(frame: CaptureFrame): Boolean {
        service.assertOwner()
        if (closed) return false
        val target = gpu ?: return false
        return service.isCurrent(selection, cursorMode, frame.snapshot) && drawn == frame.snapshot &&
            target.allocationGeneration == frame.allocationGeneration &&
            target.width == frame.size.width && target.height == frame.size.height
    }

    internal fun readPixels(frame: CaptureFrame, destination: MemorySegment, strideBytes: Int): Boolean {
        service.assertOwner()
        if (!isCurrent(frame)) return false
        val read = gpu?.readPixelsInto(destination, strideBytes) == true
        if (!read) published.value = CaptureTargetState(published.value.source, failure = CaptureUnavailableException("GPU pixel readback failed"))
        return read
    }

    internal fun snapshotImage(frame: CaptureFrame): Image? {
        service.assertOwner()
        if (!isCurrent(frame)) return null
        val image = gpu?.snapshotImage()
        if (image == null) published.value = CaptureTargetState(published.value.source, failure = CaptureUnavailableException("GPU image snapshot failed"))
        return image
    }

    internal fun fail(failure: Throwable) = finishClose(failure)
    override fun close() = finishClose(null)

    private fun finishClose(failure: Throwable?) {
        service.assertOwner()
        if (closed) return
        closed = true
        parent?.dispose()
        parent = null
        published.value = CaptureTargetState(published.value.source, closed = true, failure = failure)
        val cancellation = failure ?: CaptureUnavailableException("Capture target closed")
        var cleanupFailure: Throwable? = null
        fun release(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = cleanupFailure
                if (previous == null) cleanupFailure = error else previous.addSuppressed(error)
            }
        }
        for (request in pending.toList()) release { request.complete(Result.failure(cancellation)) }
        for (lease in locks.values) release { lease.close() }
        locks.clear()
        release { gpu?.close() }
        gpu = null
        drawn = null
        service.forget(this)
        cleanupFailure?.let { throw it }
    }

    private inner class FrameRequest(val callback: (Result<CaptureFrame>) -> Unit) {
        var active = true
        var native: AutoCloseable? = null
        fun cancel() {
            if (!active) return
            active = false
            pending.remove(this)
            native?.close()
            native = null
        }
        fun complete(result: Result<CaptureFrame>) {
            if (!active) return
            cancel()
            callback(result)
        }
    }
}

/** Metadata and an owner-only read lease for the pixels most recently drawn into a target. */
class CaptureFrame internal constructor(
    private val target: CaptureTarget,
    internal val snapshot: CaptureSourceSnapshot,
    val allocationGeneration: Long,
    val frameTimeNanos: Long,
) {
    val logicalBounds: IntRect get() = snapshot.logicalBounds
    val size: IntSize get() = snapshot.size
    val sourceGeneration: Long get() = snapshot.sourceGeneration
    val sizeGeneration: Long get() = snapshot.sizeGeneration
    val contentGeneration: Long get() = snapshot.contentGeneration

    fun isCurrent(): Boolean = target.isCurrent(this)

    /** BGRA_8888, premultiplied sRGB, upright; caller owns capacity/stride and the memory lifetime. */
    fun readPixelsInto(destination: MemorySegment, strideBytes: Int): Boolean =
        target.readPixels(this, destination, strideBytes)

    /** Allocates a one-shot CPU image, owned/closed by the caller; never used by the video path. */
    fun snapshotImage(): Image? = target.snapshotImage(this)
}

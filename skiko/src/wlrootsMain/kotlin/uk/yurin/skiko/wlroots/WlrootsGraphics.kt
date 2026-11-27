package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Image
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skiko.SkikoRenderDelegate
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.RendererLostException
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_fbox
import uk.yurin.wlroots.ffm.generated.wlr_surface
import uk.yurin.wlroots.ffm.generated.wlr_surface_state

/**
 * GPU presentation and texture ownership for the wlroots host.
 *
 * This renderer is created and closed by the hosting layer, not by
 * [WlrootsBackend]. The host forwards `outputAdded`, `outputRemoved`,
 * `outputFrame` and `outputLayoutChanged` events to this object and closes it
 * before tearing the backend down.
 *
 * The delegate is invoked at most once per dirty presentation batch, with a
 * recording canvas covering the desktop rectangle. The resulting immutable
 * [Picture] is replayed to every ready output, so a frame shared by several
 * outputs never advances the Compose scene more than once. Unchanged output
 * refreshes reuse the cached picture.
 *
 * Native `frame` notifications are coalesced through one preallocated
 * dispatcher task and a per-output ready flag. Rendering, texture maintenance
 * and [WlrootsGpuContext.drainRetirements] all happen on the compositor owner
 * thread. There is no AWT frame clock and no windowing policy here.
 *
 * [close] must run on the owner thread. It releases the picture, surface
 * textures and output render targets before shutting down the Skia/EGL
 * context.
 */
public class WlrootsGraphics(
    private val backend: WlrootsBackend,
    private val delegate: SkikoRenderDelegate,
    private val onPresented: (WlrootsOutput, Long) -> Unit,
) : AutoCloseable {

    internal val gpu: WlrootsGpuContext = WlrootsGpuContext(backend)
    private val textures: SurfaceTextureStore = SurfaceTextureStore(gpu)

    /** Compositor-thread scratch for [drawSurface]; released with the renderer. */
    private val drawScratch = Arena.ofShared()
    private val sourceBox = wlr_fbox.allocate(drawScratch)

    private val renderers = LinkedHashMap<WlrootsOutput, WlrootsOutputRenderer>()
    private val ready = ArrayList<WlrootsOutputRenderer>(4)
    private val captureTargets = ArrayList<WlrootsCaptureTarget>()
    private val captureRenderers = LinkedHashMap<WlrootsOutput, WlrootsCaptureRenderer>()
    private val captureAllocator = WlrootsGpuBufferAllocator(gpu)
    private var captureRequests = ArrayList<CaptureRequest>()
    private var batchCaptures = ArrayList<CaptureRequest>()
    private var legacyDesktopTarget: WlrootsCaptureTarget? = null
    private var captureDepth = 0
    private val batchRunnable = Runnable { runBatch() }

    private var desktopBounds: NativeRect = backend.desktopBounds
    private var picture: Picture? = null
    private var pictureBounds: NativeRect? = null
    private var discardPicturePending = false
    private var recordedGeneration = 0L
    private var dirty: Boolean = true
    private var batchScheduled: Boolean = false
    private var batchRunning: Boolean = false
    private var closeRequested: Boolean = false
    private var closed: Boolean = false

    /** Changes only after a new desktop picture has been successfully recorded and cached. */
    public val recordingGeneration: Long
        get() {
            backend.assertThread()
            return recordedGeneration
        }

    internal val captureIsOpen: Boolean get() = !closed && !closeRequested

    public fun createCaptureTarget(): WlrootsCaptureTarget {
        backend.assertThread()
        check(captureIsOpen) { "Graphics is closed" }
        return WlrootsCaptureTarget(this).also { captureTargets.add(it) }
    }

    /**
     * Enqueues owner-thread capture work after the shared desktop recording.
     * No Compose recording or callback runs synchronously from this method.
     * Requests enqueued by a callback belong to the next deferred batch.
     */
    public fun requestCapture(
        needsDesktop: Boolean,
        afterNextRecording: Boolean = false,
        callback: (Result<WlrootsCaptureBatch>) -> Unit,
    ): AutoCloseable {
        backend.assertThread()
        val request = CaptureRequest(needsDesktop, if (afterNextRecording) recordedGeneration else -1L, callback)
        if (!captureIsOpen) {
            backend.dispatcher.defer(Runnable {
                request.complete(Result.failure(IllegalStateException("Graphics is closed")))
            })
            return request
        }
        captureRequests.add(request)
        if (afterNextRecording) dirty = true
        try {
            scheduleBatch()
        } catch (failure: Throwable) {
            request.close()
            throw failure
        }
        return request
    }

    internal fun beginCaptureOperation(): Boolean {
        backend.assertThread()
        if (!captureIsOpen) return false
        captureDepth++
        return true
    }

    internal fun endCaptureOperation() {
        backend.assertThread()
        check(captureDepth > 0)
        captureDepth--
        if (captureDepth == 0 && closeRequested && !batchRunning) finishClose()
    }

    internal fun beforeCaptureDraw() {
        textures.beforeDraw()
    }

    internal fun releaseCaptureTarget(target: WlrootsCaptureTarget) {
        captureTargets.remove(target)
        if (legacyDesktopTarget === target) legacyDesktopTarget = null
    }

    private inner class CaptureRequest(
        val needsDesktop: Boolean,
        val afterGeneration: Long,
        private var callback: ((Result<WlrootsCaptureBatch>) -> Unit)?,
    ) : AutoCloseable {
        val isPending: Boolean get() = callback != null

        fun complete(result: Result<WlrootsCaptureBatch>) {
            val consumer = callback ?: return
            callback = null
            try {
                consumer(result)
            } catch (failure: Throwable) {
                // A consumer error is local to its one-shot request. A lost
                // renderer must still preserve the backend's fatal invariant.
                if (failure is RendererLostException) backend.requestStop(failure)
            }
        }

        override fun close() {
            backend.assertThread()
            callback = null
            captureRequests.remove(this)
        }
    }

    /**
     * Returns the current presentation texture for a committed surface.
     * [generation] is the caller's content generation for that surface;
     * [sampling] selects the copy or borrow path, and the store decides
     * whether a cached texture is still valid.
     */
    public fun surfaceTexture(
        surface: MemorySegment,
        generation: Long,
        sampling: TextureSampling,
    ): SurfaceTexture? {
        backend.assertThread()
        if (closed || closeRequested) return null
        return textures.acquire(surface, generation, sampling)
    }

    /**
     * Draws one committed `wlr_surface` buffer in surface-local logical space.
     *
     * [x] and [y] are the surface's position in the containing window's
     * client-geometry coordinate space. The image returned by [surfaceTexture]
     * is raw buffer content: this method applies the committed buffer source
     * box (viewport), the logical surface size, and the Wayland buffer
     * transform (0..7) without any CPU readback. [Canvas] state is restored
     * before return.
     */
    public fun drawSurface(
        canvas: Canvas,
        surface: MemorySegment,
        generation: Long,
        x: Float,
        y: Float,
        sampling: TextureSampling = TextureSampling.Copy,
    ) {
        if (surface.address() == 0L || generation <= 0L) return
        val texture = surfaceTexture(surface, generation, sampling) ?: return
        val image = texture.image
        val state = wlr_surface.current(surface)

        // wlr_surface logical size: buffer size after inverse buffer transform
        // and buffer scale. This is the destination rectangle in
        // surface-local units.
        val width = wlr_surface_state.width(state)
        val height = wlr_surface_state.height(state)
        if (width <= 0 || height <= 0) return

        C.wlr_surface_get_buffer_source_box(surface, sourceBox)
        var srcX = wlr_fbox.x(sourceBox)
        var srcY = wlr_fbox.y(sourceBox)
        var srcWidth = wlr_fbox.width(sourceBox)
        var srcHeight = wlr_fbox.height(sourceBox)
        if (!(srcWidth > 0.0 && srcHeight > 0.0)) {
            srcX = 0.0
            srcY = 0.0
            srcWidth = image.width.toDouble()
            srcHeight = image.height.toDouble()
        }
        if (!(srcWidth > 0.0 && srcHeight > 0.0)) return

        val dstWidth = width.toFloat()
        val dstHeight = height.toFloat()
        val sourceWidth = srcWidth.toFloat()
        val sourceHeight = srcHeight.toFloat()

        // Scale factors for the two possible source->destination axis pairings.
        val straightX = dstWidth / sourceWidth
        val straightY = dstHeight / sourceHeight
        val rotatedX = dstWidth / sourceHeight
        val rotatedY = dstHeight / sourceWidth

        // Inverse of WL_OUTPUT_TRANSFORM_* applied to the source. Each case
        // maps the source-local rectangle [0,sourceWidth]x[0,sourceHeight]
        // exactly onto [x,x+dstWidth]x[y,y+dstHeight]. Skia's y axis points
        // down, so the positive rotation below is visually clockwise: the
        // inverse of the counter-clockwise content transform declared by
        // Wayland.
        var a = 0f
        var b = 0f
        var c = 0f
        var d = 0f
        var tx = x
        var ty = y
        when (wlr_surface_state.transform(state)) {
            0 -> { // normal
                a = straightX; d = straightY
            }
            1 -> { // 90 degrees counter-clockwise
                c = -rotatedX; b = rotatedY; tx = x + dstWidth
            }
            2 -> { // 180 degrees counter-clockwise
                a = -straightX; d = -straightY; tx = x + dstWidth; ty = y + dstHeight
            }
            3 -> { // 270 degrees counter-clockwise
                c = rotatedX; b = -rotatedY; ty = y + dstHeight
            }
            4 -> { // flipped
                a = -straightX; d = straightY; tx = x + dstWidth
            }
            5 -> { // flipped and 90 degrees counter-clockwise
                c = rotatedX; b = rotatedY
            }
            6 -> { // flipped and 180 degrees counter-clockwise
                a = straightX; d = -straightY; ty = y + dstHeight
            }
            7 -> { // flipped and 270 degrees counter-clockwise
                c = -rotatedX; b = -rotatedY; tx = x + dstWidth; ty = y + dstHeight
            }
            else -> {
                a = straightX; d = straightY
            }
        }

        canvas.save()
        try {
            canvas.concat(Matrix33(a, c, tx, b, d, ty, 0f, 0f, 1f))
            canvas.drawImageRect(
                image,
                Rect(srcX.toFloat(), srcY.toFloat(), srcX.toFloat() + sourceWidth, srcY.toFloat() + sourceHeight),
                Rect(0f, 0f, sourceWidth, sourceHeight),
                SamplingMode.LINEAR,
                null,
                true,
            )
        } finally {
            canvas.restore()
        }
    }

    /** Drops every cached presentation resource for a destroyed surface. */
    public fun forgetSurface(surface: MemorySegment) {
        backend.assertThread()
        if (closed || closeRequested) return
        textures.forget(surface)
    }

    /** Registers a newly created native output. Rendering starts on its first frame event. */
    public fun outputAdded(output: WlrootsOutput) {
        backend.assertThread()
        if (closed || closeRequested) return
        check(!output.handle.isNullAddress()) { "Cannot add an output without a native handle" }
        if (renderers.containsKey(output)) return
        renderers[output] = WlrootsOutputRenderer(backend, gpu, output)
        // The backend may have emitted the output's initial frame before this
        // renderer was attached. A scheduled frame is a no-op if one is pending.
        output.scheduleFrame()
    }

    /** Releases all GPU/cache state for an output that wlroots is destroying. */
    public fun outputRemoved(output: WlrootsOutput) {
        backend.assertThread()
        val renderer = renderers.remove(output)
        try {
            captureRenderers.remove(output)?.close()
        } finally {
            renderer?.close()
        }
    }

    /**
     * Marks the Compose scene dirty. Deliberately does not call
     * [WlrootsBackend.invalidateOutputs]: the hosting layer owns invalidation
     * scheduling and may coalesce it with its own frame work.
     */
    public fun contentChanged() {
        backend.assertThread()
        if (closed || closeRequested) return
        dirty = true
    }

    /**
     * Updates the global logical desktop rectangle. The recorded picture is
     * always normalized to this rectangle's origin. A new frame is requested
     * because an output layout change is not itself a native frame source.
     */
    public fun desktopChanged(bounds: NativeRect) {
        backend.assertThread()
        if (closed || closeRequested) return
        val boundsChanged = bounds != desktopBounds
        desktopBounds = bounds
        dirty = true
        if (boundsChanged && (bounds.width <= 0 || bounds.height <= 0)) {
            if (batchRunning) discardPicturePending = true else discardPicture()
        }
        backend.invalidateOutputs()
    }

    /**
     * Reports that an output is ready for a frame. The event only sets a ready
     * flag; the shared preallocated runnable renders every ready output with a
     * single Compose recording.
     */
    public fun frame(output: WlrootsOutput) {
        backend.assertThread()
        if (closed || closeRequested) return
        if (!output.isAlive) return
        val renderer = renderers[output] ?: return
        if (!renderer.isOpen) return
        renderer.frameReady = true
        scheduleBatch()
    }

    private fun scheduleBatch() {
        if (batchScheduled || closed || closeRequested) return
        batchScheduled = true
        backend.dispatcher.defer(batchRunnable)
    }

    private fun runBatch() {
        backend.assertThread()
        batchScheduled = false
        if (closed || closeRequested) return

        batchRunning = true
        val captures = captureRequests
        captureRequests = batchCaptures
        batchCaptures = captures
        try {
            ready.clear()
            for (renderer in renderers.values) {
                if (renderer.frameReady) {
                    renderer.frameReady = false
                    if (renderer.isOpen) ready.add(renderer)
                }
            }
            if (ready.isEmpty() && captures.isEmpty()) return

            val frameTimeNanos = System.nanoTime()
            val hasDesktop = desktopBounds.width > 0 && desktopBounds.height > 0
            var needsDesktop = ready.isNotEmpty()
            var waitsForRecording = false
            for (request in captures) {
                if (!request.isPending) continue
                if (request.needsDesktop) needsDesktop = true
                if (request.afterGeneration >= 0L && hasDesktop) waitsForRecording = true
            }
            var desktopFailure: Throwable? = null
            if ((needsDesktop || waitsForRecording) && hasDesktop &&
                (dirty || picture == null || waitsForRecording)
            ) {
                // Invalidation during the delegate must stay dirty for the
                // next batch; every consumer below shares this one recording.
                dirty = false
                try {
                    if (!recordPicture(frameTimeNanos)) {
                        dirty = true
                        desktopFailure = IllegalStateException("The desktop changed while recording")
                    }
                } catch (failure: Throwable) {
                    dirty = true
                    desktopFailure = failure
                    if (ready.isNotEmpty() || failure is RendererLostException) backend.requestStop(failure)
                }
            } else if ((needsDesktop || waitsForRecording) && !hasDesktop) {
                desktopFailure = IllegalStateException("No desktop is available for capture")
            }
            val currentPicture = if (!discardPicturePending && pictureBounds == desktopBounds) picture else null
            if ((needsDesktop || waitsForRecording) && currentPicture == null && desktopFailure == null) {
                desktopFailure = IllegalStateException("No recorded desktop is available for capture")
            }

            var retryFrame = false
            if (currentPicture != null && desktopFailure == null) {
                for (renderer in ready) {
                    if (closed || closeRequested) break
                    if (!renderer.isOpen || !renderer.output.isAlive) continue
                    textures.beforeDraw()
                    val presented = renderer.render(currentPicture, desktopBounds)
                    if (presented) {
                        if (!closeRequested) {
                            try {
                                onPresented(renderer.output, frameTimeNanos)
                            } catch (failure: Throwable) {
                                backend.requestStop(failure)
                            }
                        }
                    } else if (renderer.isOpen) {
                        retryFrame = true
                    }
                }
            }

            val batch = if (captures.isNotEmpty()) WlrootsCaptureBatch(frameTimeNanos, recordedGeneration) else null
            for (request in captures) {
                if (!request.isPending) continue
                val requiresRecording = request.afterGeneration >= 0L &&
                    desktopBounds.width > 0 && desktopBounds.height > 0
                val failure = when {
                    !captureIsOpen -> IllegalStateException("Graphics closed before capture completed")
                    backend.isRendererLost -> RendererLostException("The wlroots renderer is no longer usable")
                    request.needsDesktop && desktopFailure != null -> desktopFailure
                    requiresRecording && desktopFailure != null -> desktopFailure
                    request.needsDesktop && (picture == null || pictureBounds != desktopBounds || discardPicturePending) ->
                        IllegalStateException("No recorded desktop is available for capture")
                    requiresRecording && request.afterGeneration >= recordedGeneration ->
                        desktopFailure ?: IllegalStateException("No new desktop recording is available for capture")
                    else -> null
                }
                request.complete(if (failure == null) Result.success(checkNotNull(batch)) else Result.failure(failure))
            }

            if (captureIsOpen && !backend.isRendererLost) {
                gpu.drainRetirements()
                if (dirty || retryFrame) backend.invalidateOutputs()
            }
        } catch (failure: Throwable) {
            for (request in captures) request.complete(Result.failure(failure))
            backend.requestStop(failure)
        } finally {
            captures.clear()
            ready.clear()
            batchRunning = false
            if (discardPicturePending) discardPicture()
            if (closeRequested && !closed && captureDepth == 0) {
                finishClose()
            } else if (captureRequests.isNotEmpty()) {
                scheduleBatch()
            }
        }
    }

    private fun recordPicture(frameTimeNanos: Long): Boolean {
        val recordingBounds = desktopBounds
        val width = recordingBounds.width
        val height = recordingBounds.height
        if (width <= 0 || height <= 0) return false

        val previous = picture
        val recorder = PictureRecorder()
        val recorded = try {
            val canvas = recorder.beginRecording(0f, 0f, width.toFloat(), height.toFloat())
            delegate.onRender(canvas, width, height, frameTimeNanos)
            recorder.finishRecordingAsPicture()
        } finally {
            recorder.close()
        }
        if (!captureIsOpen || desktopBounds != recordingBounds) {
            recorded.close()
            return false
        }
        picture = recorded
        pictureBounds = recordingBounds
        discardPicturePending = false
        recordedGeneration++
        if (previous != null) {
            try {
                previous.close()
            } catch (failure: Throwable) {
                backend.requestStop(failure)
            }
        }
        return true
    }

    private fun discardPicture() {
        discardPicturePending = false
        val previous = picture
        picture = null
        pictureBounds = null
        if (previous != null) {
            try {
                previous.close()
            } catch (failure: Throwable) {
                backend.requestStop(failure)
            }
        }
    }

    /** Replays only the cached desktop, clipped to the requested upright logical bounds. */
    public fun drawDesktopCapture(target: WlrootsCaptureTarget, bounds: NativeRect): Boolean {
        backend.assertThread()
        require(target.graphics === this) { "A capture target belongs to different graphics" }
        if (!captureIsOpen || discardPicturePending || pictureBounds != desktopBounds) return false
        val current = picture ?: return false
        val desktop = desktopBounds
        if (desktop.width <= 0 || desktop.height <= 0 || bounds.width <= 0 || bounds.height <= 0) return false
        return target.draw(bounds.width, bounds.height) { canvas ->
            canvas.translate(
                (desktop.left.toLong() - bounds.left.toLong()).toFloat(),
                (desktop.top.toLong() - bounds.top.toLong()).toFloat(),
            )
            canvas.clipRect(0f, 0f, desktop.width.toFloat(), desktop.height.toFloat(), false)
            canvas.drawPicture(current)
        }
    }

    /**
     * Hidden cursor captures crop the cached desktop directly. Embedded ones
     * first draw desktop and native software cursors into a separate physical
     * output-coordinate buffer, then normalize transform/scale to logical size.
     * The caller owns the output's software-cursor lifetime lease.
     */
    public fun drawMonitorCapture(
        target: WlrootsCaptureTarget,
        output: WlrootsOutput,
        embedCursor: Boolean,
    ): Boolean {
        backend.assertThread()
        require(target.graphics === this) { "A capture target belongs to different graphics" }
        if (!captureIsOpen || !renderers.containsKey(output)) return false
        val snapshot = output.state.value
        if (!snapshot.isAlive || !snapshot.enabled || output.handle.isNullAddress() ||
            snapshot.bounds.width <= 0 || snapshot.bounds.height <= 0
        ) return false
        if (!embedCursor) return drawDesktopCapture(target, snapshot.bounds)
        if (discardPicturePending || pictureBounds != desktopBounds) return false
        val current = picture ?: return false
        if (!beginCaptureOperation()) return false
        try {
            val renderer = captureRenderer(output)
            textures.beforeDraw()
            val mapping = renderer.drawDesktop(current, desktopBounds, snapshot) ?: return false
            try {
                return target.draw(snapshot.bounds.width, snapshot.bounds.height) { canvas ->
                    canvas.translate(-snapshot.bounds.left.toFloat(), -snapshot.bounds.top.toFloat())
                    canvas.concat(mapping.bufferToDesktop)
                    renderer.composite(canvas)
                }
            } finally {
                renderer.finishFrame()
            }
        } finally {
            endCaptureOperation()
        }
    }

    /**
     * Overlays the enabled/visible native cursors without sampling desktop
     * pixels or clearing the base window. Callers gate this on cursor ownership
     * by the captured window and that window's live presentation.
     */
    public fun drawWindowCursor(
        target: WlrootsCaptureTarget,
        output: WlrootsOutput,
        desktopToTarget: Matrix33,
    ): Boolean {
        backend.assertThread()
        require(target.graphics === this) { "A capture target belongs to different graphics" }
        if (!captureIsOpen || !renderers.containsKey(output)) return false
        val snapshot = output.state.value
        if (!snapshot.isAlive || !snapshot.enabled || output.handle.isNullAddress()) return false
        if (!beginCaptureOperation()) return false
        try {
            val renderer = captureRenderer(output)
            val mapping = renderer.drawCursors(desktopBounds, snapshot) ?: return false
            try {
                return target.overlay { canvas ->
                    canvas.concat(desktopToTarget)
                    // Each native framebuffer contains only this output's
                    // fragment. Preserve that exact logical clip when outputs
                    // with different scale/transform meet at a cursor edge.
                    canvas.clipRect(
                        snapshot.bounds.left.toFloat(), snapshot.bounds.top.toFloat(),
                        snapshot.bounds.right.toFloat(), snapshot.bounds.bottom.toFloat(), false,
                    )
                    canvas.concat(mapping.bufferToDesktop)
                    renderer.composite(canvas)
                }
            } finally {
                renderer.finishFrame()
            }
        } finally {
            endCaptureOperation()
        }
    }

    private fun captureRenderer(output: WlrootsOutput): WlrootsCaptureRenderer =
        captureRenderers[output] ?: WlrootsCaptureRenderer(gpu, output, captureAllocator).also {
            captureRenderers[output] = it
        }

    /** Cached-only legacy snapshot. Captures at max active output HiDPI scale when > 1x. */
    public fun captureDesktopImage(): Image? {
        backend.assertThread()
        if (!captureIsOpen || picture == null || pictureBounds != desktopBounds || discardPicturePending) return null
        if (desktopBounds.width <= 0 || desktopBounds.height <= 0) return null
        val maxScale = backend.outputs.value
            .asSequence()
            .map { it.state.value }
            .filter { it.isAlive && it.enabled }
            .map { it.scale }
            .maxOrNull()
            ?.coerceIn(1f, 3f)
            ?: 1f
        val target = legacyDesktopTarget ?: createCaptureTarget().also { legacyDesktopTarget = it }
        if (maxScale <= 1.001f) {
            if (!drawDesktopCapture(target, desktopBounds)) return null
            return target.snapshotImage()
        }
        val current = picture ?: return null
        val desktop = desktopBounds
        val pixelW = kotlin.math.round(desktop.width * maxScale).toInt().coerceAtLeast(1)
        val pixelH = kotlin.math.round(desktop.height * maxScale).toInt().coerceAtLeast(1)
        val ok = target.draw(pixelW, pixelH) { canvas ->
            canvas.scale(pixelW.toFloat() / desktop.width.toFloat(), pixelH.toFloat() / desktop.height.toFloat())
            canvas.clipRect(0f, 0f, desktop.width.toFloat(), desktop.height.toFloat(), false)
            canvas.drawPicture(current)
        }
        return if (ok) target.snapshotImage() else null
    }

    override fun close() {
        backend.assertThread()
        if (closed || closeRequested) return
        closeRequested = true
        if (batchRunning || captureDepth > 0) return
        finishClose()
    }

    private fun finishClose() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        try {
            gpu.abandonIfLost()
        } catch (error: Throwable) {
            failure = collect(failure, error)
        }
        val captureFailure = Result.failure<WlrootsCaptureBatch>(IllegalStateException("Graphics closed before capture completed"))
        while (captureRequests.isNotEmpty()) captureRequests.removeAt(0).complete(captureFailure)
        while (batchCaptures.isNotEmpty()) batchCaptures.removeAt(0).complete(captureFailure)
        captureRequests.clear()
        batchCaptures.clear()

        while (captureTargets.isNotEmpty()) {
            val target = captureTargets.removeAt(captureTargets.lastIndex)
            try {
                target.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
        }
        legacyDesktopTarget = null
        for (renderer in captureRenderers.values) {
            try {
                renderer.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
        }
        captureRenderers.clear()
        try {
            captureAllocator.close()
        } catch (error: Throwable) {
            failure = collect(failure, error)
        }

        val cachedPicture = picture
        picture = null
        pictureBounds = null
        if (cachedPicture != null) {
            try {
                cachedPicture.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
        }

        try {
            textures.close()
        } catch (error: Throwable) {
            failure = collect(failure, error)
        }

        for (renderer in renderers.values) {
            try {
                renderer.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
        }
        renderers.clear()

        try {
            gpu.close()
        } catch (error: Throwable) {
            failure = collect(failure, error)
        }

        try {
            drawScratch.close()
        } catch (error: Throwable) {
            failure = collect(failure, error)
        }

        failure?.let { backend.requestStop(it) }
    }

    private fun collect(previous: Throwable?, next: Throwable): Throwable {
        if (previous == null) return next
        previous.addSuppressed(next)
        return previous
    }
}

package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skiko.SkikoRenderDelegate
import uk.yurin.wlroots.NativeRect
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
    private val batchRunnable = Runnable { runBatch() }

    private var desktopBounds: NativeRect = backend.desktopBounds
    private var picture: Picture? = null
    private var dirty: Boolean = true
    private var batchScheduled: Boolean = false
    private var batchRunning: Boolean = false
    private var closeRequested: Boolean = false
    private var closed: Boolean = false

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
        val renderer = renderers.remove(output) ?: return
        renderer.close()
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
        if (bounds == desktopBounds) return
        desktopBounds = bounds
        dirty = true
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
        if (closed) return
        if (desktopBounds.width <= 0 || desktopBounds.height <= 0) return

        batchRunning = true
        try {
            ready.clear()
            for (renderer in renderers.values) {
                if (renderer.frameReady) {
                    renderer.frameReady = false
                    if (renderer.isOpen) ready.add(renderer)
                }
            }
            if (ready.isEmpty()) return

            val frameTimeNanos = System.nanoTime()
            val needsRecording = dirty || picture == null
            if (needsRecording) {
                // Clear before the delegate: an invalidation raised while
                // recording must leave the scene dirty for the next batch.
                dirty = false
                recordPicture(frameTimeNanos)
            }
            val currentPicture = picture ?: return

            var retryFrame = false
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
                } else {
                    if (renderer.isOpen) retryFrame = true
                }
            }

            if (!closed && !closeRequested) {
                gpu.drainRetirements()
                if (dirty || retryFrame) {
                    backend.invalidateOutputs()
                }
            }
        } finally {
            ready.clear()
            batchRunning = false
            if (closeRequested && !closed) finishClose()
        }
    }

    private fun recordPicture(frameTimeNanos: Long) {
        val width = desktopBounds.width
        val height = desktopBounds.height
        if (width <= 0 || height <= 0) return

        val previous = picture
        val recorder = PictureRecorder()
        val recorded = try {
            val canvas = recorder.beginRecording(0f, 0f, width.toFloat(), height.toFloat())
            delegate.onRender(canvas, width, height, frameTimeNanos)
            recorder.finishRecordingAsPicture()
        } finally {
            recorder.close()
        }

        picture = recorded
        if (previous != null) {
            try {
                previous.close()
            } catch (failure: Throwable) {
                backend.requestStop(failure)
            }
        }
    }

    /**
     * Renders the current desktop scene into a CPU-backed [Image] on the
     * compositor owner thread. Returns null when closed or when the desktop
     * has empty bounds.
     */
    public fun captureDesktopImage(): Image? {
        backend.assertThread()
        if (closed || closeRequested) return null
        val width = desktopBounds.width
        val height = desktopBounds.height
        if (width <= 0 || height <= 0) return null
        if (picture == null && !batchRunning) {
            dirty = false
            recordPicture(System.nanoTime())
        }
        val currentPicture = picture ?: return null
        val imageInfo = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
        return gpu.withCurrent {
            textures.beforeDraw()
            val surface = runCatching {
                Surface.makeRenderTarget(gpu.skia, false, imageInfo, 0, SurfaceOrigin.TOP_LEFT, null)
            }.getOrElse { Surface.makeRaster(imageInfo) }
            try {
                surface.canvas.clear(0xFF000000.toInt())
                surface.canvas.drawPicture(currentPicture)
                surface.flushAndSubmit()
                val bitmap = Bitmap()
                try {
                    bitmap.allocPixels(imageInfo)
                    if (!surface.readPixels(bitmap, 0, 0)) return@withCurrent null
                    bitmap.setImmutable()
                    Image.makeFromBitmap(bitmap)
                } finally {
                    bitmap.close()
                }
            } finally {
                surface.close()
            }
        }
    }

    override fun close() {
        backend.assertThread()
        if (closed || closeRequested) return
        closeRequested = true
        if (batchRunning) return
        finishClose()
    }

    private fun finishClose() {
        if (closed) return
        closed = true
        var failure: Throwable? = null

        val cachedPicture = picture
        picture = null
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

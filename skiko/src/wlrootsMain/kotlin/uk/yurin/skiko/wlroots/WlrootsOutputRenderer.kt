package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.FramebufferFormat
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Picture
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.OutputState
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_box
import uk.yurin.wlroots.ffm.generated.wlr_buffer
import uk.yurin.wlroots.ffm.generated.wlr_buffer_pass_options
import uk.yurin.wlroots.ffm.generated.wlr_dmabuf_attributes
import uk.yurin.wlroots.ffm.generated.wlr_output_state
import uk.yurin.wlroots.ffm.isNullAddress

/**
 * Owns the per-output GPU presentation state: its primary swapchain, the
 * reusable output state used for configure/commit, and the bounded cache of
 * Skia surfaces wrapping the renderer's per-wlroots-buffer FBOs.
 *
 * All methods must run on the compositor owner thread. The renderer never
 * keeps a `wlr_buffer_lock` on a cached target: the swapchain slot owns its
 * buffer, and the renderer's FBO addon is destroyed with that buffer. A
 * `destroy` listener closes the cached Skia wrappers from inside the buffer
 * destroy signal, i.e. before wlroots' FBO addon teardown; the listener's
 * upcall arena is released through a deferred dispatcher task.
 */
internal class WlrootsOutputRenderer(
    private val backend: WlrootsBackend,
    private val gpu: WlrootsGpuContext,
    val output: WlrootsOutput,
) : AutoCloseable {

    private val arena = Arena.ofShared()
    private val state = arena.allocate(wlr_output_state.layout())
    private val swapchainSlot = arena.allocate(C.C_POINTER)
    private val passOptions = arena.allocate(wlr_buffer_pass_options.layout())
    private val dmabufScratch = arena.allocate(wlr_dmabuf_attributes.layout())
    private val srcBox = arena.allocate(wlr_box.layout())
    private val dstBox = arena.allocate(wlr_box.layout())
    private val glScratch = arena.allocate(C.C_INT)
    private val savedBinding = arena.allocate(C.C_INT)
    private val probe = FloatArray(6)
    private val targets = ArrayList<CachedTarget>(MAX_CACHED_TARGETS)

    private var renderDepth = 0
    private var closeRequested = false
    private var closed = false

    /** Set by [WlrootsGraphics] when a native frame event needs this output. */
    internal var frameReady: Boolean = false

    internal val isOpen: Boolean get() = !closed && !closeRequested

    init {
        backend.assertThread()
        swapchainSlot.set(C.C_POINTER, 0L, MemorySegment.NULL)
    }

    /**
     * Draws one already-recorded desktop picture into this output and commits
     * it. Returns true only when the commit succeeded. False means the output
     * was not ready (disabled, empty bounds, transient swapchain failure) and
     * may be retried on the next frame.
     */
    internal fun render(picture: Picture, desktopBounds: NativeRect): Boolean {
        backend.assertThread()
        if (closed || closeRequested) return false
        if (backend.isRendererLost) return false
        if (desktopBounds.width <= 0 || desktopBounds.height <= 0) return false
        val snapshot = output.state.value
        if (!snapshot.isAlive) return false
        if (snapshot.bounds.width <= 0 || snapshot.bounds.height <= 0) return false
        if (output.handle.isNullAddress()) return false
        if (!snapshot.enabled) return false
        if (snapshot.scale <= 0f) return false

        renderDepth++
        try {
            return renderFrame(picture, desktopBounds, snapshot)
        } finally {
            renderDepth--
            if (renderDepth == 0 && closeRequested && !closed) finishClose()
        }
    }

    private fun renderFrame(
        picture: Picture,
        desktopBounds: NativeRect,
        snapshot: OutputState,
    ): Boolean {
        var stateInitialized = false
        var bufferLocked = false
        var buffer = MemorySegment.NULL
        try {
            C.wlr_output_state_init(state)
            stateInitialized = true

            if (!C.wlr_output_configure_primary_swapchain(output.handle, state, swapchainSlot)) {
                return false
            }
            val swapchain = swapchainSlot.get(C.C_POINTER, 0L)
            if (swapchain.isNullAddress()) return false

            buffer = C.wlr_swapchain_acquire(swapchain)
            if (buffer.isNullAddress()) return false
            bufferLocked = true

            val target = gpu.withCurrent {
                val fbo = C.wlr_gles2_renderer_get_buffer_fbo(backend.renderer, buffer)
                if (fbo == 0) {
                    throw IllegalStateException(
                        "Output '${output.name}' produced no GL framebuffer; " +
                            "the buffer is not a GPU-importable DMA-BUF. Kons requires the GLES2 GPU path.",
                    )
                }
                cachedTarget(buffer, fbo)
            }

            val matrix = sceneMatrix(target.width, target.height, desktopBounds, snapshot) ?: return false

            gpu.withCurrent {
                val surface = target.surface
                surface.canvas.clear(OPAQUE_BLACK)
                surface.canvas.drawPicture(picture, matrix)
                surface.flushAndSubmit()
            }

            // withCurrent releases Skia's vertex-buffer binding before this
            // native GLES2 pass uses its client-side cursor vertices.

            val pass = C.wlr_renderer_begin_buffer_pass(backend.renderer, buffer, passOptions)
            if (pass.isNullAddress()) return false
            C.wlr_output_add_software_cursors_to_render_pass(output.handle, pass, MemorySegment.NULL)
            if (!C.wlr_render_pass_submit(pass)) return false

            C.wlr_output_state_set_buffer(state, buffer)
            // The state now owns its own reference; release the acquire lock.
            C.wlr_buffer_unlock(buffer)
            bufferLocked = false

            return C.wlr_output_commit_state(output.handle, state)
        } finally {
            if (bufferLocked) {
                C.wlr_buffer_unlock(buffer)
            }
            if (stateInitialized) {
                C.wlr_output_state_finish(state)
            }
        }
    }

    /**
     * Returns the matrix mapping picture (desktop-scene, origin 0 normalized)
     * coordinates to the current buffer's pixel coordinates.
     *
     * wlroots' `wlr_box_transform` is authoritative for all eight output
     * transforms: the inverse transform maps output-local coordinates to
     * buffer coordinates. Probing its affine mapping with three points keeps
     * the rotation/flip cases out of hand-written arithmetic. The scene is
     * first scaled from the output's logical layout rectangle to the
     * transformed resolution, then translated so that the desktop origin maps
     * to buffer zero.
     */
    private fun sceneMatrix(
        bufferWidth: Int,
        bufferHeight: Int,
        desktopBounds: NativeRect,
        snapshot: OutputState,
    ): Matrix33? {
        val bounds = snapshot.bounds
        if (bounds.width <= 0 || bounds.height <= 0) return null

        val transform = snapshot.transform
        val odd = (transform and 1) != 0
        val transformedWidth = if (odd) bufferHeight else bufferWidth
        val transformedHeight = if (odd) bufferWidth else bufferHeight
        if (transformedWidth <= 0 || transformedHeight <= 0) return null

        val inverse = invertTransform(transform)
        mapPoint(0, 0, inverse, transformedWidth, transformedHeight, 0)
        mapPoint(transformedWidth, 0, inverse, transformedWidth, transformedHeight, 2)
        mapPoint(0, transformedHeight, inverse, transformedWidth, transformedHeight, 4)

        val p0x = probe[0]
        val p0y = probe[1]
        val a = (probe[2] - p0x) / transformedWidth.toFloat()
        val b = (probe[3] - p0y) / transformedWidth.toFloat()
        val c = (probe[4] - p0x) / transformedHeight.toFloat()
        val d = (probe[5] - p0y) / transformedHeight.toFloat()

        val scaleX = transformedWidth.toFloat() / bounds.width.toFloat()
        val scaleY = transformedHeight.toFloat() / bounds.height.toFloat()
        val originX = (bounds.left - desktopBounds.left).toFloat()
        val originY = (bounds.top - desktopBounds.top).toFloat()

        val m00 = a * scaleX
        val m01 = c * scaleY
        val m10 = b * scaleX
        val m11 = d * scaleY
        val m02 = p0x - m00 * originX - m01 * originY
        val m12 = p0y - m10 * originX - m11 * originY
        return Matrix33(m00, m01, m02, m10, m11, m12, 0f, 0f, 1f)
    }

    private fun mapPoint(
        x: Int,
        y: Int,
        transform: Int,
        width: Int,
        height: Int,
        offset: Int,
    ) {
        wlr_box.x(srcBox, x)
        wlr_box.y(srcBox, y)
        wlr_box.width(srcBox, 0)
        wlr_box.height(srcBox, 0)
        C.wlr_box_transform(dstBox, srcBox, transform, width, height)
        probe[offset] = wlr_box.x(dstBox).toFloat()
        probe[offset + 1] = wlr_box.y(dstBox).toFloat()
    }

    /**
     * Mirrors `wlr_output_transform_invert()` from the pinned wlroots ABI
     * (the generated bindings do not export it): a plain quarter turn is
     * inverted with 180 degrees, while flipped transforms are their own
     * inverse under wlroots' composition rule.
     */
    private fun invertTransform(transform: Int): Int {
        val quarterTurn = (transform and C.WL_OUTPUT_TRANSFORM_90()) != 0
        val flipped = (transform and C.WL_OUTPUT_TRANSFORM_FLIPPED()) != 0
        return if (quarterTurn && !flipped) {
            transform xor C.WL_OUTPUT_TRANSFORM_180()
        } else {
            transform
        }
    }

    private fun cachedTarget(buffer: MemorySegment, fbo: Int): CachedTarget {
        val bufferAddress = buffer.address()
        for (index in targets.indices) {
            val target = targets[index]
            if (target.bufferAddress == bufferAddress) return target
        }

        if (targets.size >= MAX_CACHED_TARGETS) {
            // A swapchain has four slots. Reaching this bound means stale
            // entries survived a destroy notification; evicting is still safe:
            // the wrapper holds no buffer reference and will be recreated.
            closeTarget(targets.removeAt(0))
        }

        val width = wlr_buffer.width(buffer)
        val height = wlr_buffer.height(buffer)
        if (width <= 0 || height <= 0) {
            throw IllegalStateException("Output '${output.name}' produced an empty ${width}x${height} buffer")
        }
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw IllegalStateException("Output '${output.name}' produced an unsupported ${width}x${height} buffer")
        }

        if (!C.wlr_buffer_get_dmabuf(buffer, dmabufScratch)) {
            throw IllegalStateException(
                "Output '${output.name}' buffer is not a DMA-BUF; the GLES2 output path requires DMA-BUF import",
            )
        }
        val fourcc = wlr_dmabuf_attributes.format(dmabufScratch)
        val glFormat = when (fourcc) {
            C.DRM_FORMAT_ARGB8888(), C.DRM_FORMAT_XRGB8888() -> FramebufferFormat.GR_GL_RGBA8
            else -> throw IllegalStateException(
                "Unsupported output buffer format 0x${fourcc.toUInt().toString(16)} for '${output.name}'; " +
                    "Kons supports SDR ARGB8888/XRGB8888 output only",
            )
        }

        val properties = queryTargetProperties(fbo)
        val samples = properties[0]
        val stencil = properties[1]
        if (samples > 1) {
            throw IllegalStateException(
                "Output '${output.name}' framebuffer is multisampled ($samples samples); " +
                    "the compositor output path requires a single-sample RGBA8 target",
            )
        }
        if (stencil != 0 && stencil != 8 && stencil != 16) {
            throw IllegalStateException(
                "Output '${output.name}' framebuffer reports unsupported stencil bits $stencil",
            )
        }

        val renderTarget = try {
            BackendRenderTarget.makeGL(width, height, samples, stencil, fbo, glFormat)
        } catch (failure: Throwable) {
            throw IllegalStateException(
                "Unable to wrap output '${output.name}' FBO $fbo (${width}x${height}) in Skia",
                failure,
            )
        }
        val surface = try {
            Surface.makeFromBackendRenderTarget(
                gpu.skia,
                renderTarget,
                SurfaceOrigin.TOP_LEFT,
                SurfaceColorFormat.RGBA_8888,
                null,
            )
        } catch (failure: Throwable) {
            renderTarget.close()
            throw IllegalStateException(
                "Unable to create a Skia surface for output '${output.name}' FBO $fbo",
                failure,
            )
        }
        if (surface == null) {
            renderTarget.close()
            throw IllegalStateException(
                "Skia rejected output '${output.name}' FBO $fbo as a render target; " +
                    "SDR RGBA8 output is required",
            )
        }

        val target = CachedTarget(buffer, width, height, surface, renderTarget)
        try {
            target.attachDestroyListener()
        } catch (failure: Throwable) {
            target.closeOnOwner()
            throw failure
        }
        targets.add(target)
        return target
    }

    /**
     * Reads the actual per-framebuffer sample/stencil properties. GLES drivers
     * that do not expose a query leave the value at the initialized zero, which
     * matches wlroots' non-multisampled FBOs.
     */
    private fun queryTargetProperties(fbo: Int): IntArray {
        clearGlErrors()
        C.glGetIntegerv(C.GL_FRAMEBUFFER_BINDING(), savedBinding)
        val previousBinding = savedBinding.get(C.C_INT, 0L)

        C.glBindFramebuffer(C.GL_FRAMEBUFFER(), fbo)
        val samples = readGlInt(C.GL_SAMPLES())
        val stencil = readGlInt(C.GL_STENCIL_BITS())
        C.glBindFramebuffer(C.GL_FRAMEBUFFER(), previousBinding)
        clearGlErrors()
        return intArrayOf(samples, stencil)
    }

    private fun readGlInt(parameter: Int): Int {
        glScratch.set(C.C_INT, 0L, 0)
        C.glGetIntegerv(parameter, glScratch)
        return if (C.glGetError() != C.GL_NO_ERROR()) 0 else glScratch.get(C.C_INT, 0L)
    }

    private fun clearGlErrors() {
        var attempts = 0
        while (attempts < 8 && C.glGetError() != C.GL_NO_ERROR()) {
            attempts++
        }
    }

    private fun closeTarget(target: CachedTarget) {
        targets.remove(target)
        target.closeOnOwner()
    }

    override fun close() {
        backend.assertThread()
        if (closed || closeRequested) return
        closeRequested = true
        if (renderDepth == 0) finishClose()
    }

    private fun finishClose() {
        if (closed) return
        closed = true
        var failure: Throwable? = null

        for (index in targets.indices.reversed()) {
            try {
                targets[index].closeOnOwner()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
        }
        targets.clear()

        val swapchain = swapchainSlot.get(C.C_POINTER, 0L)
        swapchainSlot.set(C.C_POINTER, 0L, MemorySegment.NULL)
        if (!swapchain.isNullAddress()) {
            try {
                C.wlr_swapchain_destroy(swapchain)
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
        }

        try {
            arena.close()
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

    /**
     * One buffer's FBO plus its Skia wrappers. The entry is invalidated by the
     * wlr_buffer destroy signal, not by reference-count pinning: a permanent
     * lock would prevent the swapchain slot from being released and reused.
     */
    private inner class CachedTarget(
        val buffer: MemorySegment,
        val width: Int,
        val height: Int,
        val surface: Surface,
        private val renderTarget: BackendRenderTarget,
    ) {
        val bufferAddress: Long = buffer.address()
        private var listener: SignalListener? = null
        private var closed = false

        fun attachDestroyListener() {
            val destroySignal = wlr_buffer.events.destroy(wlr_buffer.events(buffer))
            listener = SignalListener.attach(
                destroySignal,
                onError = { backend.requestStop(it) },
                deferClose = { backend.dispatcher.defer(it) },
                onEvent = { handleBufferDestroyed() },
            )
        }

        /** Runs inside the native buffer-destroy signal, before the FBO addon dies. */
        private fun handleBufferDestroyed() {
            if (closed) return
            closed = true
            targets.remove(this)
            var failure: Throwable? = null
            try {
                surface.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
            try {
                renderTarget.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
            try {
                listener?.close()
                listener = null
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
            failure?.let { backend.requestStop(it) }
        }

        fun closeOnOwner() {
            if (closed) return
            closed = true
            var failure: Throwable? = null
            try {
                listener?.close()
                listener = null
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
            try {
                surface.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
            try {
                renderTarget.close()
            } catch (error: Throwable) {
                failure = collect(failure, error)
            }
            failure?.let { backend.requestStop(it) }
        }
    }

    private companion object {
        private const val MAX_CACHED_TARGETS = 4 // WLR_SWAPCHAIN_CAP
        private const val MAX_DIMENSION = 1 shl 15
        private val OPAQUE_BLACK = 0xFF000000.toInt()
    }
}

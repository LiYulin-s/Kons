package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.BackendTexture
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.Picture
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.borrowTextureFrom
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.OutputState
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wl_list
import uk.yurin.wlroots.ffm.generated.wlr_box
import uk.yurin.wlroots.ffm.generated.wlr_output
import uk.yurin.wlroots.ffm.generated.wlr_output_cursor
import uk.yurin.wlroots.ffm.generated.wlr_render_texture_options
import uk.yurin.wlroots.ffm.isNullAddress

/**
 * Persistent native-output-coordinate buffer. It never borrows or pins an
 * output swapchain slot. Native cursors are drawn before normalization, not
 * on an upright logical capture target.
 */
internal class WlrootsCaptureRenderer(
    private val gpu: WlrootsGpuContext,
    private val output: WlrootsOutput,
    private val allocator: WlrootsGpuBufferAllocator,
) : AutoCloseable {
    private val arena = Arena.ofConfined()
    private val outputTransform = WlrootsOutputTransform(arena)
    private val textureOptions = wlr_render_texture_options.allocate(arena)
    private val cursorBox = wlr_box.allocate(arena)
    private val transformedCursorBox = wlr_box.allocate(arena)
    private val freeSlots = ArrayList<CaptureSlot>(2)
    private var requestedWidth = 0
    private var requestedHeight = 0
    private var frame: CaptureFrame? = null
    private var closed = false

    /** The caller holds its software-cursor lease for this embedded monitor capture. */
    fun drawDesktop(picture: Picture, desktopBounds: NativeRect, snapshot: OutputState): WlrootsOutputMapping? =
        render(picture, desktopBounds, snapshot)

    /** Cursor-only rendering never samples the desktop picture. */
    fun drawCursors(desktopBounds: NativeRect, snapshot: OutputState): WlrootsOutputMapping? =
        render(null, desktopBounds, snapshot)

    private fun render(
        picture: Picture?,
        desktopBounds: NativeRect,
        snapshot: OutputState,
    ): WlrootsOutputMapping? {
        gpu.backend.assertThread()
        if (closed || !snapshot.isAlive || !snapshot.enabled || output.handle.isNullAddress() ||
            snapshot.pixelWidth <= 0 || snapshot.pixelHeight <= 0 ||
            snapshot.pixelWidth > MAX_DIMENSION || snapshot.pixelHeight > MAX_DIMENSION
        ) return null
        val mapping = outputTransform.mapping(snapshot.pixelWidth, snapshot.pixelHeight, desktopBounds, snapshot)
            ?: return null
        check(frame == null) { "A native capture frame has not been released" }
        gpu.drainRetirements()
        val slot = gpu.withCurrent { obtainSlot(snapshot.pixelWidth, snapshot.pixelHeight) }
        var leased = false
        try {
            gpu.withCurrent {
                slot.surface.canvas.clear(0)
                if (picture != null) slot.surface.canvas.drawPicture(picture, mapping.sceneToBuffer)
                slot.surface.flushAndSubmit()
                gpu.checkGl("Drawing a native-coordinate capture buffer")
            }

            // withCurrent unbinds Skia's VBO before wlroots uses client-side
            // cursor vertices. Native cursor pointers are consumed immediately.
            val pass = C.wlr_renderer_begin_buffer_pass(gpu.backend.renderer, slot.allocation.buffer, MemorySegment.NULL)
            if (pass.isNullAddress()) {
                gpu.withCurrent { gpu.checkGl("Beginning a native cursor capture pass") }
                return null
            }
            val submitted: Boolean
            try {
                C.glBindBuffer(C.GL_ARRAY_BUFFER(), 0)
                if (picture != null) {
                    C.wlr_output_add_software_cursors_to_render_pass(output.handle, pass, MemorySegment.NULL)
                } else {
                    addAllVisibleCursors(pass, snapshot, mapping)
                }
            } finally {
                submitted = C.wlr_render_pass_submit(pass)
            }
            gpu.withCurrent { gpu.checkGl("Submitting a native cursor capture pass") }
            if (!submitted || !output.isAlive || closed) return null
            gpu.withCurrent {
                slot.descriptor.glTextureParametersModified()
                val token = gpu.retirement { recycleSlot(slot) }
                leased = true
                try {
                    val image = checkNotNull(
                        Image.borrowTextureFrom(
                            gpu.skia, slot.descriptor, SurfaceOrigin.TOP_LEFT,
                            ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB,
                        ) { token.request() },
                    ) { "Skia could not borrow a native-coordinate capture texture" }
                    frame = CaptureFrame(slot, image)
                } catch (failure: Throwable) {
                    token.request()
                    throw failure
                }
            }
            return mapping
        } finally {
            // Native source texture/timeline pointers never survive this pass.
            textureOptions.fill(0)
            if (!leased) recycleSlot(slot)
        }
    }

    private fun addAllVisibleCursors(pass: MemorySegment, snapshot: OutputState, mapping: WlrootsOutputMapping) {
        val head = wlr_output.cursors(output.handle)
        val headAddress = head.address()
        var link = wl_list.next(head)
        while (!link.isNullAddress() && link.address() != headAddress) {
            val cursor = MemorySegment.ofAddress(link.address() - wlr_output_cursor.`link$offset`())
                .reinterpret(wlr_output_cursor.layout().byteSize())
            link = wl_list.next(wlr_output_cursor.link(cursor))
            if (!wlr_output_cursor.enabled(cursor) || !wlr_output_cursor.visible(cursor)) continue
            val texture = wlr_output_cursor.texture(cursor)
            if (texture.isNullAddress()) continue
            val width = wlr_output_cursor.width(cursor)
            val height = wlr_output_cursor.height(cursor)
            if (width <= 0 || height <= 0) continue

            // wlr_output_cursor positions, hotspot and size are already scaled
            // output-local pixels, exactly as used by wlroots' native helper.
            wlr_box.x(cursorBox, (wlr_output_cursor.x(cursor) - wlr_output_cursor.hotspot_x(cursor)).toInt())
            wlr_box.y(cursorBox, (wlr_output_cursor.y(cursor) - wlr_output_cursor.hotspot_y(cursor)).toInt())
            wlr_box.width(cursorBox, width)
            wlr_box.height(cursorBox, height)
            C.wlr_box_transform(
                transformedCursorBox,
                cursorBox,
                mapping.inverseTransform,
                mapping.transformedWidth,
                mapping.transformedHeight,
            )
            val transform = C.wlr_output_transform_compose(
                C.wlr_output_transform_invert(wlr_output_cursor.transform(cursor)),
                snapshot.transform,
            )
            textureOptions.fill(0)
            wlr_render_texture_options.texture(textureOptions, texture)
            wlr_render_texture_options.src_box(textureOptions, wlr_output_cursor.src_box(cursor))
            wlr_render_texture_options.dst_box(textureOptions, transformedCursorBox)
            wlr_render_texture_options.transform(textureOptions, transform)
            wlr_render_texture_options.filter_mode(textureOptions, C.WLR_SCALE_FILTER_BILINEAR())
            wlr_render_texture_options.blend_mode(textureOptions, C.WLR_RENDER_BLEND_MODE_PREMULTIPLIED())
            wlr_render_texture_options.wait_timeline(textureOptions, wlr_output_cursor.wait_timeline(cursor))
            wlr_render_texture_options.wait_point(textureOptions, wlr_output_cursor.wait_point(cursor))
            C.wlr_render_pass_add_texture(pass, textureOptions)
        }
    }

    /** Draw immediately into the destination canvas; the borrowed image never escapes. */
    fun composite(canvas: Canvas) {
        val current = checkNotNull(frame)
        canvas.drawImageRect(current.image, current.slot.bounds, current.slot.bounds, SamplingMode.LINEAR, null, true)
    }

    /** Closes the immutable image after the destination's draw has been flushed. */
    fun finishFrame() {
        val current = frame ?: return
        frame = null
        current.image.close()
    }

    private fun obtainSlot(width: Int, height: Int): CaptureSlot {
        requestedWidth = width
        requestedHeight = height
        for (index in freeSlots.indices.reversed()) {
            val slot = freeSlots.removeAt(index)
            if (slot.allocation.width == width && slot.allocation.height == height) return slot
            closeSlot(slot)
        }
        val allocation = allocator.allocate(width, height)
        var renderTarget: BackendRenderTarget? = null
        var surface: Surface? = null
        var descriptor: BackendTexture? = null
        try {
            renderTarget = allocation.makeRenderTarget()
            surface = allocation.makeSurface(renderTarget)
            descriptor = BackendTexture.makeGL(
                width, height, false, allocation.textureId, allocation.textureTarget, C.GL_RGBA8_OES(),
            )
            return CaptureSlot(allocation, renderTarget, surface, descriptor)
        } catch (failure: Throwable) {
            try {
                descriptor?.close()
            } finally {
                try {
                    surface?.close()
                } finally {
                    try {
                        renderTarget?.close()
                    } finally {
                        allocation.close()
                    }
                }
            }
            throw failure
        }
    }

    private fun recycleSlot(slot: CaptureSlot) {
        if (!closed && !gpu.backend.isRendererLost && freeSlots.size < MAX_FREE_SLOTS &&
            slot.allocation.width == requestedWidth && slot.allocation.height == requestedHeight
        ) {
            freeSlots.add(slot)
        } else {
            closeSlot(slot)
        }
    }

    private fun closeSlot(slot: CaptureSlot) {
        if (gpu.backend.isRendererLost) {
            gpu.abandonIfLost()
            slot.close()
        } else {
            gpu.withNativeCurrent { slot.close() }
        }
    }

    override fun close() {
        gpu.backend.assertThread()
        if (closed) return
        closed = true
        var failure: Throwable? = null
        try {
            gpu.abandonIfLost()
            finishFrame()
        } catch (error: Throwable) {
            failure = error
        }
        for (slot in freeSlots) {
            try {
                closeSlot(slot)
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        freeSlots.clear()
        try {
            arena.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        failure?.let { throw it }
    }

    private class CaptureFrame(val slot: CaptureSlot, val image: Image)

    private class CaptureSlot(
        val allocation: WlrootsGpuBuffer,
        val renderTarget: BackendRenderTarget,
        val surface: Surface,
        val descriptor: BackendTexture,
    ) : AutoCloseable {
        val bounds = Rect.makeWH(allocation.width.toFloat(), allocation.height.toFloat())

        override fun close() {
            try {
                descriptor.close()
            } finally {
                try {
                    surface.close()
                } finally {
                    try {
                        renderTarget.close()
                    } finally {
                        allocation.close()
                    }
                }
            }
        }
    }

    private companion object {
        const val MAX_DIMENSION = 1 shl 15
        const val MAX_FREE_SLOTS = 3
    }
}

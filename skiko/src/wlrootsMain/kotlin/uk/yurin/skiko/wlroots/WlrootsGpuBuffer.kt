package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.FramebufferFormat
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_allocator
import uk.yurin.wlroots.ffm.generated.wlr_drm_format
import uk.yurin.wlroots.ffm.generated.wlr_gles2_texture_attribs
import uk.yurin.wlroots.ffm.generated.wlr_texture
import uk.yurin.wlroots.ffm.isNullAddress

/** Compositor-owned allocation, independent of every output swapchain. */
internal class WlrootsGpuBuffer(
    private val gpu: WlrootsGpuContext,
    val buffer: MemorySegment,
    val texture: MemorySegment,
    val textureId: Int,
    val textureTarget: Int,
    val hasAlpha: Boolean,
    val width: Int,
    val height: Int,
    val framebuffer: Int,
) : AutoCloseable {
    private var closed = false

    fun makeRenderTarget(): BackendRenderTarget =
        BackendRenderTarget.makeGL(width, height, 0, 0, framebuffer, FramebufferFormat.GR_GL_RGBA8)

    fun makeSurface(renderTarget: BackendRenderTarget): Surface = checkNotNull(
        Surface.makeFromBackendRenderTarget(
            gpu.skia,
            renderTarget,
            SurfaceOrigin.TOP_LEFT,
            SurfaceColorFormat.RGBA_8888,
            ColorSpace.sRGB,
        ),
    ) { "Skia rejected a compositor-owned ${width}x$height ARGB8888 capture framebuffer" }

    override fun close() {
        gpu.backend.assertThread()
        if (closed) return
        closed = true
        // Renderer teardown owns the final release after context loss. Issuing
        // GL deletes against that context would violate the backend invariant.
        if (gpu.backend.isRendererLost) return
        try {
            gpu.withNativeCurrent { C.wlr_texture_destroy(texture) }
        } catch (failure: Throwable) {
            gpu.backend.requestStop(failure)
            return
        }
        C.wlr_buffer_drop(buffer)
    }
}

/** The same modifier selection and import requirements serve surface copies and captures. */
internal class WlrootsGpuBufferAllocator(private val gpu: WlrootsGpuContext) : AutoCloseable {
    private val scratch = Arena.ofConfined()
    private val attributes = wlr_gles2_texture_attribs.allocate(scratch)
    private var preferredModifier: Long? = null

    /** The caller keeps wlroots' EGL context current throughout allocation. */
    fun allocate(width: Int, height: Int): WlrootsGpuBuffer {
        gpu.backend.assertThread()
        val formats = C.wlr_renderer_get_texture_formats(
            gpu.backend.renderer,
            wlr_allocator.buffer_caps(gpu.backend.allocator),
        )
        check(!formats.isNullAddress()) { "The wlroots renderer exposed no allocatable texture formats" }
        val format = C.wlr_drm_format_set_get(formats, C.DRM_FORMAT_ARGB8888())
        check(!format.isNullAddress()) { "The wlroots renderer does not support ARGB8888 GPU buffers" }

        var attempted = 0
        for (candidate in modifierCandidates(format)) {
            attempted++
            val buffer = createBuffer(width, height, format, candidate)
            if (buffer.isNullAddress()) continue
            var texture = MemorySegment.NULL
            var success = false
            try {
                val framebuffer = C.wlr_gles2_renderer_get_buffer_fbo(gpu.backend.renderer, buffer)
                if (framebuffer == 0) continue
                texture = C.wlr_texture_from_buffer(gpu.backend.renderer, buffer)
                if (texture.isNullAddress()) continue
                if (wlr_texture.width(texture) != width || wlr_texture.height(texture) != height) continue
                C.wlr_gles2_texture_get_attribs(texture, attributes)
                val target = wlr_gles2_texture_attribs.target(attributes)
                val textureId = wlr_gles2_texture_attribs.tex(attributes)
                val hasAlpha = wlr_gles2_texture_attribs.has_alpha(attributes)
                if (target != C.GL_TEXTURE_2D() || textureId == 0 || !hasAlpha) continue
                gpu.checkGl("Allocating a compositor-owned ARGB8888 buffer")
                preferredModifier = candidate
                val allocation = WlrootsGpuBuffer(
                    gpu, buffer, texture, textureId, target, hasAlpha, width, height, framebuffer,
                )
                success = true
                return allocation
            } finally {
                if (!success && !gpu.backend.isRendererLost) {
                    if (!texture.isNullAddress()) C.wlr_texture_destroy(texture)
                    C.wlr_buffer_drop(buffer)
                }
            }
        }
        gpu.checkGl("Allocating a compositor-owned ARGB8888 buffer")
        error("No usable ARGB8888 GPU buffer for ${width}x$height after $attempted format attempts")
    }

    private fun modifierCandidates(format: MemorySegment): List<Long?> {
        val length = wlr_drm_format.len(format)
        if (length <= 0L) return listOf(null)
        val pointer = wlr_drm_format.modifiers(format)
        if (pointer.isNullAddress()) return listOf(null)
        val modifiers = pointer.reinterpret(length * ValueLayout.JAVA_LONG.byteSize())
        val declared = LinkedHashSet<Long>()
        for (index in 0L until length) {
            declared.add(modifiers.get(ValueLayout.JAVA_LONG, index * ValueLayout.JAVA_LONG.byteSize()))
        }
        if (declared.isEmpty()) return listOf(null)

        val ordered = ArrayList<Long?>(declared.size)
        preferredModifier?.let { preferred ->
            if (declared.remove(preferred)) ordered.add(preferred)
        }
        val linear = C.DRM_FORMAT_MOD_LINEAR()
        if (declared.remove(linear)) ordered.add(linear)
        val implicit = C.DRM_FORMAT_MOD_INVALID()
        if (declared.remove(implicit)) ordered.add(implicit)
        val remaining = declared.toMutableList()
        remaining.sortWith(Comparator { first, second -> java.lang.Long.compareUnsigned(first, second) })
        ordered.addAll(remaining)
        return ordered
    }

    private fun createBuffer(
        width: Int,
        height: Int,
        declaredFormat: MemorySegment,
        modifier: Long?,
    ): MemorySegment {
        if (modifier == null) {
            return C.wlr_allocator_create_buffer(gpu.backend.allocator, width, height, declaredFormat)
        }
        return Arena.ofConfined().use { arena ->
            val format = wlr_drm_format.allocate(arena)
            val modifiers = arena.allocate(ValueLayout.JAVA_LONG, 1)
            modifiers.set(ValueLayout.JAVA_LONG, 0, modifier)
            wlr_drm_format.format(format, C.DRM_FORMAT_ARGB8888())
            wlr_drm_format.len(format, 1)
            wlr_drm_format.capacity(format, 1)
            wlr_drm_format.modifiers(format, modifiers)
            C.wlr_allocator_create_buffer(gpu.backend.allocator, width, height, format)
        }
    }

    override fun close() {
        gpu.backend.assertThread()
        scratch.close()
    }
}

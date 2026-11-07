package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import org.jetbrains.skia.BackendTexture
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.borrowTextureFrom
import uk.yurin.wlroots.RendererLostException
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.pixman_box32
import uk.yurin.wlroots.ffm.generated.pixman_region32
import uk.yurin.wlroots.ffm.generated.wlr_allocator
import uk.yurin.wlroots.ffm.generated.wlr_box
import uk.yurin.wlroots.ffm.generated.wlr_client_buffer
import uk.yurin.wlroots.ffm.generated.wlr_dmabuf_attributes
import uk.yurin.wlroots.ffm.generated.wlr_drm_format
import uk.yurin.wlroots.ffm.generated.wlr_fbox
import uk.yurin.wlroots.ffm.generated.wlr_gles2_texture_attribs
import uk.yurin.wlroots.ffm.generated.wlr_render_texture_options
import uk.yurin.wlroots.ffm.generated.wlr_surface
import uk.yurin.wlroots.ffm.generated.wlr_texture
import uk.yurin.wlroots.ffm.isNullAddress

/**
 * Owns the GPU presentation images for raw `wlr_surface` buffer pixels.
 *
 * Two paths are supported, both staying entirely on the GPU:
 *  - the default path renders the client texture into a compositor-owned
 *    ARGB8888 buffer through a wlroots render pass and borrows that buffer's
 *    GL_TEXTURE_2D with Skia;
 *  - [TextureMode.Borrowed] samples a client DMA-BUF texture directly when it
 *    is an immutable ARGB/XRGB8888 GL_TEXTURE_2D. Every other case falls back to
 *    the copy path; no path performs a CPU readback or silently drops a frame.
 *
 * The store does not apply scale, transform, viewport or xdg geometry. It
 * returns raw buffer pixels; [WlrootsGraphics.drawSurface] maps them.
 *
 * All methods must be called on the compositor thread. Surface listeners,
 * client-buffer locks and native releases follow that ownership rule. Skia's
 * finalizer may call the release callback from any thread; that callback only
 * requests an already-registered [GpuRetirement] and never touches FFM state.
 */
internal class SurfaceTextureStore(private val gpu: WlrootsGpuContext) : AutoCloseable {

    init {
        gpu.backend.assertThread()
        check(C.wlr_renderer_is_gles2(gpu.backend.renderer)) {
            "SurfaceTextureStore requires the wlroots GLES2 renderer"
        }
    }

    private data class BufferKey(val base: Long, val source: Long, val texture: Long)

    private class CacheEntry(val address: Long) {
        var destroyListener: SignalListener? = null
        var unmapListener: SignalListener? = null
        var texture: SurfaceTexture? = null
        var generation: Long = Long.MIN_VALUE
        var direct: Boolean = false
        var bufferKey: BufferKey? = null

        fun clearTexture() {
            val current = texture ?: return
            texture = null
            generation = Long.MIN_VALUE
            bufferKey = null
            current.image.close()
        }
    }

    private class CopySlot(
        val buffer: MemorySegment,
        val texture: MemorySegment,
        val textureId: Int,
        val textureTarget: Int,
        val hasAlpha: Boolean,
        val width: Int,
        val height: Int,
    ) {
        var destroyed: Boolean = false
    }

    private class CopyLease(
        val slot: CopySlot,
        val base: MemorySegment,
    ) {
        var token: GpuRetirement? = null
        var descriptor: BackendTexture? = null
        var finished: Boolean = false
        var locksReleased: Boolean = false
    }

    private class BorrowLease(
        val base: MemorySegment,
    ) {
        var descriptor: BackendTexture? = null
        var finished: Boolean = false
        var locksReleased: Boolean = false
    }

    private val entries = LinkedHashMap<Long, CacheEntry>()
    private val freeSlots = ArrayList<CopySlot>()
    private val liveBorrowLeases = ArrayList<BorrowLease>()
    private val scratch = Arena.ofConfined()
    private val textureOptions = scratch.allocate(wlr_render_texture_options.layout())
    private val glesAttribs = scratch.allocate(wlr_gles2_texture_attribs.layout())
    private val dmabufAttribs = scratch.allocate(wlr_dmabuf_attributes.layout())

    private var preferredModifier: Long? = null
    private var closing: Boolean = false
    private var closed: Boolean = false

    /**
     * Returns the current image for [surface], or null when the surface has no
     * displayable committed buffer.
     *
     * [generation] identifies the committed buffer contents. Layout-only
     * changes must not change it. An unchanged generation (or a new generation
     * with an empty buffer-damage region and the same client-buffer identity)
     * reuses the cached image without copying. [sampling] is a preference to
     * borrow an immutable DMA-BUF texture; unsupported buffers transparently
     * take the copy path.
     */
    fun acquire(surface: MemorySegment, generation: Long, sampling: TextureSampling): SurfaceTexture? {
        gpu.backend.assertThread()
        if (closed || closing || surface.isNullAddress()) return null
        val direct = sampling == TextureSampling.Borrow

        val entry = entryFor(surface)
        val texture = C.wlr_surface_get_texture(surface)
        val clientBuffer = wlr_surface.buffer(surface)
        if (texture.isNullAddress() || clientBuffer.isNullAddress() || !wlr_surface.mapped(surface)) {
            entry.clearTexture()
            return null
        }
        val base = wlr_client_buffer.base(clientBuffer)
        if (base.isNullAddress()) {
            entry.clearTexture()
            return null
        }
        val source = wlr_client_buffer.source(clientBuffer)
        val key = BufferKey(base.address(), source.address(), texture.address())

        val cached = entry.texture
        if (cached != null &&
            entry.generation == generation &&
            entry.direct == direct &&
            entry.bufferKey == key
        ) {
            return cached
        }
        if (cached != null &&
            entry.direct == direct &&
            entry.bufferKey == key &&
            bufferDamageEmpty(surface)
        ) {
            entry.generation = generation
            return cached
        }

        entry.clearTexture()
        val built = if (direct) {
            borrowDirect(texture, base, source)
        } else {
            null
        } ?: copySurface(texture, base)
        if (built == null) return null

        entry.texture = built
        entry.generation = generation
        entry.direct = direct
        entry.bufferKey = key
        return built
    }

    /**
     * Drops every cached presentation for [surface]. Pending GPU leases stay
     * registered with the GPU context; only the surface association goes away.
     */
    fun forget(surface: MemorySegment) {
        gpu.backend.assertThread()
        if (surface.isNullAddress()) return
        val entry = entries.remove(surface.address()) ?: return
        closeEntry(entry, deferredListener = true)
    }

    /**
     * Notifies Skia that sampler state of retained direct textures may have
     * been changed by wlroots. This performs no copy and no readback.
     */
    fun beforeDraw() {
        gpu.backend.assertThread()
        if (closed || closing) return
        notifyBorrowDescriptors()
    }

    private fun notifyBorrowDescriptors() {
        val leases = liveBorrowLeases
        for (index in leases.indices) {
            leases[index].descriptor?.glTextureParametersModified()
        }
    }

    override fun close() {
        gpu.backend.assertThread()
        if (closed || closing) return
        closing = true

        for (entry in entries.values) {
            try {
                closeEntry(entry, deferredListener = false)
            } catch (failure: Throwable) {
                gpu.backend.requestStop(failure)
            }
        }
        entries.clear()

        val slots = freeSlots.toList()
        freeSlots.clear()
        for (slot in slots) {
            destroyCopySlot(slot)
        }

        // In-use copy/borrow leases are released by gpu.close(): it abandons
        // Skia first and then releases every still-registered retirement,
        // including images retained by Compose Pictures.
        try {
            scratch.close()
        } finally {
            closed = true
        }
    }

    private fun entryFor(surface: MemorySegment): CacheEntry {
        val address = surface.address()
        val existing = entries[address]
        if (existing != null) return existing
        val entry = CacheEntry(address)
        val events = wlr_surface.events(surface)
        try {
            entry.destroyListener = SignalListener.attach(
                wlr_surface.events.destroy(events),
                onError = { failure -> gpu.backend.requestStop(failure) },
                deferClose = { task -> gpu.backend.dispatcher.defer(task) },
                onEvent = { onSurfaceDestroyed(entry) },
            )
            entry.unmapListener = SignalListener.attach(
                wlr_surface.events.unmap(events),
                onError = { failure -> gpu.backend.requestStop(failure) },
                deferClose = { task -> gpu.backend.dispatcher.defer(task) },
                onEvent = { onSurfaceUnmapped(entry) },
            )
        } catch (failure: Throwable) {
            closeEntry(entry, deferredListener = false)
            throw failure
        }
        entries[address] = entry
        return entry
    }

    private fun onSurfaceDestroyed(entry: CacheEntry) {
        if (entries[entry.address] === entry) {
            entries.remove(entry.address)
        }
        // Detach both listeners synchronously (wlr_surface asserts that its
        // signal lists are empty after destroy), but keep their arenas alive
        // until this dispatch returns in case the emitter cached a link.
        closeEntry(entry, deferredListener = true)
    }

    private fun onSurfaceUnmapped(entry: CacheEntry) {
        if (entries[entry.address] === entry) {
            entry.clearTexture()
        }
    }

    private fun closeEntry(entry: CacheEntry, deferredListener: Boolean) {
        try {
            entry.clearTexture()
        } finally {
            val destroyListener = entry.destroyListener
            val unmapListener = entry.unmapListener
            entry.destroyListener = null
            entry.unmapListener = null
            closeSignalListener(destroyListener, deferredListener)
            closeSignalListener(unmapListener, deferredListener)
        }
    }

    private fun closeSignalListener(listener: SignalListener?, deferred: Boolean) {
        listener ?: return
        if (deferred) {
            // forget() is commonly called by another wl_signal destroy
            // listener. Removing our wl_listener now is safe, but freeing its
            // arena before the signal emission returns could invalidate the
            // emitter's cached next pointer.
            listener.detach()
            try {
                gpu.backend.dispatcher.defer(Runnable { listener.close() })
            } catch (failure: Throwable) {
                // The loop is already gone; leaving the arena for process exit
                // is safer than a potential use-after-free.
            }
        } else {
            listener.close()
        }
    }

    private fun bufferDamageEmpty(surface: MemorySegment): Boolean {
        val region = wlr_surface.buffer_damage(surface)
        val extents = pixman_region32.extents(region)
        return pixman_box32.x1(extents) >= pixman_box32.x2(extents) ||
            pixman_box32.y1(extents) >= pixman_box32.y2(extents)
    }

    private fun borrowDirect(
        texture: MemorySegment,
        base: MemorySegment,
        source: MemorySegment,
    ): SurfaceTexture? {
        if (source.isNullAddress()) return null
        val width = wlr_texture.width(texture)
        val height = wlr_texture.height(texture)
        if (width <= 0 || height <= 0) return null

        C.wlr_gles2_texture_get_attribs(texture, glesAttribs)
        val target = wlr_gles2_texture_attribs.target(glesAttribs)
        val textureId = wlr_gles2_texture_attribs.tex(glesAttribs)
        val hasAlpha = wlr_gles2_texture_attribs.has_alpha(glesAttribs)
        if (target != C.GL_TEXTURE_2D() || textureId == 0) return null

        if (!C.wlr_buffer_get_dmabuf(source, dmabufAttribs)) return null
        val format = wlr_dmabuf_attributes.format(dmabufAttribs)
        val alphaType = when (format) {
            C.DRM_FORMAT_ARGB8888() -> if (hasAlpha) ColorAlphaType.PREMUL else ColorAlphaType.OPAQUE
            C.DRM_FORMAT_XRGB8888() -> ColorAlphaType.OPAQUE
            else -> return null
        }
        if (wlr_dmabuf_attributes.width(dmabufAttribs) != width ||
            wlr_dmabuf_attributes.height(dmabufAttribs) != height ||
            wlr_dmabuf_attributes.n_planes(dmabufAttribs) <= 0
        ) {
            return null
        }

        val lockedBase = C.wlr_buffer_lock(base)
        if (lockedBase.isNullAddress()) return null

        val lease = BorrowLease(lockedBase)
        val token = try {
            gpu.retirement { finishBorrowLease(lease) }
        } catch (failure: Throwable) {
            finishBorrowLease(lease)
            throw failure
        }

        val image = try {
            gpu.withCurrent {
                val descriptor = BackendTexture.makeGL(
                    width,
                    height,
                    false,
                    textureId,
                    target,
                    C.GL_RGBA8_OES(),
                )
                lease.descriptor = descriptor
                descriptor.glTextureParametersModified()
                liveBorrowLeases.add(lease)
                val borrowed = Image.borrowTextureFrom(
                    gpu.skia,
                    descriptor,
                    SurfaceOrigin.TOP_LEFT,
                    ColorType.RGBA_8888,
                    alphaType,
                    null,
                ) { token.request() }
                if (borrowed == null) {
                    token.request()
                }
                borrowed
            }
        } catch (lost: RendererLostException) {
            token.request()
            throw lost
        } catch (failure: Throwable) {
            token.request()
            null
        }
        if (image == null) return null

        return SurfaceTexture(image, width, height, TextureMode.Borrowed)
    }

    private fun copySurface(
        texture: MemorySegment,
        base: MemorySegment,
    ): SurfaceTexture? {
        val width = wlr_texture.width(texture)
        val height = wlr_texture.height(texture)
        if (width <= 0 || height <= 0) return null

        val lockedBase = C.wlr_buffer_lock(base)
        if (lockedBase.isNullAddress()) return null
        // The client-buffer owns the imported texture and prevents in-place
        // uploads while locked. Its DMA-BUF texture retains the source itself.
        // A SHM source may already be released after upload: re-locking it here
        // would emit a second wl_buffer.release without another client attach.

        var activeLease: CopyLease? = null
        try {
            val built = gpu.withCurrent {
                val slot = obtainCopySlot(width, height)
                val lease = CopyLease(slot, lockedBase)
                activeLease = lease
                try {
                    val token = gpu.retirement { finishCopyLease(lease) }
                    lease.token = token
                    try {
                        drawCopy(slot, texture)
                        // The copy has been submitted. Client-buffer locks only
                        // need to cover that GPU read, not the lifetime of the
                        // immutable destination image.
                        scheduleSourceRelease(lease)
                        gpu.skia.resetGLAll()
                        val descriptor = BackendTexture.makeGL(
                            width,
                            height,
                            false,
                            slot.textureId,
                            slot.textureTarget,
                            C.GL_RGBA8_OES(),
                        )
                        lease.descriptor = descriptor
                        descriptor.glTextureParametersModified()
                        val image = Image.borrowTextureFrom(
                            gpu.skia,
                            descriptor,
                            SurfaceOrigin.TOP_LEFT,
                            ColorType.RGBA_8888,
                            if (slot.hasAlpha) ColorAlphaType.PREMUL else ColorAlphaType.OPAQUE,
                            null,
                        ) { token.request() }
                        if (image == null) {
                            token.request()
                            throw IllegalStateException(
                                "Skia could not borrow the compositor-owned ${width}x$height ARGB8888 surface texture",
                            )
                        }
                        SurfaceTexture(image, width, height, TextureMode.Copied)
                    } catch (failure: Throwable) {
                        token.request()
                        throw failure
                    }
                } catch (failure: Throwable) {
                    if (lease.token == null) finishCopyLease(lease, reusable = false)
                    throw failure
                }
            }
            return built
        } catch (failure: Throwable) {
            if (activeLease == null) {
                C.wlr_buffer_unlock(lockedBase)
            }
            throw failure
        }
    }

    private fun drawCopy(slot: CopySlot, texture: MemorySegment) {
        val renderPass = C.wlr_renderer_begin_buffer_pass(
            gpu.backend.renderer,
            slot.buffer,
            MemorySegment.NULL,
        )
        if (renderPass.isNullAddress()) {
            throw IllegalStateException(
                "wlroots could not begin a GPU copy pass for a ${slot.width}x${slot.height} ARGB8888 buffer",
            )
        }
        C.glBindBuffer(C.GL_ARRAY_BUFFER(), 0)

        textureOptions.fill(0.toByte())
        wlr_render_texture_options.texture(textureOptions, texture)
        val sourceBox = wlr_render_texture_options.src_box(textureOptions)
        wlr_fbox.x(sourceBox, 0.0)
        wlr_fbox.y(sourceBox, 0.0)
        wlr_fbox.width(sourceBox, slot.width.toDouble())
        wlr_fbox.height(sourceBox, slot.height.toDouble())
        val destinationBox = wlr_render_texture_options.dst_box(textureOptions)
        wlr_box.x(destinationBox, 0)
        wlr_box.y(destinationBox, 0)
        wlr_box.width(destinationBox, slot.width)
        wlr_box.height(destinationBox, slot.height)
        wlr_render_texture_options.transform(textureOptions, C.WL_OUTPUT_TRANSFORM_NORMAL())
        wlr_render_texture_options.filter_mode(textureOptions, C.WLR_SCALE_FILTER_NEAREST())
        wlr_render_texture_options.blend_mode(textureOptions, C.WLR_RENDER_BLEND_MODE_NONE())
        C.wlr_render_pass_add_texture(renderPass, textureOptions)
        if (!C.wlr_render_pass_submit(renderPass)) {
            throw IllegalStateException(
                "wlroots failed to submit a ${slot.width}x${slot.height} ARGB8888 GPU copy pass",
            )
        }
        // The pass sampled a client texture and may have changed sampler
        // parameters that Skia also uses through a retained direct image.
        notifyBorrowDescriptors()
    }

    private fun obtainCopySlot(width: Int, height: Int): CopySlot {
        for (index in freeSlots.indices) {
            val slot = freeSlots[index]
            if (slot.width == width && slot.height == height) {
                freeSlots.removeAt(index)
                return slot
            }
        }
        return createCopySlot(width, height)
    }

    private fun createCopySlot(width: Int, height: Int): CopySlot {
        val formats = C.wlr_renderer_get_texture_formats(
            gpu.backend.renderer,
            wlr_allocator.buffer_caps(gpu.backend.allocator),
        )
        if (formats.isNullAddress()) {
            throw IllegalStateException("The wlroots renderer exposed no allocatable texture formats")
        }
        val format = C.wlr_drm_format_set_get(formats, C.DRM_FORMAT_ARGB8888())
        if (format.isNullAddress()) {
            throw IllegalStateException("The wlroots renderer does not support ARGB8888 GPU copies")
        }

        val candidates = modifierCandidates(format)
        var attempted = 0
        for (candidate in candidates) {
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
                C.wlr_gles2_texture_get_attribs(texture, glesAttribs)
                val target = wlr_gles2_texture_attribs.target(glesAttribs)
                val textureId = wlr_gles2_texture_attribs.tex(glesAttribs)
                val hasAlpha = wlr_gles2_texture_attribs.has_alpha(glesAttribs)
                if (target != C.GL_TEXTURE_2D() || textureId == 0) continue

                success = true
                preferredModifier = candidate
                return CopySlot(buffer, texture, textureId, target, hasAlpha, width, height)
            } finally {
                if (!success) {
                    if (!texture.isNullAddress()) {
                        C.wlr_texture_destroy(texture)
                    }
                    C.wlr_buffer_drop(buffer)
                }
            }
        }
        throw IllegalStateException(
            "No usable ARGB8888 GPU copy buffer for ${width}x$height after $attempted format attempts",
        )
    }

    private fun modifierCandidates(format: MemorySegment): List<Long?> {
        val length = wlr_drm_format.len(format)
        if (length <= 0L) return listOf<Long?>(null)

        val modifierPointer = wlr_drm_format.modifiers(format)
        if (modifierPointer.isNullAddress()) return listOf<Long?>(null)
        val modifiers = modifierPointer.reinterpret(length * 8L)
        val declared = LinkedHashSet<Long>()
        for (index in 0L until length) {
            declared.add(modifiers.get(ValueLayout.JAVA_LONG, index * 8L))
        }
        if (declared.isEmpty()) return listOf<Long?>(null)

        val ordered = ArrayList<Long>(declared.size + 1)
        val preferred = preferredModifier
        if (preferred != null) {
            declared.remove(preferred)
            ordered.add(preferred)
        }
        val linear = C.DRM_FORMAT_MOD_LINEAR()
        if (declared.remove(linear)) ordered.add(linear)
        val invalid = C.DRM_FORMAT_MOD_INVALID()
        if (declared.remove(invalid)) ordered.add(invalid)
        val remaining = declared.toMutableList()
        remaining.sortWith(Comparator { first: Long, second: Long ->
            java.lang.Long.compareUnsigned(first, second)
        })
        ordered.addAll(remaining)
        return ordered.map { it as Long? }
    }

    private fun createBuffer(
        width: Int,
        height: Int,
        declaredFormat: MemorySegment,
        candidate: Long?,
    ): MemorySegment {
        if (candidate == null) {
            return C.wlr_allocator_create_buffer(
                gpu.backend.allocator,
                width,
                height,
                declaredFormat,
            )
        }
        return singleModifierFormat(width, height, candidate)
    }

    private fun singleModifierFormat(width: Int, height: Int, modifier: Long): MemorySegment {
        val arena = Arena.ofConfined()
        try {
            val format = arena.allocate(wlr_drm_format.layout())
            val modifiers = arena.allocate(ValueLayout.JAVA_LONG, 1)
            modifiers.set(ValueLayout.JAVA_LONG, 0, modifier)
            wlr_drm_format.format(format, C.DRM_FORMAT_ARGB8888())
            wlr_drm_format.len(format, 1)
            wlr_drm_format.capacity(format, 1)
            wlr_drm_format.modifiers(format, modifiers)
            return C.wlr_allocator_create_buffer(gpu.backend.allocator, width, height, format)
        } finally {
            arena.close()
        }
    }

    /**
     * Unlocks the client buffers once the copy's GPU read has been fenced.
     * The destination image token remains responsible for its own buffer; if
     * retiring the source lease is not possible during shutdown, that token's
     * cleanup (or gpu.close()) still releases the locks.
     */
    private fun scheduleSourceRelease(lease: CopyLease) {
        try {
            gpu.retirement { releaseLock(lease) }.request()
        } catch (failure: Throwable) {
            // gpu.close() releases the image lease, whose cleanup releases
            // these locks if this extra retirement cannot be registered.
        }
    }

    private fun finishBorrowLease(lease: BorrowLease) {
        if (lease.finished) return
        lease.finished = true
        liveBorrowLeases.remove(lease)
        try {
            lease.descriptor?.close()
        } finally {
            releaseLock(lease)
        }
    }

    private fun finishCopyLease(lease: CopyLease, reusable: Boolean = true) {
        if (lease.finished) return
        lease.finished = true
        val slot = lease.slot
        var keep = false
        try {
            lease.descriptor?.close()
            keep = reusable && !closing && !closed &&
                freeSlots.size < MAX_FREE_SLOTS &&
                freeSlots.count { it.width == slot.width && it.height == slot.height } < MAX_FREE_PER_SIZE &&
                isSlotUseful(slot)
            if (keep) freeSlots.add(slot)
        } finally {
            if (!keep) destroyCopySlot(slot)
            releaseLock(lease)
        }
    }

    private fun isSlotUseful(slot: CopySlot): Boolean {
        for (entry in entries.values) {
            val texture = entry.texture ?: continue
            if (texture.width == slot.width && texture.height == slot.height) return true
        }
        return false
    }

    private fun destroyCopySlot(slot: CopySlot) {
        if (slot.destroyed) return
        slot.destroyed = true
        // A lost renderer may already have invalidated its GL objects. Leaving
        // the buffers to the renderer teardown avoids GL calls without a live
        // context; the process is already terminating.
        if (gpu.backend.isRendererLost) return
        try {
            withNativeGl {
                C.wlr_texture_destroy(slot.texture)
            }
        } catch (failure: Throwable) {
            // No valid GL context remains; leave the buffer to renderer
            // teardown instead of issuing more GL commands without one.
            gpu.backend.requestStop(failure)
            return
        }
        C.wlr_buffer_drop(slot.buffer)
    }

    /**
     * Makes wlroots' EGL context current for native cleanup without touching
     * the Skia context, which may already have been abandoned by
     * [WlrootsGpuContext.close]. When called from an active render pass this is
     * a no-op.
     */
    private fun <T> withNativeGl(block: () -> T): T {
        val display = gpu.display
        val context = gpu.nativeContext
        val previousDisplay = C.eglGetCurrentDisplay()
        val previousContext = C.eglGetCurrentContext()
        if (previousDisplay.address() == display.address() &&
            previousContext.address() == context.address()
        ) {
            return block()
        }
        val previousDraw = if (previousContext.isNullAddress()) {
            MemorySegment.NULL
        } else {
            C.eglGetCurrentSurface(C.EGL_DRAW())
        }
        val previousRead = if (previousContext.isNullAddress()) {
            MemorySegment.NULL
        } else {
            C.eglGetCurrentSurface(C.EGL_READ())
        }
        gpu.checkEgl(
            C.eglMakeCurrent(display, MemorySegment.NULL, MemorySegment.NULL, context),
            "eglMakeCurrent(GPU texture cleanup)",
        )
        var primaryFailure: Throwable? = null
        try {
            return block()
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val restoreDisplay = if (previousDisplay.isNullAddress()) display else previousDisplay
            try {
                gpu.checkEgl(
                    C.eglMakeCurrent(restoreDisplay, previousDraw, previousRead, previousContext),
                    "eglMakeCurrent(GPU cleanup restore)",
                )
            } catch (restoreFailure: Throwable) {
                val primary = primaryFailure
                if (primary != null) primary.addSuppressed(restoreFailure) else throw restoreFailure
            }
        }
    }

    private fun releaseLock(lease: CopyLease) {
        if (lease.locksReleased) return
        lease.locksReleased = true
        C.wlr_buffer_unlock(lease.base)
    }

    private fun releaseLock(lease: BorrowLease) {
        if (lease.locksReleased) return
        lease.locksReleased = true
        C.wlr_buffer_unlock(lease.base)
    }

    private companion object {
        const val MAX_FREE_SLOTS = 8
        const val MAX_FREE_PER_SIZE = 2
    }
}

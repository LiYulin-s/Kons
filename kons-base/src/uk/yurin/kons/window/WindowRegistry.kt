package uk.yurin.kons.window

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.wlroots.OutputId
import uk.yurin.wlroots.SurfaceId
import uk.yurin.wlroots.ToplevelId
import uk.yurin.wlroots.ToplevelRequest
import uk.yurin.wlroots.ToplevelState
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.WlrootsToplevel
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.generated.*
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C

/**
 * Owns the per-window presentation adapters and the surface trees used for
 * drawing and input.
 *
 * Toplevel metadata, configure/ack state and decoration negotiation live in
 * [WlrootsToplevel]; this registry only projects that state synchronously into
 * [NativeWindow], publishes one stable slot per mapped role via
 * [windowSlots], and keeps the wlroots surface/popup listeners that
 * describe the rendering and input tree. It never owns a placement or stacking
 * policy.
 */
internal class WindowRegistry(private val runtime: CompositorRuntime) : AutoCloseable {
    private val arena = Arena.ofShared()
    private val count = arena.allocate(ValueLayout.JAVA_INT)
    private val popupBox = wlr_box.allocate(arena)
    private val whenValue = timespec.allocate(arena)
    private val windows = LinkedHashMap<ToplevelId, Entry>()
    private val surfaces = HashMap<Long, SurfaceRecord>()
    private val mappedWindows = MutableStateFlow<List<WindowSlot>>(emptyList())
    private var collecting: Entry? = null
    private var closed = false
    private val iterator = wlr_surface_iterator_func_t.allocate({ surface, x, y, _ ->
        try {
            val entry = checkNotNull(collecting)
            val record = ensureSurface(entry, surface)
            record.value.x = x - entry.window.contentGeometry.left
            record.value.y = y - entry.window.contentGeometry.top
            record.refresh()
            entry.collected.add(record.value)
        } catch (failure: Throwable) {
            runtime.backend.requestStop(failure)
        }
    }, arena)

    /**
     * Mapped native windows as stable slots, in creation order.
     *
     * A slot is allocated once per registered role and keeps its identity
     * across metadata configurations and unmap/remap cycles; only a mapped
     * membership transition republishes this list. Native state is projected
     * into the slot; the list never becomes a placement or stacking source.
     */
    val windowSlots: StateFlow<List<WindowSlot>> = mappedWindows.asStateFlow()

    fun windowForSurface(surface: MemorySegment): NativeWindow? = surfaces[surface.address()]?.value?.window

    fun surface(id: SurfaceId): NativeSurface? {
        runtime.backend.assertThread()
        for (record in surfaces.values) {
            if (record.value.id == id && record.value.isAlive) return record.value
        }
        return null
    }

    fun window(id: WindowId): NativeWindow? {
        runtime.backend.assertThread()
        return windows[ToplevelId(id.value)]?.window
    }

    fun newToplevel(toplevel: WlrootsToplevel) {
        runtime.backend.assertThread()
        if (closed || windows.containsKey(toplevel.id)) return
        val window = NativeWindow(WindowId(toplevel.id.value), runtime, toplevel)
        val entry = Entry(window, toplevel)
        windows[toplevel.id] = entry
        ensureSurface(entry, toplevel.surface)
        entry.observe()
        toplevel.onRequest = { request -> handleRequest(window, request) }
    }

    /**
     * Republishes the mapped slots from the creation-ordered role map.
     * Call only on mapped membership transitions (map, unmap, destroy, close);
     * metadata commits must not recreate slots or republish identities.
     */
    private fun publishWindows() {
        if (closed) {
            mappedWindows.value = emptyList()
            return
        }
        val mapped = ArrayList<WindowSlot>(windows.size)
        for (entry in windows.values) {
            val window = entry.window
            if (window.isAlive && window.isMapped) mapped.add(entry.slot)
        }
        mappedWindows.value = mapped
    }

    private fun handleRequest(window: NativeWindow, request: ToplevelRequest): Boolean {
        runtime.backend.assertThread()
        if (!window.isAlive) return false
        return when (request) {
            is ToplevelRequest.Maximize -> {
                val handled = window.request(WindowRequest.Maximize(request.maximized))
                if (handled) runtime.invalidate()
                handled
            }
            is ToplevelRequest.Fullscreen -> {
                val handled = window.request(
                    WindowRequest.Fullscreen(request.fullscreen, compositorOutput(request.outputId)),
                )
                if (handled) runtime.invalidate()
                handled
            }
            is ToplevelRequest.Minimize -> {
                val handled = window.request(WindowRequest.Minimize)
                if (handled) runtime.invalidate()
                handled
            }
            is ToplevelRequest.Move ->
                runtime.input.requestClientMove(window, request.seatClient, request.serial, null)
            is ToplevelRequest.Resize ->
                runtime.input.requestClientMove(
                    window,
                    request.seatClient,
                    request.serial,
                    request.edge,
                )
        }
    }

    fun newPopup(popup: MemorySegment) {
        runtime.backend.assertThread()
        val parent = wlr_xdg_popup.parent(popup)
        val window = windowForSurface(parent)
        val entry = window?.let { windows[it.toplevel.id] }
        if (entry == null) {
            C.wlr_xdg_popup_destroy(popup)
            return
        }
        val base = wlr_xdg_popup.base(popup)
        val surface = wlr_xdg_surface.surface(base)
        ensureSurface(entry, surface)
        val listeners = ArrayList<SignalListener>()
        fun listen(signal: MemorySegment, callback: (MemorySegment) -> Unit) {
            listeners.add(listener(signal, callback))
        }
        fun configure() {
            constrainPopup(entry.window, popup)
            C.wlr_xdg_surface_schedule_configure(base)
        }
        listen(wlr_surface.events.commit(wlr_surface.events(surface))) {
            if (wlr_xdg_surface.initial_commit(base)) configure()
            refresh(entry)
        }
        listen(wlr_xdg_popup.events.reposition(wlr_xdg_popup.events(popup))) { configure() }
        listen(wlr_xdg_popup.events.destroy(wlr_xdg_popup.events(popup))) {
            entry.popups.remove(popup.address())
            listeners.forEach { it.close() }
            refresh(entry)
        }
        entry.popups[popup.address()] = Popup(listeners)
    }

    private fun refresh(entry: Entry) {
        val window = entry.window
        if (!window.isAlive || closed) return
        if (window.isMapped) {
            entry.collected.clear()
            collecting = entry
            try {
                C.wlr_xdg_surface_for_each_surface(entry.xdgSurface, iterator, MemorySegment.NULL)
            } finally {
                collecting = null
            }
            if (window.surfaces.size != entry.collected.size ||
                window.surfaces.indices.any { window.surfaces[it] !== entry.collected[it] }
            ) {
                window.surfaces.clear()
                window.surfaces.addAll(entry.collected)
            }
        }
        runtime.captureWindowChanged(window.id)
    }

    private fun ensureSurface(entry: Entry, surface: MemorySegment): SurfaceRecord {
        return surfaces.getOrPut(surface.address()) {
            SurfaceRecord(entry, NativeSurface(entry.window, runtime.backend.surfaceId(surface), surface))
                .also { entry.records.add(it) }
        }
    }

    private fun constrainPopup(window: NativeWindow, popup: MemorySegment) {
        val presentation = window.presentation
        val bounds = popupConstraintBounds(
            coordinates = presentation?.coordinates,
            presentationSize = presentation?.size ?: IntSize.Zero,
            geometry = window.contentGeometry,
            desktop = runtime.backend.desktopBounds,
        )
        wlr_box.x(popupBox, bounds.left)
        wlr_box.y(popupBox, bounds.top)
        wlr_box.width(popupBox, bounds.width.coerceAtLeast(1))
        wlr_box.height(popupBox, bounds.height.coerceAtLeast(1))
        C.wlr_xdg_popup_unconstrain_from_box(popup, popupBox)
    }

    fun sendFrameDone(output: WlrootsOutput, nanoTime: Long) {
        runtime.backend.assertThread()
        for (entry in windows.values) {
            val window = entry.window
            val p = window.presentation ?: continue
            if (!window.isMapped || !window.isAlive ||
                p.size.width <= 0 || p.size.height <= 0 ||
                entry.lastFrameTime == nanoTime
            ) {
                continue
            }
            val coords = p.coordinates ?: continue
            if (!coords.isAttached) continue
            val nativeBounds = nativeSurfaceUnion(window.contentGeometry.size, window.surfaces)
            val windowBounds = frameBounds(coords, nativeBounds, runtime.backend.desktopBounds)
            if (!windowBounds.intersects(output.state.value.bounds)) {
                continue
            }
            sendFrameDone(entry, nanoTime)
        }
    }

    /**
     * Synchronizes `wl_surface.enter/leave`, `wp_fractional_scale_v1`, and
     * `wl_surface.preferred_buffer_scale/transform` for every live window surface
     * against the current output layout.
     */
    fun syncSurfaceOutputs() {
        runtime.backend.assertThread()
        if (closed) return
        val liveOutputs = runtime.backend.outputs.value.filter { it.isAlive && it.state.value.enabled }
        val desktop = runtime.backend.desktopBounds
        for (entry in windows.values) {
            val window = entry.window
            if (!window.isAlive) continue
            val p = window.presentation
            val coords = p?.coordinates?.takeIf { it.isAttached }
            val overlapping = if (coords != null && p.size.width > 0 && p.size.height > 0) {
                val nativeBounds = nativeSurfaceUnion(window.contentGeometry.size, window.surfaces)
                val windowBounds = frameBounds(coords, nativeBounds, desktop)
                val hits = liveOutputs.filter { windowBounds.intersects(it.state.value.bounds) }
                hits.ifEmpty { liveOutputs.take(1) }
            } else {
                liveOutputs.take(1)
            }
            val maxScale = overlapping.maxOfOrNull { it.state.value.scale }?.coerceAtLeast(1f) ?: 1f
            val preferredTransform = overlapping.firstOrNull()?.state?.value?.transform ?: 0
            for (record in entry.records) {
                if (record.value.isAlive) {
                    record.syncOutputs(overlapping, maxScale, preferredTransform)
                }
            }
        }
    }

    /** Successful capture advances mapped clients even when no presentation/output currently sees them. */
    fun sendCapturedFrameDone(id: WindowId, nanoTime: Long) {
        runtime.backend.assertThread()
        val entry = windows[ToplevelId(id.value)] ?: return
        if (!entry.window.isAlive || !entry.window.isMapped) return
        sendFrameDone(entry, nanoTime)
    }

    private fun sendFrameDone(entry: Entry, nanoTime: Long) {
        if (entry.lastFrameTime == nanoTime) return
        entry.lastFrameTime = nanoTime
        timespec.tv_sec(whenValue, nanoTime / 1_000_000_000L)
        timespec.tv_nsec(whenValue, nanoTime % 1_000_000_000L)
        for (surface in entry.window.surfaces) {
            if (surface.isAlive && surface.isMapped) C.wlr_surface_send_frame_done(surface.handle, whenValue)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        mappedWindows.value = emptyList()
        windows.values.toList().forEach { it.dispose() }
        windows.clear()
        arena.close()
    }

    private fun listener(signal: MemorySegment, block: (MemorySegment) -> Unit) = SignalListener.attach(
        signal,
        { failure -> runtime.backend.requestStop(failure) },
        runtime.backend.dispatcher::defer,
        block,
    )

    private inner class SurfaceRecord(val entry: Entry, val value: NativeSurface) {
        private val listeners = ArrayList<SignalListener>()
        private var inputRegionInitialized = false
        private val isRoot = value.handle.address() == entry.rootSurfaceAddress
        private val enteredOutputs = LinkedHashMap<OutputId, WlrootsOutput>()
        private var lastNotifiedScale: Float = -1f
        private var lastNotifiedTransform: Int = -1

        fun syncOutputs(overlapping: List<WlrootsOutput>, maxScale: Float, transform: Int) {
            if (!value.isAlive) return
            val targetIds = HashSet<OutputId>(overlapping.size)
            for (output in overlapping) {
                targetIds.add(output.id)
                if (!enteredOutputs.containsKey(output.id)) {
                    C.wlr_surface_send_enter(value.handle, output.handle)
                    enteredOutputs[output.id] = output
                }
            }
            val iter = enteredOutputs.entries.iterator()
            while (iter.hasNext()) {
                val (id, out) = iter.next()
                if (id !in targetIds) {
                    if (out.isAlive) C.wlr_surface_send_leave(value.handle, out.handle)
                    iter.remove()
                }
            }
            if (lastNotifiedScale != maxScale) {
                lastNotifiedScale = maxScale
                C.wlr_fractional_scale_v1_notify_scale(value.handle, maxScale.toDouble())
                C.wlr_surface_set_preferred_buffer_scale(
                    value.handle,
                    kotlin.math.ceil(maxScale.toDouble()).toInt().coerceAtLeast(1),
                )
            }
            if (lastNotifiedTransform != transform) {
                lastNotifiedTransform = transform
                C.wlr_surface_set_preferred_buffer_transform(value.handle, transform)
            }
        }

        init {
            val events = wlr_surface.events(value.handle)
            fun listen(signal: MemorySegment, block: (MemorySegment) -> Unit) {
                listeners.add(listener(signal, block))
            }
            listen(wlr_surface.events.commit(events)) {
                value.generation++
                // The toplevel wrapper owns the initial configure and
                // decoration negotiation; this listener only advances the
                // rendering generation and surface tree.
                refresh()
                refresh(entry)
            }
            listen(wlr_surface.events.map(events)) {
                value.isMapped = true
                refresh(entry)
            }
            listen(wlr_surface.events.unmap(events)) {
                value.isMapped = false
                runtime.input.removeSurface(value)
                runtime.graphics.forgetSurface(value.handle)
                if (isRoot) {
                    runtime.input.forgetWindow(entry.window)
                    entry.window.surfaces.clear()
                }
                refresh(entry)
            }
            listen(wlr_surface.events.new_subsurface(events)) { sub ->
                ensureSurface(entry, wlr_subsurface.surface(sub))
                refresh(entry)
            }
            listen(wlr_surface.events.destroy(events)) { dispose() }
            refresh()
        }

        fun refresh() {
            if (!value.isAlive) return
            val current = wlr_surface.current(value.handle)
            val size = IntSize(wlr_surface_state.width(current), wlr_surface_state.height(current))
            val sizeChanged = size != value.size
            value.size = size
            value.isMapped = wlr_surface.mapped(value.handle)
            // new_subsurface is emitted when the child enters the parent's
            // current tree, after its synchronized first commit may have run.
            // Seed that already-mapped state: a static child need not commit
            // again, and all presentation/capture draws require a revision.
            if (value.isMapped && value.generation == 0L) value.generation = 1L
            if (sizeChanged || !inputRegionInitialized ||
                (wlr_surface_state.committed(current) and C.WLR_SURFACE_STATE_INPUT_REGION()) != 0
            ) {
                val region = wlr_surface.input_region(value.handle)
                val rectangles = C.pixman_region32_rectangles(region, count)
                val length = count.get(ValueLayout.JAVA_INT, 0)
                val result = ArrayList<IntRect>(length)
                val stride = pixman_box32_t.layout().byteSize()
                for (i in 0 until length) {
                    val rect = rectangles.asSlice(i * stride, stride)
                    result.add(
                        IntRect(
                            pixman_box32_t.x1(rect),
                            pixman_box32_t.y1(rect),
                            pixman_box32_t.x2(rect),
                            pixman_box32_t.y2(rect),
                        ),
                    )
                }
                value.inputRegions = result
                inputRegionInitialized = true
            }
        }

        fun dispose() {
            if (!value.isAlive) return
            runtime.input.removeSurface(value)
            runtime.graphics.forgetSurface(value.handle)
            value.isAlive = false
            value.isMapped = false
            listeners.forEach { it.close() }
            listeners.clear()
            surfaces.remove(value.handle.address())
            entry.records.remove(this)
            entry.window.surfaces.remove(value)
            runtime.captureWindowChanged(entry.window.id)
            runtime.invalidate()
        }
    }

    private inner class Entry(val window: NativeWindow, val toplevel: WlrootsToplevel) {
        val records = ArrayList<SurfaceRecord>()
        val collected = ArrayList<NativeSurface>()
        val popups = LinkedHashMap<Long, Popup>()
        /** Read through the owner-checked accessor once while the role is guaranteed live. */
        val xdgSurface: MemorySegment = toplevel.xdgSurface
        val rootSurfaceAddress: Long = toplevel.surface.address()
        var lastFrameTime = Long.MIN_VALUE
        private var observer: AutoCloseable? = null
        private var disposed = false

        /**
         * One slot for the role's whole lifetime. It captures only the
         * observable [WindowHandle] projection; presentation, focus and
         * protocol policy belong to the WM modifier applied by the caller.
         */
        val slot: WindowSlot = windowSlot(window) { state, onRequest ->
            windowInputModifier(window, state, onRequest)
        }

        fun observe() {
            observer = toplevel.observeState(::applyState)
        }

        private fun applyState(state: ToplevelState) {
            if (disposed) return
            val wasMapped = window.isMapped
            window.title = state.title
            window.appId = state.appId
            window.minSize = state.minSize.toIntSize()
            window.maxSize = state.maxSize.toIntSize()
            window.contentGeometry = state.contentGeometry.toIntRect()
            window.isMapped = state.isMapped
            window.decoration = state.decorationMode
            if (!state.isAlive) {
                window.isAlive = false
                window.isMapped = false
                dispose()
                return
            }
            window.isAlive = true
            if (state.isMapped && !wasMapped) {
                window.presentation?.let { presentation ->
                    runtime.updatePresentation(
                        window,
                        presentation,
                        presentation.size,
                        presentation.configuration,
                    )
                }
            }
            if (state.isMapped != wasMapped) publishWindows()
            runtime.captureWindowChanged(window.id)
            runtime.invalidate()
        }

        fun dispose() {
            if (disposed) return
            disposed = true
            observer?.close()
            observer = null
            toplevel.onRequest = null
            runtime.input.forgetWindow(window)
            window.presentation = null
            windows.remove(window.toplevel.id)
            window.isAlive = false
            window.isMapped = false
            publishWindows()
            popups.values.forEach { popup -> popup.listeners.forEach { it.close() } }
            popups.clear()
            records.toList().forEach { it.dispose() }
            window.surfaces.clear()
            runtime.captureWindowChanged(window.id)
            runtime.invalidate()
        }
    }

    private class Popup(val listeners: List<SignalListener>)

    private fun compositorOutput(id: OutputId?): WlrootsOutput? {
        if (id == null) return null
        return runtime.backend.outputs.value.firstOrNull { it.id == id }
    }
}

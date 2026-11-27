package uk.yurin.kons.capture

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.Matrix33
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.nativeSurfaceUnion
import uk.yurin.skiko.wlroots.TextureSampling
import uk.yurin.skiko.wlroots.WlrootsCaptureTarget
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.OutputId
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.generated.wlr_output

/**
 * Compositor-owned source inventory and GPU capture scheduler. All operations except reading
 * immutable StateFlow values run on the compositor owner. A consumer supplies its existing scope;
 * cancellation closes its targets without creating an independent service lifetime.
 */
class CaptureService internal constructor(private val runtime: CompositorRuntime) : AutoCloseable {
    private val owner get() = runtime.backend
    private val published = MutableStateFlow(CaptureInventory())
    val inventory: StateFlow<CaptureInventory> = published.asStateFlow()
    private val sources = LinkedHashMap<CaptureSource, CaptureSourceSnapshot>()
    private val windowVersions = HashMap<WindowId, WindowVersion>()
    private val outputObservers = LinkedHashMap<OutputId, OutputObservation>()
    private val targets = ArrayList<CaptureTarget>()
    private var version = 1L
    private var desktopVersion = version
    private var cursorVersion = version
    private var closed = false

    init {
        owner.assertThread()
        for (output in owner.outputs.value) outputAdded(output)
        refresh()
    }

    fun createTarget(
        scope: CoroutineScope,
        selection: CaptureSelection,
        cursorMode: CaptureCursorMode = CaptureCursorMode.Hidden,
    ): CaptureTarget {
        owner.assertThread()
        check(!closed) { "Capture service is closed" }
        val parent = requireNotNull(scope.coroutineContext[Job]) { "Capture target requires an owned scope Job" }
        check(parent.isActive) { "Capture target scope is not active" }
        val target = CaptureTarget(this, selection, cursorMode)
        targets.add(target)
        target.attach(parent)
        target.refresh()
        return target
    }

    internal fun assertOwner() = owner.assertThread()
    internal fun defer(action: Runnable) = owner.dispatcher.defer(action)
    internal val graphics get() = runtime.graphics
    internal fun rendererLost(failure: Throwable) = owner.requestStop(failure)

    internal fun sceneChanged() {
        if (closed) return
        desktopVersion = ++version
    }

    internal fun windowChanged(id: WindowId) {
        if (closed) return
        val content = windowVersions.getOrPut(id) { WindowVersion(CaptureSource.Window(id), version) }
        content.version = ++version
        val previous = sources[content.source]
        val window = runtime.registry.window(id)
        if (window == null || !window.isAlive || !window.isMapped) {
            if (window == null || !window.isAlive) windowVersions.remove(id)
            if (previous != null) refresh()
            return
        }
        val bounds = nativeSurfaceUnion(window.contentGeometry.size, window.surfaces, previous?.logicalBounds)
        if (previous == null || previous.logicalBounds != bounds || previous.title != window.title ||
            previous.appId != window.appId
        ) refresh()
    }

    internal fun cursorChanged() {
        if (closed) return
        cursorVersion = ++version
        // Video clocks request frames; cursor-only changes invalidate cached content without
        // allocating/rebuilding the public structural inventory on each physical motion.
    }

    internal fun outputAdded(output: WlrootsOutput) {
        if (closed || outputObservers.containsKey(output.id)) return
        // Native cursor damage includes image/animation/hide updates not caused by pointer motion.
        // The callback consumes no native cursor pointers and only invalidates generations.
        val damage = SignalListener.attach(
            wlr_output.events.damage(wlr_output.events(output.handle)),
            owner::requestStop,
            owner.dispatcher::defer,
        ) { cursorChanged() }
        outputObservers[output.id] = OutputObservation(damage)
        val observation = output.observeState { if (!closed) refresh() }
        outputObservers[output.id]?.state = observation
        forEachTarget { it.syncCursorLocks() }
        refresh()
    }

    internal fun outputRemoved(output: WlrootsOutput) {
        val observation = outputObservers.remove(output.id)
        observation?.state?.close()
        observation?.damage?.close()
        refresh()
    }

    internal fun refresh() {
        if (closed) return
        owner.assertThread()
        val next = LinkedHashMap<CaptureSource, CaptureSourceSnapshot>()
        for (output in owner.outputs.value) {
            val state = output.state.value
            if (!state.isAlive || !state.enabled || state.bounds.width <= 0 || state.bounds.height <= 0) continue
            val source = CaptureSource.Monitor(output.id)
            val bounds = state.bounds.toIntRect()
            next[source] = describe(source, state.name, null, bounds, desktopVersion)
        }
        for (slot in runtime.registry.windowSlots.value) {
            val window = runtime.registry.window(slot.id) ?: continue
            if (!window.isAlive || !window.isMapped) continue
            val source = windowVersions.getOrPut(window.id) { WindowVersion(CaptureSource.Window(window.id), version) }
            val bounds = nativeSurfaceUnion(window.contentGeometry.size, window.surfaces, sources[source.source]?.logicalBounds)
            if (bounds.width <= 0 || bounds.height <= 0) continue
            next[source.source] = describe(source.source, window.title, window.appId, bounds, source.version)
        }
        sources.clear()
        sources.putAll(next)
        windowVersions.keys.retainAll(next.keys.filterIsInstance<CaptureSource.Window>().map { it.window }.toSet())
        published.value = CaptureInventory(
            owner.desktopBounds.toIntRect(), next.values.toList(),
            runtime.focusedWindow?.takeIf { it.isAlive && it.isMapped }?.id,
        )
        forEachTarget { it.refresh() }
    }

    private fun describe(
        source: CaptureSource,
        title: String,
        appId: String?,
        bounds: IntRect,
        content: Long,
    ): CaptureSourceSnapshot {
        val previous = sources[source]
        val sourceGeneration = previous?.sourceGeneration ?: ++version
        val sizeGeneration = if (previous == null || previous.logicalBounds != bounds) ++version else previous.sizeGeneration
        if (previous != null && previous.title == title && previous.appId == appId &&
            previous.logicalBounds == bounds
        ) return previous
        return CaptureSourceSnapshot(source, title, appId, bounds, sourceGeneration, sizeGeneration, content)
    }

    internal fun snapshot(
        selection: CaptureSelection,
        cursor: CaptureCursorMode,
        previous: CaptureSourceSnapshot? = null,
    ): CaptureSourceSnapshot? {
        if (closed) return null
        if (previous != null && isCurrent(selection, cursor, previous)) {
            val metadata = (selection as? CaptureSelection.Source)?.source?.let { sources[it] }
            if (metadata == null || (metadata.title == previous.title && metadata.appId == previous.appId)) return previous
        }
        val snapshot = when (selection) {
            is CaptureSelection.Source -> sources[selection.source]
            CaptureSelection.Desktop -> desktopSnapshot(owner.desktopBounds.toIntRect(), "Desktop")
            is CaptureSelection.Area -> {
                val desktop = owner.desktopBounds.toIntRect()
                val area = selection.bounds
                if (area.width <= 0 || area.height <= 0 ||
                    area.left < desktop.left || area.top < desktop.top ||
                    area.right > desktop.right || area.bottom > desktop.bottom
                ) null else desktopSnapshot(area, "Area")
            }
        } ?: return null
        val content = contentVersion(selection, cursor)
        return if (snapshot.contentGeneration == content) snapshot else snapshot.copy(contentGeneration = content)
    }

    internal fun isCurrent(selection: CaptureSelection, cursor: CaptureCursorMode, snapshot: CaptureSourceSnapshot): Boolean {
        if (closed || snapshot.contentGeneration != contentVersion(selection, cursor)) return false
        return when (selection) {
            is CaptureSelection.Source -> {
                val current = sources[selection.source]
                current != null && current.sourceGeneration == snapshot.sourceGeneration &&
                    current.sizeGeneration == snapshot.sizeGeneration
            }
            CaptureSelection.Desktop -> desktopGeometry == snapshot.logicalBounds &&
                desktopGeometryGeneration == snapshot.sizeGeneration && hasMonitor()
            is CaptureSelection.Area -> selection.bounds == snapshot.logicalBounds &&
                desktopGeometryGeneration == snapshot.sizeGeneration && hasMonitor() &&
                selection.bounds.left >= desktopGeometry.left && selection.bounds.top >= desktopGeometry.top &&
                selection.bounds.right <= desktopGeometry.right && selection.bounds.bottom <= desktopGeometry.bottom
        }
    }

    private fun contentVersion(selection: CaptureSelection, cursor: CaptureCursorMode): Long {
        val source = (selection as? CaptureSelection.Source)?.source
        val content = if (source is CaptureSource.Window) windowVersions[source.window]?.version ?: 0L else desktopVersion
        return if (cursor == CaptureCursorMode.Embedded) maxOf(content, cursorVersion, desktopVersion) else content
    }

    private fun hasMonitor(): Boolean = sources.keys.any { it is CaptureSource.Monitor }

    private fun desktopSnapshot(bounds: IntRect, title: String): CaptureSourceSnapshot? {
        if (bounds.width <= 0 || bounds.height <= 0 || !hasMonitor()) return null
        // Desktop geometry changes advance desktopVersion through the runtime's normal invalidation.
        return CaptureSourceSnapshot(null, title, null, bounds, 1L, desktopGeometryGeneration, desktopVersion)
    }

    private var desktopGeometry = IntRect.Zero
    private var desktopGeometryGeneration = 1L
    internal fun desktopChanged() {
        if (closed) return
        val bounds = owner.desktopBounds.toIntRect()
        if (bounds != desktopGeometry) {
            desktopGeometry = bounds
            desktopGeometryGeneration = ++version
        }
        sceneChanged()
        refresh()
    }

    internal fun outputs(): List<WlrootsOutput> = owner.outputs.value

    internal fun draw(target: CaptureTarget, gpu: WlrootsCaptureTarget, snapshot: CaptureSourceSnapshot): Boolean {
        owner.assertThread()
        val bounds = snapshot.logicalBounds
        if (runtime.isSessionLocked) {
            // Defense in depth: never leak window surfaces (which bypass Compose) or desktop pixels while locked.
            return gpu.draw(bounds.width.coerceAtLeast(1), bounds.height.coerceAtLeast(1)) { canvas ->
                canvas.clear(0xFF000000.toInt())
            }
        }
        return when (val selection = target.selection) {
            is CaptureSelection.Source -> when (val source = selection.source) {
                is CaptureSource.Monitor -> {
                    val output = outputs().firstOrNull { it.id == source.output } ?: return false
                    graphics.drawMonitorCapture(gpu, output, target.cursorMode == CaptureCursorMode.Embedded)
                }
                is CaptureSource.Window -> {
                    val window = runtime.registry.window(source.window) ?: return false
                    if (!window.isAlive || !window.isMapped) return false
                    var drawable = false
                    for (surface in window.surfaces) {
                        if (!surface.isAlive || !surface.isMapped || surface.size.width <= 0 || surface.size.height <= 0) continue
                        if (graphics.surfaceTexture(surface.handle, surface.generation, TextureSampling.Copy) == null) return false
                        drawable = true
                    }
                    if (!drawable) return false
                    if (!gpu.draw(bounds.width, bounds.height) { canvas ->
                            for (surface in window.surfaces) {
                                if (!surface.isAlive || !surface.isMapped) continue
                                graphics.drawSurface(
                                    canvas, surface.handle, surface.generation,
                                    (surface.x - bounds.left).toFloat(), (surface.y - bounds.top).toFloat(),
                                    TextureSampling.Copy,
                                )
                            }
                        }) return false
                    if (target.cursorMode == CaptureCursorMode.Embedded && runtime.input.captureCursorWindow == window.id) {
                        val presentation = window.presentation
                        if (presentation?.isPlaced == true) {
                            val desktop = owner.desktopBounds
                            val p0 = presentation.toLocal(Offset(-desktop.left.toFloat(), -desktop.top.toFloat()))
                            val px = presentation.toLocal(Offset(1f - desktop.left, -desktop.top.toFloat()))
                            val py = presentation.toLocal(Offset(-desktop.left.toFloat(), 1f - desktop.top))
                            if (p0 != null && px != null && py != null &&
                                p0.isFinite() && px.isFinite() && py.isFinite()
                            ) {
                                val projection = Matrix33(
                                    px.x - p0.x, py.x - p0.x, p0.x - bounds.left,
                                    px.y - p0.y, py.y - p0.y, p0.y - bounds.top,
                                    0f, 0f, 1f,
                                )
                                // An image can straddle differently scaled/rotated outputs. Each
                                // raw output cursor fragment is normalized before this projection.
                                for (output in outputs()) {
                                    if (!output.isAlive || !output.state.value.enabled) continue
                                    if (!graphics.drawWindowCursor(gpu, output, projection)) return false
                                }
                            }
                        }
                    }
                    true
                }
            }
            CaptureSelection.Desktop, is CaptureSelection.Area -> {
                if (!graphics.drawDesktopCapture(gpu, bounds.toNativeRect())) return false
                if (target.cursorMode == CaptureCursorMode.Embedded) {
                    val projection = Matrix33(1f, 0f, -bounds.left.toFloat(), 0f, 1f, -bounds.top.toFloat(), 0f, 0f, 1f)
                    for (output in outputs()) {
                        if (!output.isAlive || !output.state.value.enabled) continue
                        if (!output.state.value.bounds.intersects(bounds.toNativeRect())) continue
                        if (!graphics.drawWindowCursor(gpu, output, projection)) return false
                    }
                }
                true
            }
        }
    }

    internal fun frameCaptured(source: CaptureSource?, timestamp: Long) {
        if (source is CaptureSource.Window) runtime.registry.sendCapturedFrameDone(source.window, timestamp)
    }

    internal fun forget(target: CaptureTarget) {
        targets.remove(target)
    }

    override fun close() {
        owner.assertThread()
        if (closed) return
        closed = true
        forEachTarget { it.fail(CaptureUnavailableException("Compositor capture closed")) }
        targets.clear()
        for (observation in outputObservers.values) {
            observation.state?.close()
            observation.damage.close()
        }
        outputObservers.clear()
        sources.clear()
        published.value = CaptureInventory()
    }

    private inline fun forEachTarget(action: (CaptureTarget) -> Unit) {
        var index = 0
        while (index < targets.size) {
            val target = targets[index]
            action(target)
            if (index < targets.size && targets[index] === target) index++
        }
    }

    private class WindowVersion(val source: CaptureSource.Window, var version: Long)

    private class OutputObservation(val damage: SignalListener, var state: AutoCloseable? = null)
}

private fun Offset.isFinite(): Boolean = x.isFinite() && y.isFinite()
private fun NativeRect.toIntRect() = IntRect(left, top, right, bottom)
private fun IntRect.toNativeRect() = NativeRect(left, top, right, bottom)

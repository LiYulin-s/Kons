package uk.yurin.wlroots

import java.lang.foreign.MemorySegment
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.wlr_session_lock_manager_v1
import uk.yurin.wlroots.ffm.generated.wlr_session_lock_surface_v1
import uk.yurin.wlroots.ffm.generated.wlr_session_lock_v1
import uk.yurin.wlroots.ffm.generated.wlr_surface

/** Live snapshot of an external `ext-session-lock-v1` surface mapped to one output. */
data class ExternalLockSurface(
    val outputId: OutputId,
    val surfaceId: SurfaceId,
    val surface: MemorySegment,
    val generation: Long,
    val mapped: Boolean,
)

/** Published state of the Wayland `ext-session-lock-v1` protocol manager. */
data class ExternalSessionLockState(
    val active: Boolean = false,
    val locked: Boolean = false,
    val surfaces: List<ExternalLockSurface> = emptyList(),
)

/**
 * Owns `wlr_session_lock_manager_v1` on the compositor owner thread.
 *
 * Follows the `ext-session-lock-v1` safety contract:
 * - Only one lock client may hold the session lock at a time; concurrent locks are immediately destroyed.
 * - Each `ext_session_lock_surface_v1` is configured to its output's logical size and reconfigured on layout changes.
 * - If a locked client dies without calling `unlock`, [onLockClientDiedWhileLocked] fires so the shell keeps
 *   the session protected with its built-in lock screen instead of exposing desktop windows.
 */
class WlrootsSessionLock internal constructor(
    private val backend: WlrootsBackend,
    private val onStateChanged: () -> Unit,
    private val onLockClientDiedWhileLocked: () -> Unit,
) : AutoCloseable {
    private val managerPtr: MemorySegment = WlrootsNative.wlr_session_lock_manager_v1_create(backend.display).also {
        check(!it.isNullAddress()) { "wlr_session_lock_manager_v1_create() failed" }
    }

    private val observation = NativeState(
        ExternalSessionLockState(),
        backend::assertThread,
        backend::requestStop,
    )
    val state: StateFlow<ExternalSessionLockState> get() = observation.flow
    fun observeState(listener: (ExternalSessionLockState) -> Unit): AutoCloseable = observation.observe(listener)

    private var newLockListener: SignalListener? = null
    private var activeLock: ActiveLock? = null
    private var closed = false

    init {
        val events = wlr_session_lock_manager_v1.events(managerPtr)
        newLockListener = SignalListener.attach(
            wlr_session_lock_manager_v1.events.new_lock(events),
            backend::requestStop,
            backend.dispatcher::defer,
        ) { lockPtr ->
            handleNewLock(lockPtr)
        }
    }

    /** Reconfigures all live external lock surfaces after output layout or scale changes. */
    internal fun onOutputsChanged() {
        backend.assertThread()
        val lock = activeLock ?: return
        for (entry in lock.surfaces.values) {
            configureSurface(entry)
        }
    }

    /** Returns the active external lock surface for a given output, if mapped. */
    fun surfaceForOutput(outputId: OutputId): ExternalLockSurface? =
        observation.value.surfaces.firstOrNull { it.outputId == outputId && it.mapped }

    private fun handleNewLock(lockPtr: MemorySegment) {
        if (closed || lockPtr.isNullAddress()) return
        if (activeLock != null) {
            WlrootsNative.wlr_session_lock_v1_destroy(lockPtr)
            return
        }
        val lock = ActiveLock(lockPtr)
        activeLock = lock
        val events = wlr_session_lock_v1.events(lockPtr)
        lock.newSurfaceListener = SignalListener.attach(
            wlr_session_lock_v1.events.new_surface(events),
            backend::requestStop,
            backend.dispatcher::defer,
        ) { lockSurfacePtr ->
            handleNewSurface(lock, lockSurfacePtr)
        }
        lock.unlockListener = SignalListener.attach(
            wlr_session_lock_v1.events.unlock(events),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            lock.unlocked = true
            clearActiveLock(lock, diedWhileLocked = false)
        }
        lock.destroyListener = SignalListener.attach(
            wlr_session_lock_v1.events.destroy(events),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            val diedWhileLocked = lock.lockedSent && !lock.unlocked
            clearActiveLock(lock, diedWhileLocked = diedWhileLocked)
        }
        // Immediately notify locked per ext-session-lock-v1 once the compositor has taken over rendering.
        WlrootsNative.wlr_session_lock_v1_send_locked(lockPtr)
        lock.lockedSent = true
        publish()
    }

    private fun handleNewSurface(lock: ActiveLock, lockSurfacePtr: MemorySegment) {
        if (closed || activeLock !== lock || lockSurfacePtr.isNullAddress()) return
        val outputPtr = wlr_session_lock_surface_v1.output(lockSurfacePtr)
        val surfacePtr = wlr_session_lock_surface_v1.surface(lockSurfacePtr)
        val output = backend.outputs.value.firstOrNull { it.handle.address() == outputPtr.address() } ?: return
        val entry = SurfaceEntry(
            lockSurfacePtr = lockSurfacePtr,
            output = output,
            surfaceId = backend.surfaceId(surfacePtr),
            surfacePtr = surfacePtr,
        )
        val surfaceEvents = wlr_surface.events(surfacePtr)
        entry.commitListener = SignalListener.attach(
            wlr_surface.events.commit(surfaceEvents),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            entry.generation++
            entry.mapped = wlr_surface.mapped(surfacePtr)
            publish()
        }
        entry.mapListener = SignalListener.attach(
            wlr_surface.events.map(surfaceEvents),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            entry.mapped = true
            publish()
        }
        entry.unmapListener = SignalListener.attach(
            wlr_surface.events.unmap(surfaceEvents),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            entry.mapped = false
            publish()
        }
        entry.destroyListener = SignalListener.attach(
            wlr_session_lock_surface_v1.events.destroy(wlr_session_lock_surface_v1.events(lockSurfacePtr)),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            lock.surfaces.remove(lockSurfacePtr.address())
            entry.close()
            publish()
        }
        lock.surfaces[lockSurfacePtr.address()] = entry
        configureSurface(entry)
        publish()
    }

    private fun configureSurface(entry: SurfaceEntry) {
        val bounds = entry.output.state.value.bounds
        val width = bounds.width.coerceAtLeast(1)
        val height = bounds.height.coerceAtLeast(1)
        WlrootsNative.wlr_session_lock_surface_v1_configure(entry.lockSurfacePtr, width, height)
        val scale = entry.output.state.value.scale
        WlrootsNative.wlr_surface_send_enter(entry.surfacePtr, entry.output.handle)
        WlrootsNative.wlr_fractional_scale_v1_notify_scale(entry.surfacePtr, scale.toDouble())
        WlrootsNative.wlr_surface_set_preferred_buffer_scale(
            entry.surfacePtr,
            kotlin.math.ceil(scale.toDouble()).toInt().coerceAtLeast(1),
        )
    }

    private fun clearActiveLock(lock: ActiveLock, diedWhileLocked: Boolean) {
        if (activeLock !== lock) return
        activeLock = null
        lock.close()
        publish()
        if (diedWhileLocked && !closed) {
            onLockClientDiedWhileLocked()
        }
    }

    private fun publish() {
        val lock = activeLock
        val next = if (lock == null) {
            ExternalSessionLockState()
        } else {
            ExternalSessionLockState(
                active = true,
                locked = lock.lockedSent,
                surfaces = lock.surfaces.values.map {
                    ExternalLockSurface(
                        outputId = it.output.id,
                        surfaceId = it.surfaceId,
                        surface = it.surfacePtr,
                        generation = it.generation,
                        mapped = it.mapped,
                    )
                },
            )
        }
        observation.update(next)
        if (!closed) onStateChanged()
    }

    override fun close() {
        if (closed) return
        closed = true
        newLockListener?.close()
        newLockListener = null
        activeLock?.close()
        activeLock = null
        observation.update(ExternalSessionLockState())
        observation.clearObservers()
    }

    private class ActiveLock(val ptr: MemorySegment) {
        var lockedSent = false
        var unlocked = false
        var newSurfaceListener: SignalListener? = null
        var unlockListener: SignalListener? = null
        var destroyListener: SignalListener? = null
        val surfaces = LinkedHashMap<Long, SurfaceEntry>()

        fun close() {
            newSurfaceListener?.close(); newSurfaceListener = null
            unlockListener?.close(); unlockListener = null
            destroyListener?.close(); destroyListener = null
            surfaces.values.forEach { it.close() }
            surfaces.clear()
        }
    }

    private class SurfaceEntry(
        val lockSurfacePtr: MemorySegment,
        val output: WlrootsOutput,
        val surfaceId: SurfaceId,
        val surfacePtr: MemorySegment,
    ) {
        var generation = 0L
        var mapped = false
        var commitListener: SignalListener? = null
        var mapListener: SignalListener? = null
        var unmapListener: SignalListener? = null
        var destroyListener: SignalListener? = null

        fun close() {
            commitListener?.close(); commitListener = null
            mapListener?.close(); mapListener = null
            unmapListener?.close(); unmapListener = null
            destroyListener?.close(); destroyListener = null
        }
    }
}

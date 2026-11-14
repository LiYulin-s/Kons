package uk.yurin.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.wlr_box
import uk.yurin.wlroots.ffm.generated.wlr_output
import uk.yurin.wlroots.ffm.generated.wlr_output_event_request_state
import uk.yurin.wlroots.ffm.generated.wlr_output_event_commit
import uk.yurin.wlroots.ffm.generated.wlr_output_layout
import uk.yurin.wlroots.ffm.generated.wlr_output_state

/**
 * A live wlroots output together with the listeners that keep its public,
 * host-friendly description current.
 *
 * This class deliberately owns no renderer/GPU state. [WlrootsBackend] creates
 * one instance per backend output; a rendering host owns the swapchain and
 * cached GPU surfaces separately. Native operations may only run on the
 * compositor thread; [state] carries copied values that may be read from any
 * thread.
 *
 * [state] is the single store for the output description: layout rectangle,
 * physical parameters, enabled flag and liveness. Native configuration is
 * re-read only when the output commits metadata or the layout changes.
 */
public class WlrootsOutput(
    val id: OutputId,
    val handle: MemorySegment,
    private val outputLayout: MemorySegment,
    private val assertOwner: () -> Unit,
    private val deferClose: (Runnable) -> Unit,
    private val onBoundsChanged: (WlrootsOutput) -> Unit,
    private val onFrame: (WlrootsOutput) -> Unit,
    private val onDestroyed: (WlrootsOutput) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    val name: String = wlr_output.name(handle).cStringOrNull() ?: "output-$id"

    private val observation = NativeState(
        OutputState(
            id = id,
            name = name,
            bounds = NativeRect.Empty,
            pixelWidth = wlr_output.width(handle),
            pixelHeight = wlr_output.height(handle),
            scale = wlr_output.scale(handle),
            transform = wlr_output.transform(handle),
            enabled = wlr_output.enabled(handle),
            isAlive = true,
        ),
        assertOwner,
        onError,
    )

    /** Immutable snapshots may be read/collected off-thread; native operations may not. */
    val state: StateFlow<OutputState> get() = observation.flow

    /** Delegates to [state]; the snapshot is the only liveness source. */
    val isAlive: Boolean get() = observation.value.isAlive

    fun observeState(listener: (OutputState) -> Unit): AutoCloseable = observation.observe(listener)

    private val scratchArena = Arena.ofShared()
    private val box = scratchArena.allocate(wlr_box.layout())
    private val commitState = scratchArena.allocate(wlr_output_state.layout())

    private var frameListener: SignalListener? = null
    private var damageListener: SignalListener? = null
    private var needsFrameListener: SignalListener? = null
    private var requestStateListener: SignalListener? = null
    private var commitListener: SignalListener? = null
    private var destroyListener: SignalListener? = null
    private var layoutListener: SignalListener? = null

    private var initialized: Boolean = false
    private var disposed: Boolean = false
    private var layoutAdded: Boolean = false
    private var softwareCursorLocks = 0

    /**
     * Keeps native software cursors available for embedded capture. Nested consumers share one
     * native lock; every lease is harmless after output destruction and never dereferences it late.
     */
    fun lockSoftwareCursors(): AutoCloseable {
        assertOwner()
        check(!disposed && isAlive) { "Cannot lock cursors on a destroyed output" }
        if (softwareCursorLocks == 0) WlrootsNative.wlr_output_lock_software_cursors(handle, true)
        softwareCursorLocks++
        var released = false
        return AutoCloseable {
            assertOwner()
            if (!released) {
                released = true
                if (!disposed) {
                    check(softwareCursorLocks > 0)
                    softwareCursorLocks--
                    if (softwareCursorLocks == 0) WlrootsNative.wlr_output_lock_software_cursors(handle, false)
                }
            }
        }
    }

    /**
     * Names the output, attaches listeners, initializes rendering and commits
     * an enabled state with the preferred mode. Must be called before the
     * output is exposed to callers.
     */
    fun initialize(allocator: MemorySegment, renderer: MemorySegment) {
        assertOwner()
        check(!disposed) { "Cannot initialize a disposed WlrootsOutput (id=$id)" }
        check(!initialized) { "WlrootsOutput (id=$id) is already initialized" }

        if (!WlrootsNative.wlr_output_init_render(handle, allocator, renderer)) {
            throw IllegalStateException(
                "wlr_output_init_render() failed for output '$name' (id=$id)",
            )
        }

        attachListeners()

        var stateInitialized = false
        try {
            WlrootsNative.wlr_output_state_init(commitState)
            stateInitialized = true
            WlrootsNative.wlr_output_state_set_enabled(commitState, true)
            val preferredMode = WlrootsNative.wlr_output_preferred_mode(handle)
            if (!preferredMode.isNullAddress()) {
                WlrootsNative.wlr_output_state_set_mode(commitState, preferredMode)
            }
            if (!WlrootsNative.wlr_output_commit_state(handle, commitState)) {
                throw IllegalStateException(
                    "Initial wlr_output_commit_state() failed for output '$name' (id=$id)",
                )
            }
        } finally {
            if (stateInitialized) {
                WlrootsNative.wlr_output_state_finish(commitState)
            }
        }

        if (!wlr_output.enabled(handle)) {
            throw IllegalStateException(
                "Output '$name' (id=$id) is still disabled after its initial commit",
            )
        }

        refreshBounds()

        val layoutOutput = WlrootsNative.wlr_output_layout_add_auto(outputLayout, handle)
        if (layoutOutput.isNullAddress()) {
            throw IllegalStateException(
                "wlr_output_layout_add_auto() failed for output '$name' (id=$id)",
            )
        }
        layoutAdded = true
        refreshBounds()
        initialized = true
        // Make sure the renderer receives a first frame event even if this
        // backend does not drive one on its own after the initial commit.
        scheduleFrame()
    }

    /**
     * Schedules a `frame` event on the output. It is a no-op while another
     * frame is already pending, and after the output has been destroyed.
     */
    fun scheduleFrame() {
        assertOwner()
        if (!isAlive || disposed) return
        WlrootsNative.wlr_output_schedule_frame(handle)
    }

    /**
     * Re-reads the global layout rectangle and the current output parameters,
     * then publishes one snapshot. Called by the layout signal and by
     * requested output-state commits.
     */
    internal fun refreshBounds() {
        if (!isAlive || disposed) return
        WlrootsNative.wlr_output_layout_get_box(outputLayout, handle, box)

        val previous = observation.value
        val left = wlr_box.x(box)
        val top = wlr_box.y(box)
        val next = OutputState(
            id = id,
            name = name,
            bounds = NativeRect(
                left = left,
                top = top,
                right = left + wlr_box.width(box),
                bottom = top + wlr_box.height(box),
            ),
            pixelWidth = wlr_output.width(handle),
            pixelHeight = wlr_output.height(handle),
            scale = wlr_output.scale(handle),
            transform = wlr_output.transform(handle),
            enabled = wlr_output.enabled(handle),
            isAlive = true,
        )
        observation.update(next)
        if (previous.bounds != next.bounds) onBoundsChanged(this)
    }

    /**
     * Releases listeners and native scratch memory. This is used both for a
     * failed setup and for server shutdown. It does not destroy the wlr_output
     * itself: outputs are owned by the wlroots backend.
     */
    internal fun dispose() {
        disposeInternal(removeFromLayout = true)
    }

    private fun disposeInternal(removeFromLayout: Boolean) {
        if (disposed) return
        // disposeInternal also runs inside the native destroy signal, while the handle is valid.
        // Later consumer closes only clear their lease bookkeeping.
        if (softwareCursorLocks != 0) {
            WlrootsNative.wlr_output_lock_software_cursors(handle, false)
            softwareCursorLocks = 0
        }
        disposed = true
        closeListeners()
        observation.update(observation.value.copy(enabled = false, isAlive = false))
        observation.clearObservers()

        if (removeFromLayout && layoutAdded) {
            layoutAdded = false
            // The output is still alive here (failed setup or server close),
            // so it is safe to remove it from the layout before the backend
            // tears outputs down.
            WlrootsNative.wlr_output_layout_remove(outputLayout, handle)
        }

        scratchArena.close()
    }

    private fun attachListeners() {
        val events = wlr_output.events(handle)
        try {
            frameListener = SignalListener.attach(
                wlr_output.events.frame(events),
                onError = onError,
                deferClose = deferClose,
            ) {
                if (isAlive) onFrame(this)
            }
            damageListener = SignalListener.attach(
                wlr_output.events.damage(events),
                onError = onError,
                deferClose = deferClose,
            ) {
                if (isAlive) scheduleFrame()
            }
            needsFrameListener = SignalListener.attach(
                wlr_output.events.needs_frame(events),
                onError = onError,
                deferClose = deferClose,
            ) {
                if (isAlive) scheduleFrame()
            }
            requestStateListener = SignalListener.attach(
                wlr_output.events.request_state(events),
                onError = onError,
                deferClose = deferClose,
                onEvent = ::handleRequestState,
            )
            commitListener = SignalListener.attach(
                wlr_output.events.commit(events), onError, deferClose,
            ) { event ->
                val committed = wlr_output_state.committed(wlr_output_event_commit.state(event))
                val metadata = WlrootsNative.WLR_OUTPUT_STATE_MODE() or
                    WlrootsNative.WLR_OUTPUT_STATE_ENABLED() or
                    WlrootsNative.WLR_OUTPUT_STATE_SCALE() or
                    WlrootsNative.WLR_OUTPUT_STATE_TRANSFORM()
                if ((committed and metadata) != 0) refreshBounds()
            }
            destroyListener = SignalListener.attach(
                wlr_output.events.destroy(events),
                onError = onError,
                deferClose = deferClose,
                onEvent = { handleDestroyed() },
            )
            layoutListener = SignalListener.attach(
                wlr_output_layout.events.change(wlr_output_layout.events(outputLayout)),
                onError = onError,
                deferClose = deferClose,
            ) {
                if (isAlive) refreshBounds()
            }
        } catch (error: Throwable) {
            closeListeners()
            throw error
        }
    }

    private fun handleRequestState(data: MemorySegment) {
        if (!isAlive || disposed) return
        val requested = wlr_output_event_request_state.state(data)
        if (requested.isNullAddress()) {
            onError(IllegalStateException("request_state event for output '$name' has no state"))
            return
        }
        if (!WlrootsNative.wlr_output_commit_state(handle, requested)) {
            onError(
                IllegalStateException(
                    "wlr_output_commit_state() rejected the requested state for output '$name' (id=$id)",
                ),
            )
            return
        }
        refreshBounds()
        scheduleFrame()
    }

    private fun handleDestroyed() {
        if (disposed) return
        // The wlr_output is being torn down by wlroots. Its layout entry is
        // removed by the output-layout addon after this signal; do not call
        // wlr_output_layout_remove with a dying output here.
        disposeInternal(removeFromLayout = false)
        onDestroyed(this)
    }

    private fun closeListeners() {
        frameListener?.close()
        frameListener = null
        damageListener?.close()
        damageListener = null
        needsFrameListener?.close()
        needsFrameListener = null
        requestStateListener?.close()
        requestStateListener = null
        commitListener?.close()
        commitListener = null
        destroyListener?.close()
        destroyListener = null
        layoutListener?.close()
        layoutListener = null
    }

    override fun toString(): String = "WlrootsOutput(id=$id, state=${observation.value})"
}

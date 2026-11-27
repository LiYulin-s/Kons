package uk.yurin.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.wl_list
import uk.yurin.wlroots.ffm.generated.wlr_box
import uk.yurin.wlroots.ffm.generated.wlr_output
import uk.yurin.wlroots.ffm.generated.wlr_output_event_commit
import uk.yurin.wlroots.ffm.generated.wlr_output_event_request_state
import uk.yurin.wlroots.ffm.generated.wlr_output_layout
import uk.yurin.wlroots.ffm.generated.wlr_output_mode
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
        readOutputState(bounds = NativeRect.Empty, isAlive = true),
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
        scheduleFrame()
    }

    /**
     * Tests and commits an output configuration (mode, HiDPI scale, transform, enabled, layout position)
     * on the compositor owner thread.
     */
    fun applyConfig(request: OutputConfigRequest): Result<Unit> {
        assertOwner()
        if (!isAlive || disposed) {
            return Result.failure(IllegalStateException("Output '$name' is no longer alive"))
        }

        var stateInitialized = false
        try {
            WlrootsNative.wlr_output_state_init(commitState)
            stateInitialized = true

            val targetEnabled = request.enabled ?: wlr_output.enabled(handle)
            WlrootsNative.wlr_output_state_set_enabled(commitState, targetEnabled)

            if (targetEnabled) {
                if (request.modeWidth != null && request.modeHeight != null) {
                    val matchedMode = findNativeMode(request.modeWidth, request.modeHeight, request.modeRefreshMHz)
                    if (!matchedMode.isNullAddress()) {
                        WlrootsNative.wlr_output_state_set_mode(commitState, matchedMode)
                    } else {
                        WlrootsNative.wlr_output_state_set_custom_mode(
                            commitState,
                            request.modeWidth,
                            request.modeHeight,
                            request.modeRefreshMHz ?: 0,
                        )
                    }
                }
                if (request.scale != null) {
                    val snapped = snapFractionalScale(request.scale)
                    WlrootsNative.wlr_output_state_set_scale(commitState, snapped)
                }
                if (request.transform != null) {
                    WlrootsNative.wlr_output_state_set_transform(commitState, request.transform)
                }
            }

            if (!WlrootsNative.wlr_output_test_state(handle, commitState)) {
                return Result.failure(IllegalStateException("Display '$name' rejected the requested configuration"))
            }
            if (!WlrootsNative.wlr_output_commit_state(handle, commitState)) {
                return Result.failure(IllegalStateException("Failed to commit configuration for display '$name'"))
            }
        } catch (error: Throwable) {
            return Result.failure(error)
        } finally {
            if (stateInitialized) {
                WlrootsNative.wlr_output_state_finish(commitState)
            }
        }

        val effectiveEnabled = wlr_output.enabled(handle)
        if (!effectiveEnabled && layoutAdded) {
            WlrootsNative.wlr_output_layout_remove(outputLayout, handle)
            layoutAdded = false
        } else if (effectiveEnabled) {
            if (request.layoutX != null && request.layoutY != null) {
                WlrootsNative.wlr_output_layout_add(outputLayout, handle, request.layoutX, request.layoutY)
                layoutAdded = true
            } else if (!layoutAdded) {
                WlrootsNative.wlr_output_layout_add_auto(outputLayout, handle)
                layoutAdded = true
            }
        }

        refreshBounds()
        if (effectiveEnabled) scheduleFrame()
        return Result.success(Unit)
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
        val bounds = NativeRect(
            left = left,
            top = top,
            right = left + wlr_box.width(box),
            bottom = top + wlr_box.height(box),
        )
        val next = readOutputState(bounds = bounds, isAlive = true)
        observation.update(next)
        if (previous.bounds != next.bounds ||
            previous.scale != next.scale ||
            previous.transform != next.transform ||
            previous.pixelWidth != next.pixelWidth ||
            previous.pixelHeight != next.pixelHeight ||
            previous.enabled != next.enabled
        ) {
            onBoundsChanged(this)
        }
    }

    private fun readOutputState(bounds: NativeRect, isAlive: Boolean): OutputState = OutputState(
        id = id,
        name = name,
        bounds = bounds,
        pixelWidth = wlr_output.width(handle),
        pixelHeight = wlr_output.height(handle),
        scale = wlr_output.scale(handle),
        transform = wlr_output.transform(handle),
        enabled = wlr_output.enabled(handle),
        isAlive = isAlive,
        description = wlr_output.description(handle).cStringOrNull()?.takeIf { it.isNotBlank() } ?: name,
        make = wlr_output.make(handle).cStringOrNull().orEmpty(),
        model = wlr_output.model(handle).cStringOrNull().orEmpty(),
        serial = wlr_output.serial(handle).cStringOrNull().orEmpty(),
        physicalWidthMm = wlr_output.phys_width(handle),
        physicalHeightMm = wlr_output.phys_height(handle),
        refreshMHz = wlr_output.refresh(handle),
        modes = readNativeModes(),
    )

    private fun readNativeModes(): List<OutputMode> {
        val head = wlr_output.modes(handle)
        val headAddress = head.address()
        var link = wl_list.next(head)
        if (link.isNullAddress() || link.address() == headAddress) return emptyList()
        val linkOffset = wlr_output_mode.`link$offset`()
        val modeSize = wlr_output_mode.layout().byteSize()
        val result = ArrayList<OutputMode>()
        var guard = 0
        while (!link.isNullAddress() && link.address() != headAddress && guard++ < 512) {
            val modeSeg = MemorySegment.ofAddress(link.address() - linkOffset).reinterpret(modeSize)
            result.add(
                OutputMode(
                    width = wlr_output_mode.width(modeSeg),
                    height = wlr_output_mode.height(modeSeg),
                    refreshMHz = wlr_output_mode.refresh(modeSeg),
                    preferred = wlr_output_mode.preferred(modeSeg),
                ),
            )
            link = wl_list.next(link.reinterpret(wl_list.layout().byteSize()))
        }
        return result
    }

    private fun findNativeMode(width: Int, height: Int, refreshMHz: Int?): MemorySegment {
        val head = wlr_output.modes(handle)
        val headAddress = head.address()
        var link = wl_list.next(head)
        if (link.isNullAddress() || link.address() == headAddress) return MemorySegment.NULL
        val linkOffset = wlr_output_mode.`link$offset`()
        val modeSize = wlr_output_mode.layout().byteSize()
        var bestFallback: MemorySegment = MemorySegment.NULL
        var bestRefresh = -1
        var guard = 0
        while (!link.isNullAddress() && link.address() != headAddress && guard++ < 512) {
            val modeSeg = MemorySegment.ofAddress(link.address() - linkOffset).reinterpret(modeSize)
            val w = wlr_output_mode.width(modeSeg)
            val h = wlr_output_mode.height(modeSeg)
            val r = wlr_output_mode.refresh(modeSeg)
            if (w == width && h == height) {
                if (refreshMHz != null && r == refreshMHz) return modeSeg
                if (r > bestRefresh) {
                    bestRefresh = r
                    bestFallback = modeSeg
                }
            }
            link = wl_list.next(link.reinterpret(wl_list.layout().byteSize()))
        }
        return bestFallback
    }

    internal fun dispose() {
        disposeInternal(removeFromLayout = true)
    }

    private fun disposeInternal(removeFromLayout: Boolean) {
        if (disposed) return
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

    public companion object {
        /** Snaps a scale factor to `wp_fractional_scale_v1` 1/120 steps within `[0.5, 4.0]`. */
        public fun snapFractionalScale(scale: Float): Float {
            val clamped = scale.coerceIn(0.5f, 4.0f)
            return (clamped * 120f).roundToInt() / 120f
        }
    }
}

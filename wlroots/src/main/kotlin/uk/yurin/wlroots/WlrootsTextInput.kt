// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.wl_protocol_logger_func_t
import uk.yurin.wlroots.ffm.generated.wl_protocol_logger_message
import uk.yurin.wlroots.ffm.generated.wlr_box
import uk.yurin.wlroots.ffm.generated.wlr_seat
import uk.yurin.wlroots.ffm.generated.wlr_surface
import uk.yurin.wlroots.ffm.generated.wlr_text_input_manager_v3
import uk.yurin.wlroots.ffm.generated.wlr_text_input_v3
import uk.yurin.wlroots.ffm.generated.wlr_text_input_v3_state

/** A copied surrounding-text snapshot. Cursor and anchor are UTF-8 byte offsets. */
data class WlrootsTextInputSurrounding(
    val text: String,
    val cursorBytes: UInt,
    val anchorBytes: UInt,
)

/** Native text-input-v3 content hint/purpose values, without compositor policy. */
data class WlrootsTextInputContentType(
    val hints: UInt,
    val purpose: UInt,
)

/**
 * Only wlroots' committed `current`, `current_enabled`, and `active_features`.
 * A null optional feature means unsupported, not an empty value: supported
 * surrounding text with a native NULL string is represented by an empty string.
 * [cursorRectangle] is in the focused surface's logical coordinates.
 * [currentSerial] is diagnostic state; [WlrootsTextInput.sendDone] always lets
 * wlroots select the actual client commit serial.
 */
data class WlrootsTextInputState(
    val currentEnabled: Boolean,
    val activeFeatures: UInt,
    val features: UInt,
    val currentSerial: UInt,
    val surrounding: WlrootsTextInputSurrounding?,
    val textChangeCause: UInt,
    val contentType: WlrootsTextInputContentType?,
    val cursorRectangle: NativeRect?,
)

/** Every event is delivered synchronously on the backend owner thread. */
sealed interface WlrootsTextInputEvent {
    val textInput: WlrootsTextInput

    data class Created(override val textInput: WlrootsTextInput) : WlrootsTextInputEvent

    /**
     * A committed enable. [repeated] distinguishes enable/commit on an already
     * enabled object, which wlroots otherwise reports only as a commit signal.
     */
    data class Enabled(
        override val textInput: WlrootsTextInput,
        val repeated: Boolean = false,
    ) : WlrootsTextInputEvent

    data class Committed(override val textInput: WlrootsTextInput) : WlrootsTextInputEvent
    data class Disabled(override val textInput: WlrootsTextInput) : WlrootsTextInputEvent
    data class Destroyed(override val textInput: WlrootsTextInput) : WlrootsTextInputEvent
}

/**
 * Backend-owned text-input-v3 global. The display owns the native manager;
 * there is deliberately no invented native manager/object destroy operation.
 *
 * Focus/client matching, conflicting enable requests on one seat, and target
 * lifetime policy belong to the compositor using [observe]. This adapter never
 * enters a surface or chooses an active text input on its own.
 *
 * Native enable/disable signals already contain committed state and are each
 * published as Enabled/Disabled followed by Committed. Ordinary native commit
 * signals publish Committed. A protocol logger observes only incoming enable
 * and disable opcodes for known text-input resources, never their arguments.
 * It records request identity until wlroots commits it, so repeated enable is
 * published as Enabled(repeated = true), then Committed, without reading or
 * applying any native pending state.
 */
class WlrootsTextInputManager internal constructor(
    private val backend: WlrootsBackend,
) {
    private class Entry(
        val nativeAddress: Long,
        val resourceAddress: Long,
        val textInput: WlrootsTextInput,
    ) {
        val listeners = ArrayList<SignalListener>(4)
        var pendingEnable: Boolean? = null
    }

    private class Observer(val listener: (WlrootsTextInputEvent) -> Unit) {
        var active = true
    }

    private enum class CommitSignal { Enable, Commit, Disable }

    private val entries = LinkedHashMap<Long, Entry>()
    private val resources = HashMap<Long, Entry>()
    private val observers = ArrayList<Observer>()
    private var publishing = 0
    private var nextId = 1L
    private var closed = false
    private var manager = MemorySegment.NULL
    private var newTextInputListener: SignalListener? = null
    private var managerDestroyListener: SignalListener? = null
    private var seatDestroyListener: SignalListener? = null
    private var loggerArena: Arena? = Arena.ofShared()
    private var protocolLogger = MemorySegment.NULL
    private var loggerCallbackDepth = 0

    init {
        backend.assertThread()
        try {
            manager = WlrootsNative.wlr_text_input_manager_v3_create(backend.display).also {
                check(!it.isNullAddress()) { "wlr_text_input_manager_v3_create() failed" }
            }
            val events = wlr_text_input_manager_v3.events(manager)
            managerDestroyListener = attach(wlr_text_input_manager_v3.events.destroy(events)) { dispose() }
            newTextInputListener = attach(wlr_text_input_manager_v3.events.new_text_input(events)) {
                createTextInput(it)
            }
            val seat = backend.seat.handle
            seatDestroyListener = attach(wlr_seat.events.destroy(wlr_seat.events(seat))) { dispose() }

            val loggerFunction = object : wl_protocol_logger_func_t.Function {
                override fun apply(userData: MemorySegment, direction: Int, message: MemorySegment) {
                    onProtocolMessage(direction, message)
                }
            }
            val loggerStub = wl_protocol_logger_func_t.allocate(loggerFunction, checkNotNull(loggerArena))
            protocolLogger = WlrootsNative.wl_display_add_protocol_logger(
                backend.display,
                loggerStub,
                MemorySegment.NULL,
            ).also {
                check(!it.isNullAddress()) { "wl_display_add_protocol_logger() failed for text input" }
            }
        } catch (failure: Throwable) {
            try {
                dispose()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    /**
     * Registers on the owner thread and atomically replays each live object's
     * Created, Enabled(repeated = false) if currently enabled, and Committed
     * events, in creation order. Replayed state is committed state, never pending.
     * The returned subscription must also be closed on the owner thread.
     *
     * An exception during replay removes this subscription and is rethrown to
     * its caller. Exceptions from later native events are isolated and request
     * an orderly backend stop, just like the other native protocol adapters.
     */
    fun observe(listener: (WlrootsTextInputEvent) -> Unit): AutoCloseable {
        backend.assertThread()
        check(!closed) { "Text input manager is closed" }
        val observer = Observer(listener)
        observers.add(observer)
        publishing++
        try {
            // A replay callback can synchronously destroy clients or subscribe
            // again. Snapshot membership, not native pointers or pending state.
            for (entry in entries.values.toList()) {
                if (!observer.active || closed) break
                if (!contains(entry)) continue
                listener(WlrootsTextInputEvent.Created(entry.textInput))
                if (!observer.active || !contains(entry)) continue
                if (entry.textInput.state.currentEnabled) {
                    listener(WlrootsTextInputEvent.Enabled(entry.textInput))
                }
                if (observer.active && contains(entry)) {
                    listener(WlrootsTextInputEvent.Committed(entry.textInput))
                }
            }
        } catch (failure: Throwable) {
            observer.active = false
            throw failure
        } finally {
            publishing--
            compactObservers()
        }
        return AutoCloseable {
            backend.assertThread()
            observer.active = false
            compactObservers()
        }
    }

    private fun createTextInput(pointer: MemorySegment) {
        if (closed || pointer.isNullAddress()) return
        val textInput = pointer.reinterpret(wlr_text_input_v3.sizeof())
        val address = textInput.address()
        check(!entries.containsKey(address)) { "A live text input address was reused" }
        check(nextId > 0L) { "Text input identities are exhausted" }
        val resourceAddress = wlr_text_input_v3.resource(textInput).address()
        check(!resources.containsKey(resourceAddress)) { "A live text input resource was reused" }
        val entry = Entry(address, resourceAddress, WlrootsTextInput(backend, nextId++, textInput))
        entries[address] = entry
        resources[resourceAddress] = entry
        try {
            val events = wlr_text_input_v3.events(textInput)
            entry.listeners.add(attach(wlr_text_input_v3.events.enable(events)) {
                committed(entry, CommitSignal.Enable)
            })
            entry.listeners.add(attach(wlr_text_input_v3.events.commit(events)) {
                committed(entry, CommitSignal.Commit)
            })
            entry.listeners.add(attach(wlr_text_input_v3.events.disable(events)) {
                committed(entry, CommitSignal.Disable)
            })
            entry.listeners.add(attach(wlr_text_input_v3.events.destroy(events)) { destroyed(entry) })
            publish(WlrootsTextInputEvent.Created(entry.textInput))
        } catch (failure: Throwable) {
            remove(entry, notify = false)
            throw failure
        }
    }

    private fun committed(entry: Entry, signal: CommitSignal) {
        if (closed || !contains(entry)) return
        val enableRequested = entry.pendingEnable == true
        entry.pendingEnable = null
        val wasEnabled = entry.textInput.state.currentEnabled
        entry.textInput.refreshCommittedState()
        when {
            signal == CommitSignal.Enable -> publish(WlrootsTextInputEvent.Enabled(entry.textInput))
            signal == CommitSignal.Disable -> publish(WlrootsTextInputEvent.Disabled(entry.textInput))
            enableRequested && entry.textInput.state.currentEnabled -> publish(
                WlrootsTextInputEvent.Enabled(entry.textInput, repeated = wasEnabled),
            )
        }
        // An Enabled/Disabled observer may have destroyed this object or closed
        // the backend. Never publish a later commit for an invalid wrapper.
        if (!closed && contains(entry)) publish(WlrootsTextInputEvent.Committed(entry.textInput))
    }

    private fun destroyed(entry: Entry) {
        remove(entry, notify = true)
    }

    private fun remove(entry: Entry, notify: Boolean) {
        if (!contains(entry)) return
        entries.remove(entry.nativeAddress)
        resources.remove(entry.resourceAddress)
        entry.textInput.dispose()
        // wlroots requires all four signal lists to be empty before the native
        // destroy callback returns. SignalListener detaches immediately and
        // defers an executing upcall's arena release until its stack unwinds.
        for (listener in entry.listeners) listener.close()
        entry.listeners.clear()
        if (notify) publish(WlrootsTextInputEvent.Destroyed(entry.textInput))
    }

    private fun contains(entry: Entry): Boolean = entries[entry.nativeAddress] === entry

    private fun onProtocolMessage(direction: Int, pointer: MemorySegment) {
        loggerCallbackDepth++
        try {
            backend.assertThread()
            if (closed || direction != WlrootsNative.WL_PROTOCOL_LOGGER_REQUEST() || pointer.isNullAddress()) return
            val message = pointer.reinterpret(wl_protocol_logger_message.sizeof())
            val resource = wl_protocol_logger_message.resource(message)
            val entry = resources[resource.address()] ?: return
            // zwp_text_input_v3 request opcodes: destroy=0, enable=1, disable=2.
            // Only identity is observed: never inspect message.arguments, text,
            // cursor, content hints, or any other uncommitted client values.
            when (wl_protocol_logger_message.message_opcode(message)) {
                TEXT_INPUT_ENABLE_OPCODE -> entry.pendingEnable = true
                TEXT_INPUT_DISABLE_OPCODE -> entry.pendingEnable = false
            }
        } catch (failure: Throwable) {
            reportFailure(failure)
        } finally {
            loggerCallbackDepth--
        }
    }

    private fun publish(event: WlrootsTextInputEvent) {
        publishing++
        try {
            val end = observers.size
            var index = 0
            while (index < end) {
                val observer = observers[index++]
                if (!observer.active) continue
                try {
                    observer.listener(event)
                } catch (failure: Throwable) {
                    reportFailure(failure)
                }
            }
        } finally {
            publishing--
            compactObservers()
        }
    }

    private fun reportFailure(failure: Throwable) {
        try {
            backend.requestStop(failure)
        } catch (handlerFailure: Throwable) {
            // A protocol logger is an FFM upcall too. No exception, including
            // one from the shutdown/error handler, may escape into libwayland.
            System.err.println("Text input callback error handler failed")
            handlerFailure.printStackTrace(System.err)
        }
    }

    private fun compactObservers() {
        if (publishing == 0) observers.removeAll { !it.active }
    }

    private fun attach(signal: MemorySegment, handler: (MemorySegment) -> Unit): SignalListener =
        SignalListener.attach(
            signal,
            onError = ::reportFailure,
            deferClose = backend.dispatcher::defer,
            onEvent = handler,
        )

    /** Detaches Kotlin state before the backend destroys its seat and display. */
    internal fun dispose() {
        backend.assertThread()
        if (closed) return
        closed = true
        newTextInputListener?.close()
        newTextInputListener = null
        managerDestroyListener?.close()
        managerDestroyListener = null
        seatDestroyListener?.close()
        seatDestroyListener = null
        closeProtocolLogger()
        while (entries.isNotEmpty()) {
            remove(entries.values.first(), notify = true)
        }
        for (observer in observers) observer.active = false
        compactObservers()
        manager = MemorySegment.NULL
    }

    private fun closeProtocolLogger() {
        val logger = protocolLogger
        val arena = loggerArena ?: return
        protocolLogger = MemorySegment.NULL
        loggerArena = null
        val release = Runnable {
            try {
                if (!logger.isNullAddress()) WlrootsNative.wl_protocol_logger_destroy(logger)
            } finally {
                arena.close()
            }
        }
        if (loggerCallbackDepth == 0) release.run() else backend.dispatcher.defer(release)
    }

    private companion object {
        const val TEXT_INPUT_ENABLE_OPCODE = 1
        const val TEXT_INPUT_DISABLE_OPCODE = 2
    }
}

/**
 * Owner-thread view of one native text-input-v3 resource. [id] is monotonically
 * assigned by its backend-owned manager, never a reusable native address.
 * A Destroyed event invalidates all native commands and pointer getters; the
 * final copied [state] remains readable on the owner thread for teardown.
 *
 * Returned native pointers are borrowed only for synchronous owner-thread use.
 * Client/surface focus policy stays with the caller, while sendEnter checks the
 * native seat/client preconditions before invoking an assert-bearing C API.
 */
class WlrootsTextInput internal constructor(
    private val backend: WlrootsBackend,
    val id: Long,
    private val textInput: MemorySegment,
) {
    private var alive = true
    private var stateValue = readCommittedState()

    val isAlive: Boolean
        get() {
            backend.assertThread()
            return alive
        }

    val state: WlrootsTextInputState
        get() {
            backend.assertThread()
            return stateValue
        }

    /** The native seat, or null after wlroots has cleared its seat association. */
    val seat: MemorySegment?
        get() {
            checkOpen()
            return wlr_text_input_v3.seat(textInput).takeUnless { it.isNullAddress() }
        }

    /** The wl_client owning this resource; comparable to wl_resource_get_client(surface.resource). */
    val client: MemorySegment
        get() {
            checkOpen()
            return WlrootsNative.wl_resource_get_client(wlr_text_input_v3.resource(textInput))
        }

    /** The surface most recently entered, cleared by leave or native surface destruction. */
    val surface: MemorySegment?
        get() {
            checkOpen()
            return wlr_text_input_v3.focused_surface(textInput).takeUnless { it.isNullAddress() }
        }

    val surfaceId: SurfaceId?
        get() {
            val focused = surface ?: return null
            return backend.surfaceId(focused)
        }

    /** Enters an unentered object; the caller must leave its previous surface first. */
    fun sendEnter(surface: MemorySegment) {
        checkOpen()
        require(!surface.isNullAddress()) { "Text input enter requires a live surface" }
        check(seat?.address() == backend.seat.handle.address()) { "Text input belongs to a different or destroyed seat" }
        check(this.surface == null) { "Text input must leave its previous surface before enter" }
        val surfaceClient = WlrootsNative.wl_resource_get_client(wlr_surface.resource(surface))
        require(surfaceClient.address() == client.address()) { "Text input and entered surface must share a client" }
        WlrootsNative.wlr_text_input_v3_send_enter(textInput, surface)
    }

    /** Idempotently leaves the entered surface; native send_leave requires a non-null focus. */
    fun sendLeave() {
        checkOpen()
        if (surface != null) WlrootsNative.wlr_text_input_v3_send_leave(textInput)
    }

    /** Preedit cursor positions are UTF-8 bytes; -1 is the protocol's hidden cursor value. */
    fun sendPreeditString(text: String, cursorBeginBytes: Int, cursorEndBytes: Int) {
        checkEntered()
        require('\u0000' !in text) { "Preedit text cannot contain NUL" }
        Arena.ofConfined().use { arena ->
            WlrootsNative.wlr_text_input_v3_send_preedit_string(
                textInput,
                arena.allocateCString(text),
                cursorBeginBytes,
                cursorEndBytes,
            )
        }
    }

    fun sendCommitString(text: String) {
        checkEntered()
        require('\u0000' !in text) { "Committed text cannot contain NUL" }
        Arena.ofConfined().use { arena ->
            WlrootsNative.wlr_text_input_v3_send_commit_string(textInput, arena.allocateCString(text))
        }
    }

    /** Both deletion lengths are UTF-8 bytes, not Unicode scalar counts or UTF-16 units. */
    fun sendDeleteSurroundingText(beforeBytes: UInt, afterBytes: UInt) {
        checkEntered()
        WlrootsNative.wlr_text_input_v3_send_delete_surrounding_text(textInput, beforeBytes.toInt(), afterBytes.toInt())
    }

    /** Finishes the transaction using wlroots' client commit serial, never an engine request id. */
    fun sendDone() {
        checkEntered()
        WlrootsNative.wlr_text_input_v3_send_done(textInput)
    }

    internal fun refreshCommittedState() {
        checkOpen()
        stateValue = readCommittedState()
    }

    internal fun dispose() {
        backend.assertThread()
        alive = false
    }

    private fun checkOpen() {
        backend.assertThread()
        check(alive) { "Text input $id is destroyed" }
    }

    private fun checkEntered() {
        checkOpen()
        check(surface != null) { "Text input $id has no entered surface" }
    }

    private fun readCommittedState(): WlrootsTextInputState {
        backend.assertThread()
        val current = wlr_text_input_v3.current(textInput)
        val activeFeatures = wlr_text_input_v3.active_features(textInput)
        val surrounding = if (activeFeatures and WlrootsNative.WLR_TEXT_INPUT_V3_FEATURE_SURROUNDING_TEXT() != 0) {
            val native = wlr_text_input_v3_state.surrounding(current)
            WlrootsTextInputSurrounding(
                text = wlr_text_input_v3_state.surrounding.text(native).cStringOrNull().orEmpty(),
                cursorBytes = wlr_text_input_v3_state.surrounding.cursor(native).toUInt(),
                anchorBytes = wlr_text_input_v3_state.surrounding.anchor(native).toUInt(),
            )
        } else null
        val contentType = if (activeFeatures and WlrootsNative.WLR_TEXT_INPUT_V3_FEATURE_CONTENT_TYPE() != 0) {
            val native = wlr_text_input_v3_state.content_type(current)
            WlrootsTextInputContentType(
                hints = wlr_text_input_v3_state.content_type.hint(native).toUInt(),
                purpose = wlr_text_input_v3_state.content_type.purpose(native).toUInt(),
            )
        } else null
        val cursorRectangle = if (activeFeatures and WlrootsNative.WLR_TEXT_INPUT_V3_FEATURE_CURSOR_RECTANGLE() != 0) {
            val native = wlr_text_input_v3_state.cursor_rectangle(current)
            val x = wlr_box.x(native)
            val y = wlr_box.y(native)
            NativeRect(x, y, x + wlr_box.width(native), y + wlr_box.height(native))
        } else null
        return WlrootsTextInputState(
            currentEnabled = wlr_text_input_v3.current_enabled(textInput),
            activeFeatures = activeFeatures.toUInt(),
            features = wlr_text_input_v3_state.features(current).toUInt(),
            currentSerial = wlr_text_input_v3.current_serial(textInput).toUInt(),
            surrounding = surrounding,
            textChangeCause = wlr_text_input_v3_state.text_change_cause(current).toUInt(),
            contentType = contentType,
            cursorRectangle = cursorRectangle,
        )
    }
}

package uk.yurin.wlroots.ffm

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_list_insert
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_list_remove
import uk.yurin.wlroots.ffm.generated.wl_list
import uk.yurin.wlroots.ffm.generated.wl_listener
import uk.yurin.wlroots.ffm.generated.wl_signal

/**
 * A wl_signal listener backed by one generated [wl_listener] and one FFM
 * upcall stub. The stub is bound directly to this instance, so a callback does
 * not need a pointer-to-object lookup.
 *
 * The C side calls [onNotify] on the compositor event-loop thread. Exceptions
 * never cross the C stack: they are handed to [onError], which is expected to
 * arrange an orderly compositor shutdown. A failing error handler is reported
 * to stderr and otherwise contained.
 *
 * [close] first removes the listener with the inline `wl_signal_add` equivalent
 * (`wl_list_insert(signal->listener_list.prev, &listener->link)`, undone by
 * `wl_list_remove`) and only then releases the upcall Arena. If close is
 * requested from inside the upcall, the Arena must outlive the current native
 * frame, so [deferClose] is used to run the actual close after the callback has
 * returned. `deferClose` must queue onto the compositor loop and must never run
 * its argument synchronously.
 */
class SignalListener private constructor(
    private val arena: Arena,
    private val listener: MemorySegment,
    private val onEvent: (MemorySegment) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val deferClose: (Runnable) -> Unit,
) : AutoCloseable {
    private var signal: MemorySegment? = null
    private var callbackDepth = 0
    private var closed = false

    private val upcall: MemorySegment = run {
        val handle = MethodHandles.lookup().findVirtual(
            SignalListener::class.java,
            "onNotify",
            MethodType.methodType(
                java.lang.Void.TYPE,
                MemorySegment::class.java,
                MemorySegment::class.java,
            ),
        ).bindTo(this)
        Linker.nativeLinker().upcallStub(
            handle,
            FunctionDescriptor.ofVoid(WlrootsNative.C_POINTER, WlrootsNative.C_POINTER),
            arena,
        )
    }

    init {
        wl_listener.notify(listener, upcall)
    }

    /** True while this listener is linked into a wl_signal. */
    val isAttached: Boolean
        get() = signal != null

    /**
     * Links this listener into [signal]. A listener instance may be attached to
     * at most one signal at a time.
     */
    fun attach(signal: MemorySegment): SignalListener {
        check(!closed) { "SignalListener is already closed" }
        check(signal.address() != 0L) { "Cannot attach a listener to a NULL wl_signal" }
        check(this.signal == null) { "SignalListener is already attached" }

        val listeners = wl_signal.listener_list(signal)
        wl_list_insert(wl_list.prev(listeners), wl_listener.link(listener))
        this.signal = signal
        return this
    }

    /**
     * Removes the listener from its signal. Safe to call when already
     * detached. Does not release the Arena.
     */
    fun detach() {
        signal ?: return
        wl_list_remove(wl_listener.link(listener))
        signal = null
    }

    override fun close() {
        if (closed) return
        closed = true
        detach()

        if (callbackDepth == 0) {
            arena.close()
        } else {
            // Releasing the upcall stub while C is still executing it is
            // invalid. The host loop must run this after the current callback
            // returns.
            deferClose(Runnable { arena.close() })
        }
    }

    /**
     * FFM upcall entry point. Public only because MethodHandles binds it by
     * name; it is not part of the library surface.
     */
    fun onNotify(@Suppress("UNUSED_PARAMETER") listenerPointer: MemorySegment, data: MemorySegment) {
        callbackDepth++
        try {
            onEvent(data)
        } catch (error: Throwable) {
            try {
                onError(error)
            } catch (handlerError: Throwable) {
                // Never let an exception escape into the C signal emitter.
                System.err.println("SignalListener.onError handler failed")
                handlerError.printStackTrace(System.err)
            }
        } finally {
            callbackDepth--
        }
    }

    companion object {
        /**
         * Creates an unattached listener. Call [attach] with the target
         * wl_signal.
         */
        fun create(
            onError: (Throwable) -> Unit,
            deferClose: (Runnable) -> Unit,
            onEvent: (MemorySegment) -> Unit,
        ): SignalListener {
            val arena = Arena.ofShared()
            try {
                val listener = arena.allocate(wl_listener.layout())
                wl_listener.notify(listener, MemorySegment.NULL)
                return SignalListener(arena, listener, onEvent, onError, deferClose)
            } catch (error: Throwable) {
                arena.close()
                throw error
            }
        }

        /** Creates and attaches a listener in one step. */
        fun attach(
            signal: MemorySegment,
            onError: (Throwable) -> Unit,
            deferClose: (Runnable) -> Unit,
            onEvent: (MemorySegment) -> Unit,
        ): SignalListener {
            val listener = create(onError, deferClose, onEvent)
            try {
                return listener.attach(signal)
            } catch (error: Throwable) {
                listener.close()
                throw error
            }
        }
    }
}

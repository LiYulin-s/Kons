package uk.yurin.kons.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C

/** Drains owned asynchronous services while the owner dispatcher and native callbacks still exist. */
internal class CompositorLifecycle(private val backend: WlrootsBackend) : AutoCloseable {
    private val actions = LinkedHashSet<suspend () -> Unit>()
    private var closed = false

    fun register(action: suspend () -> Unit): AutoCloseable {
        backend.assertThread()
        check(!closed) { "Compositor services are stopping" }
        actions.add(action)
        return AutoCloseable {
            backend.assertThread()
            actions.remove(action)
        }
    }

    override fun close() {
        backend.assertThread()
        if (closed) return
        closed = true
        val pending = actions.toList().asReversed()
        actions.clear()
        if (pending.isEmpty()) return
        drain {
            var failure: Throwable? = null
            for (action in pending) {
                try {
                    action()
                } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }

    fun drain(action: suspend () -> Unit) {
        backend.assertThread()
        var failure: Throwable? = null
        val scope = CoroutineScope(backend.dispatcher + SupervisorJob())
        val drain = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action()
            } catch (error: Throwable) {
                failure = error
            }
        }
        try {
            // The main display loop has ended. Dispatch its eventfd/timers until service IO
            // finishes rather than blocking an owner coroutine on itself or closing its arena.
            while (!drain.isCompleted) {
                check(C.wl_event_loop_dispatch(backend.eventLoop, -1) >= 0) { "Wayland shutdown dispatch failed" }
                C.wl_display_flush_clients(backend.display)
            }
            backend.dispatcher.drain()
        } finally {
            scope.cancel()
        }
        failure?.let { throw it }
    }
}

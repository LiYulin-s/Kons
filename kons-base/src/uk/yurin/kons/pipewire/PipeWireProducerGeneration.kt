package uk.yurin.kons.pipewire

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import uk.yurin.kons.pipewire.generated.PipeWireNative as Native
import uk.yurin.kons.pipewire.generated.pw_core_events
import uk.yurin.kons.pipewire.generated.pw_proxy_events
import uk.yurin.kons.pipewire.generated.pw_registry_events
import uk.yurin.kons.pipewire.generated.spa_hook

/** Native objects are accessed only while holding the thread-loop lock. */
internal class PipeWireProducerGeneration private constructor(
    private val ownerScope: CoroutineScope,
    private val onFailure: (PipeWireProducerGeneration, Throwable) -> Unit,
) {
    private val arena = Arena.ofShared()
    private var loop = MemorySegment.NULL
    private var context = MemorySegment.NULL
    private var core = MemorySegment.NULL
    private var registry = MemorySegment.NULL
    private lateinit var methods: PipeWireAbi.CoreMethods
    private var loopStarted = false
    private var expectedSync = Int.MIN_VALUE
    private val serials = HashMap<Int, ULong>()
    private val streams = LinkedHashSet<PipeWireProducerStream>()
    val ready = CompletableDeferred<Unit>()
    @Volatile var failure: Throwable? = null
        private set
    @Volatile private var stopping = false
    @Volatile private var destroyed = false
    val usable: Boolean get() = !stopping && !destroyed && failure == null

    private fun open() {
        PipeWireAbi.initialize()
        loop = PipeWireAbi.requirePointer(Native.pw_thread_loop_new(arena.allocateFrom("kons-screen-capture"), MemorySegment.NULL), "thread loop")
        context = PipeWireAbi.requirePointer(Native.pw_context_new(Native.pw_thread_loop_get_loop(loop), MemorySegment.NULL, 0), "context")
        core = PipeWireAbi.requirePointer(Native.pw_context_connect(context, MemorySegment.NULL, 0), "core connection")
        methods = PipeWireAbi.CoreMethods(core)
        installCoreEvents()
        registry = methods.registry()
        installRegistryEvents()
        // The returned sequence, not our input hint, is the protocol authority.
        expectedSync = methods.sync(1)
        PipeWireAbi.check(Native.pw_thread_loop_start(loop), "thread loop start")
        loopStarted = true
    }

    private fun installCoreEvents() {
        val events = arena.allocate(pw_core_events.layout())
        pw_core_events.version(events, Native.PW_VERSION_CORE_EVENTS())
        pw_core_events.done(events, callback("onCoreDone", PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.int))
        pw_core_events.ping(events, callback("onCorePing", PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.int))
        pw_core_events.error(events, callback("onCoreError", PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.int, PipeWireAbi.int, PipeWireAbi.pointer))
        methods.addListener(arena.allocate(spa_hook.layout()), events)
    }

    private fun installRegistryEvents() {
        val events = arena.allocate(pw_registry_events.layout())
        pw_registry_events.version(events, Native.PW_VERSION_REGISTRY_EVENTS())
        pw_registry_events.global(events, callback("onGlobal", PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.int, PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.pointer))
        pw_registry_events.global_remove(events, callback("onGlobalRemove", PipeWireAbi.pointer, PipeWireAbi.int))
        Native.pw_proxy_add_object_listener(registry, arena.allocate(spa_hook.layout()), events, MemorySegment.NULL)
        val proxyEvents = arena.allocate(pw_proxy_events.layout())
        pw_proxy_events.version(proxyEvents, Native.PW_VERSION_PROXY_EVENTS())
        pw_proxy_events.removed(proxyEvents, callback("onRegistryRemoved", PipeWireAbi.pointer))
        pw_proxy_events.destroy(proxyEvents, callback("onRegistryRemoved", PipeWireAbi.pointer))
        pw_proxy_events.error(proxyEvents, callback("onRegistryError", PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.int, PipeWireAbi.pointer))
        Native.pw_proxy_add_listener(registry, arena.allocate(spa_hook.layout()), proxyEvents, MemorySegment.NULL)
    }

    private fun callback(name: String, vararg arguments: java.lang.foreign.MemoryLayout): MemorySegment =
        PipeWireAbi.callback(arena, this, name, FunctionDescriptor.ofVoid(*arguments))

    fun lock() { Native.pw_thread_loop_lock(loop) }
    fun unlock() { Native.pw_thread_loop_unlock(loop) }

    fun createStream(
        name: String,
        width: Int,
        height: Int,
        onTerminal: (Throwable) -> Unit,
        onActivity: (Boolean) -> Unit,
    ): PipeWireProducerStream {
        lock()
        try {
            checkUsable()
            val stream = PipeWireProducerStream(this, core, name, width, height, onTerminal, onActivity)
            streams.add(stream)
            try {
                stream.connectLocked()
                return stream
            } catch (error: Throwable) {
                stream.closeLocked()
                streams.remove(stream)
                throw error
            }
        } finally { unlock() }
    }

    fun removeStream(stream: PipeWireProducerStream) {
        lock()
        try {
            streams.remove(stream)
            stream.closeLocked()
        } finally { unlock() }
    }

    fun serialLocked(nodeId: Int): ULong? = serials[nodeId]

    fun checkUsable() {
        failure?.let { throw it }
        if (stopping || destroyed) throw PipeWireException("PipeWire producer is closed")
    }

    /** Called by the owner before scheduling IO teardown; no new native work may enter. */
    fun stop() {
        stopping = true
        ready.completeExceptionally(PipeWireException("PipeWire producer stopped"))
    }

    /** IO thread only, never the callback thread and never while holding the loop lock. */
    fun destroy() {
        if (destroyed) return
        stop()
        check(loop.address() == 0L || !Native.pw_thread_loop_in_thread(loop)) {
            "A PipeWire callback must not join its own thread loop"
        }
        var error: Throwable? = null
        fun release(action: () -> Unit) {
            try { action() } catch (failure: Throwable) {
                if (error == null) error = failure else error!!.addSuppressed(failure)
            }
        }
        if (loop.address() != 0L) {
            lock()
            try {
                for (stream in streams) release { stream.closeLocked() }
                streams.clear()
                if (registry.address() != 0L) release { Native.pw_proxy_destroy(registry) }
                registry = MemorySegment.NULL
                if (core.address() != 0L) release { Native.pw_core_disconnect(core) }
                core = MemorySegment.NULL
            } finally { unlock() }
            if (loopStarted) release { Native.pw_thread_loop_stop(loop) }
            loopStarted = false
        }
        if (context.address() != 0L) release { Native.pw_context_destroy(context) }
        context = MemorySegment.NULL
        if (loop.address() != 0L) release { Native.pw_thread_loop_destroy(loop) }
        loop = MemorySegment.NULL
        destroyed = true
        // stop() joined every callback before releasing either listener or upcall memory.
        release { arena.close() }
        error?.let { throw it }
    }

    fun failLocked(error: Throwable) {
        if (failure != null || stopping) return
        failure = error
        ready.completeExceptionally(error)
        for (stream in streams) {
            try { stream.generationFailedLocked(error) } catch (notificationError: Throwable) {
                if (notificationError !== error) error.addSuppressed(notificationError)
            }
        }
        try { PipeWireAbi.postOwner(ownerScope) { onFailure(this@PipeWireProducerGeneration, error) } }
        catch (notificationError: Throwable) {
            if (notificationError !== error) error.addSuppressed(notificationError)
        }
    }

    private inline fun guard(action: () -> Unit) {
        if (stopping) return
        try { action() } catch (error: Throwable) { failLocked(error) }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onCoreDone(data: MemorySegment, id: Int, sequence: Int) = guard {
        if (id == Native.PW_ID_CORE() && sequence == expectedSync) ready.complete(Unit)
    }

    @Suppress("UNUSED_PARAMETER")
    fun onCorePing(data: MemorySegment, id: Int, sequence: Int) = guard { methods.pong(id, sequence) }

    @Suppress("UNUSED_PARAMETER")
    fun onCoreError(data: MemorySegment, id: Int, sequence: Int, result: Int, message: MemorySegment) = guard {
        failLocked(PipeWireException("PipeWire core error on $id ($result): ${PipeWireAbi.string(message).orEmpty()}"))
    }

    @Suppress("UNUSED_PARAMETER")
    fun onGlobal(data: MemorySegment, id: Int, permissions: Int, type: MemorySegment, version: Int, properties: MemorySegment) = guard {
        if (PipeWireAbi.string(type) == "PipeWire:Interface:Node") {
            val serial = PipeWireAbi.dictionaryValue(properties, "object.serial")?.toULongOrNull()
            if (serial != null) {
                serials[id] = serial
                for (stream in streams) stream.tryReadyLocked()
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onGlobalRemove(data: MemorySegment, id: Int) = guard {
        serials.remove(id)
        for (stream in streams) if (stream.nodeIdLocked == id) {
            stream.failLocked(PipeWireException("The shared PipeWire node was removed"))
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onRegistryRemoved(data: MemorySegment) = guard { failLocked(PipeWireException("PipeWire registry was removed")) }

    @Suppress("UNUSED_PARAMETER")
    fun onRegistryError(data: MemorySegment, sequence: Int, result: Int, message: MemorySegment) = guard {
        failLocked(PipeWireException("PipeWire registry error ($result): ${PipeWireAbi.string(message).orEmpty()}"))
    }

    companion object {
        fun open(ownerScope: CoroutineScope, onFailure: (PipeWireProducerGeneration, Throwable) -> Unit): PipeWireProducerGeneration {
            val generation = PipeWireProducerGeneration(ownerScope, onFailure)
            try {
                generation.open()
                return generation
            } catch (error: Throwable) {
                try { generation.destroy() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}

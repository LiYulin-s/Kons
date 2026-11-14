package uk.yurin.kons.pipewire

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import uk.yurin.kons.pipewire.generated.PipeWireNative
import uk.yurin.kons.pipewire.generated.pw_core_methods
import uk.yurin.kons.pipewire.generated.spa_callbacks
import uk.yurin.kons.pipewire.generated.spa_dict
import uk.yurin.kons.pipewire.generated.spa_dict_item
import uk.yurin.kons.pipewire.generated.spa_interface

class PipeWireException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

internal object PipeWireAbi {
    val pointer = ValueLayout.ADDRESS
    val int = ValueLayout.JAVA_INT
    private val linker = Linker.nativeLinker()
    private var initialized = false

    @Synchronized
    fun initialize() {
        if (initialized) return
        PipeWireNative.pw_init(MemorySegment.NULL, MemorySegment.NULL)
        // pw_init is process-wide. Deinitializing a session must not invalidate another
        // session or a library using PipeWire in this JVM.
        initialized = true
    }

    fun callback(arena: Arena, receiver: Any, name: String, descriptor: FunctionDescriptor): MemorySegment {
        val handle = MethodHandles.lookup().findVirtual(receiver.javaClass, name, descriptor.toMethodType()).bindTo(receiver)
        return linker.upcallStub(handle, descriptor, arena)
    }

    /** Explicit dispatch, rather than launch's possible immediate execution under a native lock. */
    fun postOwner(scope: CoroutineScope, action: () -> Unit) {
        val dispatcher = requireNotNull(scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher) {
            "PipeWire notifications require the compositor owner dispatcher"
        }
        dispatcher.dispatch(scope.coroutineContext, Runnable {
            if (scope.coroutineContext[Job]?.isActive != false) action()
        })
    }

    fun requirePointer(pointer: MemorySegment, description: String): MemorySegment {
        if (pointer.address() == 0L) throw PipeWireException("PipeWire did not create $description")
        return pointer
    }

    fun check(result: Int, description: String): Int {
        if (result < 0) throw PipeWireException("$description failed ($result)")
        return result
    }

    fun string(pointer: MemorySegment): String? = if (pointer.address() == 0L) null
    else pointer.reinterpret(1_048_576).getString(0)

    /** Dictionary bytes are consumed only inside their originating native callback. */
    fun dictionaryValue(pointer: MemorySegment, key: String): String? {
        if (pointer.address() == 0L) return null
        val dict = pointer.reinterpret(spa_dict.sizeof())
        val count = spa_dict.n_items(dict).toUInt().toLong()
        if (count > 65_536) throw PipeWireException("Invalid PipeWire dictionary size")
        val address = spa_dict.items(dict)
        if (count == 0L) return null
        requirePointer(address, "dictionary items")
        val items = address.reinterpret(Math.multiplyExact(count, spa_dict_item.sizeof()))
        for (index in 0 until count) {
            val item = items.asSlice(index * spa_dict_item.sizeof(), spa_dict_item.sizeof())
            if (string(spa_dict_item.key(item)) == key) return string(spa_dict_item.value(item))
        }
        return null
    }

    /** pw_core_* helpers in the headers are static inline, not exported ELF symbols. */
    class CoreMethods(core: MemorySegment) {
        private val callback = spa_interface.cb(core.reinterpret(spa_interface.sizeof()))
        private val functions = requirePointer(spa_callbacks.funcs(callback), "core method table")
            .reinterpret(pw_core_methods.sizeof())
        private val data = spa_callbacks.data(callback)
        private val addListener: MethodHandle
        private val getRegistry: MethodHandle
        private val sync: MethodHandle
        private val pong: MethodHandle

        init {
            if (pw_core_methods.version(functions).toUInt() < PipeWireNative.PW_VERSION_CORE_METHODS().toUInt()) {
                throw PipeWireException("Unsupported PipeWire core method table version")
            }
            addListener = downcall(pw_core_methods.add_listener(functions), "core.add_listener",
                FunctionDescriptor.of(int, pointer, pointer, pointer, pointer))
            getRegistry = downcall(pw_core_methods.get_registry(functions), "core.get_registry",
                FunctionDescriptor.of(pointer, pointer, int, PipeWireNative.C_LONG))
            sync = downcall(pw_core_methods.sync(functions), "core.sync",
                FunctionDescriptor.of(int, pointer, int, int))
            pong = downcall(pw_core_methods.pong(functions), "core.pong",
                FunctionDescriptor.of(int, pointer, int, int))
        }

        fun addListener(hook: MemorySegment, events: MemorySegment) {
            check(addListener.invoke(data, hook, events, MemorySegment.NULL) as Int, "core.add_listener")
        }

        fun registry(): MemorySegment = requirePointer(
            getRegistry.invoke(data, PipeWireNative.PW_VERSION_REGISTRY(), 0L) as MemorySegment, "registry",
        )

        fun sync(sequence: Int): Int = check(sync.invoke(data, PipeWireNative.PW_ID_CORE(), sequence) as Int, "core.sync")

        fun pong(id: Int, sequence: Int) {
            check(pong.invoke(data, id, sequence) as Int, "core.pong")
        }

        private fun downcall(pointer: MemorySegment, name: String, descriptor: FunctionDescriptor): MethodHandle =
            linker.downcallHandle(requirePointer(pointer, name), descriptor)
    }
}

package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.GLAssembledInterface
import org.jetbrains.skia.makeGLWithInterface
import uk.yurin.wlroots.RendererLostException
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.isNullAddress

/** Skia uses wlroots' EGL context; neither the display nor the EGL context is owned here. */
@OptIn(InternalCoroutinesApi::class)
internal class WlrootsGpuContext(val backend: WlrootsBackend) : AutoCloseable {
    init {
        backend.assertThread()
        check(!backend.renderer.isNullAddress()) { "Cannot create graphics on a closed backend" }
    }

    private val arena = Arena.ofShared()
    private val glLibrary: SymbolLookup
    private var interfaceValue: GLAssembledInterface? = null
    private var skiaValue: DirectContext? = null
    private val live = Collections.newSetFromMap(IdentityHashMap<GpuRetirement, Boolean>())
    private val queueLock = Any()
    private val incoming = ArrayDeque<GpuRetirement>()
    private val batches = ArrayDeque<FenceBatch>()
    private var pumpQueued = false
    private var timer: DisposableHandle? = null
    @Volatile private var closing = false
    private var closed = false

    val display: MemorySegment
    val nativeContext: MemorySegment
    val skia: DirectContext get() = checkNotNull(skiaValue) { "GPU context is closed" }

    private val pump = Runnable {
        if (!closing) {
            try {
                drainRetirements()
            } catch (failure: Throwable) {
                backend.requestStop(failure)
            }
        }
    }
    private val poll = Runnable {
        timer = null
        pump.run()
    }

    init {
        try {
            glLibrary = SymbolLookup.libraryLookup("libGLESv2.so.2", arena)
            val egl = C.wlr_gles2_renderer_get_egl(backend.renderer)
            check(!egl.isNullAddress()) { "wlroots did not expose a GLES2 EGL context" }
            display = C.wlr_egl_get_display(egl)
            nativeContext = C.wlr_egl_get_context(egl)
            val resolve = MethodHandles.lookup().findVirtual(
                WlrootsGpuContext::class.java, "resolveGl",
                MethodType.methodType(MemorySegment::class.java, MemorySegment::class.java, MemorySegment::class.java),
            ).bindTo(this)
            val stub = Linker.nativeLinker().upcallStub(
                resolve, FunctionDescriptor.of(C.C_POINTER, C.C_POINTER, C.C_POINTER), arena,
            )
            withCurrent {
                val assembled = GLAssembledInterface.createFromNativePointers(0, stub.address())
                interfaceValue = assembled
                skiaValue = DirectContext.makeGLWithInterface(assembled)
            }
        } catch (failure: Throwable) {
            interfaceValue?.close()
            arena.close()
            throw failure
        }
    }

    /** Native GrGLGetProc callback. Exceptions must not cross the FFM upcall. */
    fun resolveGl(@Suppress("UNUSED_PARAMETER") userData: MemorySegment, name: MemorySegment): MemorySegment =
        try {
            val function = C.eglGetProcAddress(name)
            if (!function.isNullAddress()) function else glLibrary.find(name.getString(0)).orElse(MemorySegment.NULL)
        } catch (failure: Throwable) {
            backend.requestStop(failure)
            MemorySegment.NULL
        }

    fun <T> withCurrent(block: () -> T): T {
        backend.assertThread()
        check(!closed) { "GPU context is closed" }
        if (backend.isRendererLost) throw RendererLostException("The wlroots renderer is no longer usable")
        val previousDisplay = C.eglGetCurrentDisplay()
        val previousContext = C.eglGetCurrentContext()
        val alreadyCurrent = previousDisplay.address() == display.address() && previousContext.address() == nativeContext.address()
        val previousDraw = if (previousContext.isNullAddress()) MemorySegment.NULL else C.eglGetCurrentSurface(C.EGL_DRAW())
        val previousRead = if (previousContext.isNullAddress()) MemorySegment.NULL else C.eglGetCurrentSurface(C.EGL_READ())
        if (!alreadyCurrent) {
            checkEgl(C.eglMakeCurrent(display, MemorySegment.NULL, MemorySegment.NULL, nativeContext), "eglMakeCurrent")
        }
        var primaryFailure: Throwable? = null
        try {
            skiaValue?.resetGLAll()
            return block()
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                // wlroots' GLES2 passes use client-side vertex arrays. A VBO
                // left bound by Skia turns those pointers into buffer offsets.
                if (backend.isRendererLost) {
                    skiaValue?.abandon()
                } else {
                    C.glBindBuffer(C.GL_ARRAY_BUFFER(), 0)
                    skiaValue?.resetGLAll()
                }
                if (!alreadyCurrent) {
                    val restoreDisplay = if (previousDisplay.isNullAddress()) display else previousDisplay
                    checkEgl(C.eglMakeCurrent(restoreDisplay, previousDraw, previousRead, previousContext), "eglMakeCurrent(restore)")
                }
            } catch (restoreFailure: Throwable) {
                if (primaryFailure != null) primaryFailure.addSuppressed(restoreFailure) else throw restoreFailure
            }
        }
    }

    /** Native resource cleanup also runs after Skia has been abandoned. */
    fun <T> withNativeCurrent(block: () -> T): T {
        backend.assertThread()
        if (backend.isRendererLost) throw RendererLostException("The wlroots renderer is no longer usable")
        val previousDisplay = C.eglGetCurrentDisplay()
        val previousContext = C.eglGetCurrentContext()
        if (previousDisplay.address() == display.address() && previousContext.address() == nativeContext.address()) {
            return block()
        }
        val previousDraw = if (previousContext.isNullAddress()) MemorySegment.NULL else C.eglGetCurrentSurface(C.EGL_DRAW())
        val previousRead = if (previousContext.isNullAddress()) MemorySegment.NULL else C.eglGetCurrentSurface(C.EGL_READ())
        checkEgl(C.eglMakeCurrent(display, MemorySegment.NULL, MemorySegment.NULL, nativeContext), "eglMakeCurrent(native cleanup)")
        var primaryFailure: Throwable? = null
        try {
            return block()
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                val restoreDisplay = if (previousDisplay.isNullAddress()) display else previousDisplay
                checkEgl(
                    C.eglMakeCurrent(restoreDisplay, previousDraw, previousRead, previousContext),
                    "eglMakeCurrent(native cleanup restore)",
                )
            } catch (failure: Throwable) {
                if (primaryFailure != null) primaryFailure.addSuppressed(failure) else throw failure
            }
        }
    }

    /** Ordinary capture errors fail that request; a lost GPU always stops the backend. */
    fun checkGl(operation: String) {
        backend.assertThread()
        var firstError = C.GL_NO_ERROR()
        var count = 0
        while (count++ < 16) {
            val error = C.glGetError()
            if (error == C.GL_NO_ERROR()) break
            if (error == C.GL_CONTEXT_LOST_KHR()) {
                val failure = RendererLostException("$operation failed: GLES context lost")
                backend.requestStop(failure)
                throw failure
            }
            if (firstError == C.GL_NO_ERROR()) firstError = error
        }
        if (backend.isRendererLost) throw RendererLostException("$operation failed: wlroots renderer lost")
        check(firstError == C.GL_NO_ERROR()) { "$operation failed: GL error 0x${firstError.toString(16)}" }
    }

    /** Abandon before closing Skia wrappers once native GPU objects are invalid. */
    fun abandonIfLost() {
        backend.assertThread()
        if (backend.isRendererLost) skiaValue?.abandon()
    }

    fun checkEgl(result: Int, operation: String) {
        if (result != C.EGL_FALSE()) return
        val error = C.eglGetError()
        val message = "$operation failed: EGL error 0x${error.toString(16)}"
        val failure = if (error == C.EGL_CONTEXT_LOST()) RendererLostException(message) else IllegalStateException(message)
        backend.requestStop(failure)
        throw failure
    }

    /** Register before exposing a resource to Skia, so shutdown can retire even retained images. */
    fun retirement(release: () -> Unit): GpuRetirement {
        backend.assertThread()
        check(!closing && !closed) { "Cannot register a resource on a closing GPU context" }
        return GpuRetirement(this, release).also { live.add(it) }
    }

    internal fun enqueue(retirement: GpuRetirement) {
        var wake = false
        synchronized(queueLock) {
            if (closing || retirement.isReleased) return
            incoming.addLast(retirement)
            if (!pumpQueued) {
                pumpQueued = true
                wake = true
            }
        }
        if (wake) backend.dispatcher.defer(pump)
    }

    internal fun unregister(retirement: GpuRetirement) {
        live.remove(retirement)
    }

    /** Called between native callbacks or after a render batch, never from the release callback. */
    fun drainRetirements() {
        backend.assertThread()
        if (closing || closed) return
        withCurrent {
            var first: GpuRetirement? = null
            synchronized(queueLock) {
                pumpQueued = false
                while (incoming.isNotEmpty()) {
                    val item = incoming.removeFirst()
                    if (!item.isReleased) {
                        item.next = first
                        first = item
                    }
                }
            }
            if (first != null) {
                // Release notification means no future Skia draw can reference the resource.
                // Flush earlier draws, then fence this context's entire preceding command stream.
                skia.flush()
                skia.submit(false)
                val fence = C.eglCreateSync(display, C.EGL_SYNC_FENCE(), MemorySegment.NULL)
                if (fence.isNullAddress()) {
                    checkEgl(C.EGL_FALSE(), "eglCreateSync")
                }
                C.glFlush()
                batches.addLast(FenceBatch(fence, first))
            }
            while (batches.isNotEmpty()) {
                val batch = batches.first()
                when (C.eglClientWaitSync(display, batch.fence, 0, 0)) {
                    C.EGL_TIMEOUT_EXPIRED() -> break
                    C.EGL_CONDITION_SATISFIED() -> {
                        batches.removeFirst()
                        checkEgl(C.eglDestroySync(display, batch.fence), "eglDestroySync")
                        var item = batch.first
                        while (item != null) {
                            val next = item.next
                            item.next = null
                            item.releaseNow()
                            item = next
                        }
                    }
                    else -> {
                        val failure = RendererLostException("Unable to synchronize GPU retirement: EGL error 0x${C.eglGetError().toString(16)}")
                        backend.requestStop(failure)
                        throw failure
                    }
                }
            }
        }
        if (batches.isNotEmpty() && timer == null) {
            timer = backend.dispatcher.invokeOnTimeout(2, poll, EmptyCoroutineContext)
        }
    }

    override fun close() {
        backend.assertThread()
        if (closed) return
        closing = true
        timer?.dispose()
        timer = null
        try {
            if (!backend.isRendererLost) {
                withCurrent {
                    skiaValue?.flush()
                    skiaValue?.submit(true)
                }
            }
        } catch (failure: Throwable) {
            backend.requestStop(failure)
        }
        // Abandon before freeing retained borrowed resources: a surviving Picture must
        // never access the native texture after the compositor's EGL context goes away.
        try {
            skiaValue?.abandon()
        } catch (failure: Throwable) {
            backend.requestStop(failure)
        }
        while (batches.isNotEmpty()) {
            val batch = batches.removeFirst()
            try {
                checkEgl(C.eglDestroySync(display, batch.fence), "eglDestroySync(close)")
            } catch (failure: Throwable) {
                backend.requestStop(failure)
            }
        }
        synchronized(queueLock) { incoming.clear() }
        val remaining = live.iterator()
        while (remaining.hasNext()) {
            val item = remaining.next()
            remaining.remove()
            item.releaseNow(unregister = false)
        }
        try {
            skiaValue?.close()
        } catch (failure: Throwable) {
            backend.requestStop(failure)
        }
        try {
            interfaceValue?.close()
        } catch (failure: Throwable) {
            backend.requestStop(failure)
        } finally {
            skiaValue = null
            interfaceValue = null
            arena.close()
            closed = true
        }
    }

    private class FenceBatch(val fence: MemorySegment, val first: GpuRetirement?)
}

/** Exactly-once native retirement; request() is safe from Skia's finalizer thread. */
internal class GpuRetirement(private val owner: WlrootsGpuContext, private val release: () -> Unit) {
    private val state = AtomicInteger(0) // 0 = retained, 1 = queued, 2 = released
    internal var next: GpuRetirement? = null
    val isReleased: Boolean get() = state.get() == 2

    fun request() {
        if (state.compareAndSet(0, 1)) {
            try {
                owner.enqueue(this)
            } catch (failure: Throwable) {
                owner.backend.requestStop(failure)
            }
        }
    }

    internal fun releaseNow(unregister: Boolean = true) {
        owner.backend.assertThread()
        if (state.getAndSet(2) == 2) return
        next = null
        if (unregister) owner.unregister(this)
        try {
            release()
        } catch (failure: Throwable) {
            owner.backend.requestStop(failure)
        }
    }
}

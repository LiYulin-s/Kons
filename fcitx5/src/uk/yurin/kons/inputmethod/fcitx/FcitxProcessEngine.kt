// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.io.IOException
import java.nio.channels.Channels
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodEngine
import uk.yurin.kons.inputmethod.InputMethodError
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodEvent
import uk.yurin.kons.inputmethod.InputMethodMessage
import uk.yurin.kons.inputmethod.InputMethodRequest
import uk.yurin.kons.inputmethod.InputTargetToken

/**
 * One owned helper and one ordered consumer. The coordinator supplies every ID,
 * sends Hello/Shutdown, and owns acknowledgement and input-processing deadlines.
 * No transport coroutine waits for or independently consumes a protocol reply.
 */
internal class FcitxProcessEngine private constructor(
    parentScope: CoroutineScope,
    private val process: Process,
    private val resources: AutoCloseable,
    private val shutdownTimeoutMillis: Long,
) : InputMethodEngine {
    private val lifetime = SupervisorJob()
    private val io = CoroutineScope(lifetime + Dispatchers.IO)
    private val ownerLease = Job(parentScope.coroutineContext[Job])
    private val outgoing = Channel<ByteArray>(256)
    private val incoming = Channel<InputMethodMessage>(256)
    private val sending = Mutex()
    private val accepting = AtomicBoolean(true)
    private val disposed = AtomicBoolean()
    private val collected = AtomicBoolean()
    private val shutdownQueued = AtomicBoolean()
    private val failure = AtomicReference<InputMethodError?>()
    private val helperFailure = AtomicReference<InputMethodError?>()
    private val stopping = CompletableDeferred<Unit>()
    private val stopped = CompletableDeferred<Unit>()
    @Volatile private var cleanupFailure: Throwable? = null

    override val messages: Flow<InputMethodMessage> = flow {
        check(collected.compareAndSet(false, true)) { "The input method message stream has exactly one consumer" }
        try {
            for (message in incoming) emit(message)
            if (!disposed.get()) {
                val error = helperFailure.get() ?: failure.get()
                if (error != null) {
                    emit(InputMethodMessage.Event(null, InputTargetToken.Global, InputMethodEvent.Availability(InputMethodAvailability.Unavailable, error)))
                } else if (shutdownQueued.get()) {
                    emit(InputMethodMessage.Event(null, InputTargetToken.Global, InputMethodEvent.Availability(InputMethodAvailability.Closed)))
                }
            }
        } finally {
            // Cancellation of the unique collector cannot leave an emitting reader or child behind.
            close()
        }
    }

    init {
        ownerLease.invokeOnCompletion { cause -> if (cause != null) close() }
        io.launch { runProcess() }
    }

    override suspend fun send(request: InputMethodRequest) {
        val body = FcitxWireCodec.encode(request)
        sending.withLock {
            currentCoroutineContext().ensureActive()
            check(accepting.get()) { "The input method transport is closing" }
            val shutdown = request.operation == GlobalInputMethodOperation.Shutdown
            if (shutdown) {
                // Publish before the writer can deliver a shutdown and observe its fast EOF.
                shutdownQueued.set(true)
                accepting.set(false)
            }
            try {
                outgoing.send(body)
            } finally {
                if (shutdown) {
                    outgoing.close()
                    stopping.complete(Unit)
                }
            }
        }
    }

    /**
     * Non-blocking, idempotent revocation. Without an already-enqueued Shutdown,
     * stdin EOF is the graceful save/exit path; no private request ID is invented.
     * The unique collector and all suspended senders are unblocked immediately.
     */
    override fun close() {
        if (!disposed.compareAndSet(false, true)) return
        accepting.set(false)
        incoming.cancel()
        outgoing.cancel()
        stopping.complete(Unit)
    }

    /** Waits for real process reaping, pipe closure, and this launch's resource cleanup. */
    override suspend fun awaitClosed() {
        stopped.await()
        lifetime.join()
        cleanupFailure?.let { throw it }
    }

    private suspend fun runProcess() {
        val reader = io.launch { readMessages() }
        val writer = io.launch { writeRequests() }
        val exit = io.async { process.waitFor() }
        try {
            select<Unit> {
                stopping.onAwait { }
                exit.onAwait { }
            }
            if (failure.get() != null) {
                if (process.isAlive) process.destroyForcibly()
            } else if (withTimeoutOrNull(shutdownTimeoutMillis) { exit.await() } == null) {
                fail(InputMethodErrorCode.IoError, "Input method helper did not exit within the shutdown deadline")
                if (process.isAlive) process.destroyForcibly()
            }
            val status = exit.await()
            outgoing.cancel()
            writer.cancelAndJoin()
            // The reader never suspends on delivery, so it can drain stdout after process exit.
            reader.join()
            if (!disposed.get() && (status != 0 || !shutdownQueued.get())) {
                fail(InputMethodErrorCode.IoError, "Input method helper exited unexpectedly (status $status)")
            }
        } catch (_: CancellationException) {
            if (!disposed.get()) fail(InputMethodErrorCode.Unavailable, "Input method transport was cancelled")
        } catch (_: Exception) {
            fail(InputMethodErrorCode.IoError, "Unable to reap the input method helper")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (process.isAlive) {
                    process.destroyForcibly()
                    process.waitFor()
                }
                outgoing.cancel()
                clean { process.outputStream.close() }
                clean { process.inputStream.close() }
                clean { process.errorStream.close() }
                writer.cancelAndJoin()
                reader.cancelAndJoin()
                exit.cancelAndJoin()
                clean { resources.close() }
                accepting.set(false)
                incoming.close()
                ownerLease.complete()
                stopped.complete(Unit)
                lifetime.complete()
            }
        }
    }

    private fun readMessages() {
        try {
            val frames = FcitxFrameReader(Channels.newChannel(process.inputStream))
            while (!disposed.get()) {
                val body = frames.read() ?: break
                val message = FcitxWireCodec.decode(body)
                if (message is InputMethodMessage.Event) {
                    val availability = message.event as? InputMethodEvent.Availability
                    if (availability?.state == InputMethodAvailability.Unavailable) {
                        availability.error?.let { helperFailure.compareAndSet(null, it) }
                    }
                }
                val delivery = incoming.trySend(message)
                if (delivery.isFailure) {
                    if (!disposed.get()) fail(InputMethodErrorCode.Unavailable, "Input method message queue overflow")
                    return
                }
            }
            if (!disposed.get() && !shutdownQueued.get()) {
                fail(InputMethodErrorCode.IoError, "Input method helper closed its output unexpectedly")
            }
        } catch (error: FcitxProtocolException) {
            if (!disposed.get()) fail(error.code, error.message ?: "Invalid input method protocol")
        } catch (_: IOException) {
            if (!disposed.get()) fail(InputMethodErrorCode.IoError, "Input method helper output failed")
        } catch (_: Exception) {
            if (!disposed.get()) fail(InputMethodErrorCode.InvalidMessage, "Invalid input method helper output")
        }
    }

    private suspend fun writeRequests() {
        try {
            val frames = FcitxFrameWriter(Channels.newChannel(process.outputStream))
            for (body in outgoing) {
                frames.write(body)
                process.outputStream.flush()
            }
        } catch (_: CancellationException) {
            // Revocation intentionally discards queued requests, whose owners are already invalid.
        } catch (_: IOException) {
            if (!disposed.get()) fail(InputMethodErrorCode.IoError, "Input method helper input failed")
        } finally {
            clean { process.outputStream.close() }
        }
    }

    private fun fail(code: InputMethodErrorCode, message: String) {
        val next = InputMethodError(code, message)
        failure.updateAndGet { previous ->
            // EOF/process-exit observation must not obscure a malformed frame drained just after it.
            if (previous == null || (previous.code == InputMethodErrorCode.IoError &&
                    (code == InputMethodErrorCode.InvalidMessage || code == InputMethodErrorCode.UnsupportedVersion))) next else previous
        }
        accepting.set(false)
        outgoing.cancel()
        stopping.complete(Unit)
    }

    private inline fun clean(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            synchronized(this) {
                if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
            }
        }
    }

    companion object {
        /** Starts only the verified private prefix. Missing resources are a real startup failure. */
        suspend fun start(scope: CoroutineScope): FcitxProcessEngine {
            return start(scope, System.getenv())
        }

        internal suspend fun start(scope: CoroutineScope, inherited: Map<String, String>): FcitxProcessEngine {
            var environment: FcitxChildEnvironment? = null
            val builder = try {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    scope.coroutineContext.ensureActive()
                    val runtime = FcitxRuntime.locate()
                    val childEnvironment = FcitxChildEnvironment.create(runtime.prefix, inherited)
                    environment = childEnvironment
                    ProcessBuilder(runtime.executable.toString(), "--prefix", runtime.prefix.toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT).also { process ->
                            process.environment().apply { clear(); putAll(childEnvironment.variables) }
                        }
                }
            } catch (error: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) {
                    try { environment?.close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                }
                throw error
            }
            return startOwned(scope, builder, checkNotNull(environment))
        }

        /** Shared process-ownership boundary, also exercised with an external wire fixture. */
        internal suspend fun startOwned(
            scope: CoroutineScope,
            builder: ProcessBuilder,
            resources: AutoCloseable,
            shutdownTimeoutMillis: Long = 5_000,
        ): FcitxProcessEngine {
            var engine: FcitxProcessEngine? = null
            var process: Process? = null
            try {
                return withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    scope.coroutineContext.ensureActive()
                    val child = builder.start().also { process = it }
                    FcitxProcessEngine(scope, child, resources, shutdownTimeoutMillis).also { engine = it }
                }
            } catch (error: Throwable) {
                val started = engine
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        if (started == null) {
                            try {
                                process?.let { child ->
                                    if (child.isAlive) child.destroyForcibly()
                                    child.waitFor()
                                    child.outputStream.close()
                                    child.inputStream.close()
                                    child.errorStream.close()
                                }
                            } finally {
                                resources.close()
                            }
                        } else {
                            started.close()
                            started.awaitClosed()
                        }
                    } catch (cleanup: Exception) {
                        error.addSuppressed(cleanup)
                    }
                }
                throw error
            }
        }
    }
}

package uk.yurin.kons.pipewire

import androidx.compose.ui.unit.IntRect
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import uk.yurin.kons.capture.CaptureCursorMode
import uk.yurin.kons.capture.CaptureFrame
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureTarget
import uk.yurin.wlroots.RendererLostException

/** Start metadata uses logical coordinates; PipeWire's serial comes from the server registry. */
data class PipeWireCaptureStream(
    val nodeId: UInt,
    val serial: ULong,
    val source: CaptureSource,
    val logicalBounds: IntRect,
)

/** Owner-confined session. Closing a source or core closes the entire authorization exactly once. */
class PipeWireCaptureSession internal constructor(
    val handle: String,
    internal val generation: PipeWireProducerGeneration,
    internal val scope: CoroutineScope,
    private val onFinished: (PipeWireCaptureSession) -> Unit,
) : AutoCloseable {
    private val resources = ArrayList<AutoCloseable>()
    private val listeners = LinkedHashSet<(Throwable?) -> Unit>()
    var streams: List<PipeWireCaptureStream> = emptyList()
        internal set
    var closed: Boolean = false
        private set
    var failure: Throwable? = null
        private set

    internal fun own(resource: AutoCloseable) {
        if (closed) resource.close() else resources.add(resource)
    }

    fun onClosed(listener: (Throwable?) -> Unit): AutoCloseable {
        if (closed) listener(failure) else listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    override fun close() = finish(null)

    internal fun finish(cause: Throwable?) {
        if (closed) return
        closed = true
        var error = cause
        fun cleanup(action: () -> Unit) {
            try { action() } catch (failure: Throwable) {
                if (error == null) error = failure else if (error !== failure) error!!.addSuppressed(failure)
            }
        }
        for (index in resources.indices.reversed()) cleanup { resources[index].close() }
        resources.clear()
        scope.cancel()
        cleanup { onFinished(this) }
        failure = error
        val callbacks = listeners.toList()
        listeners.clear()
        for (listener in callbacks) cleanup { listener(failure) }
        failure = error
    }
}

/**
 * One lazy producer generation per shell session. A failed generation is retired, never retried by
 * the same Start; a later explicitly authorized Start may create the next single-flight generation.
 * All public calls, target operations and listener delivery belong to ownerScope's dispatcher.
 */
class PipeWireCaptureController(
    ownerScope: CoroutineScope,
    private val capture: CaptureService,
) : AutoCloseable {
    private val ownerContext: CoroutineContext = ownerScope.coroutineContext.minusKey(Job)
    private val lifetimeJob = SupervisorJob()
    private val scope = CoroutineScope(ownerContext + lifetimeJob)
    private val id = UUID.randomUUID().toString()
    private var nextStream = 0L
    private var current: PipeWireProducerGeneration? = null
    private var opening: Deferred<PipeWireProducerGeneration>? = null
    private val sessions = LinkedHashMap<String, PipeWireCaptureSession>()
    private val retiring = HashSet<PipeWireProducerGeneration>()
    private val teardown = LinkedHashSet<Deferred<Unit>>()
    private val stopped = CompletableDeferred<Unit>()
    private var shutdownFailure: Throwable? = null
    private var closed = false

    suspend fun start(
        sessionHandle: String,
        sources: List<CaptureSource>,
        cursorMode: CaptureCursorMode,
    ): PipeWireCaptureSession = withContext(ownerContext) {
        check(!closed) { "The PipeWire capture controller is closed" }
        require(sources.isNotEmpty() && sources.distinct().size == sources.size) { "Select distinct capture sources" }
        require(sessionHandle !in sessions) { "This capture session has already started" }
        for (source in sources) require(capture.inventory.value.sources.any { it.source == source }) { "The selected capture source disappeared" }
        // Readiness is infrastructure, not a timeout on the user's consent dialog.
        withTimeout(30_000) {
            val producer = producer()
            currentCoroutineContext().ensureActive()
            check(!closed && producer.usable) { "The PipeWire producer is unavailable" }
            val sessionScope = CoroutineScope(ownerContext + SupervisorJob(lifetimeJob))
            val session = PipeWireCaptureSession(sessionHandle, producer, sessionScope) {
                if (sessions[it.handle] === it) sessions.remove(it.handle)
            }
            sessions[sessionHandle] = session
            try {
                val streams = sources.map { source ->
                    val target = capture.createTarget(sessionScope, CaptureSelection.Source(source), cursorMode)
                    val owned = OwnedStream(session, source, target)
                    session.own(owned)
                    val snapshot = target.state.value.source ?: throw PipeWireException("The capture source is unavailable")
                    owned.native = producer.createStream("kons.capture.$id.${++nextStream}", snapshot.size.width, snapshot.size.height,
                        onTerminal = { error -> PipeWireAbi.postOwner(scope) { session.finish(error) } },
                        onActivity = { active -> PipeWireAbi.postOwner(scope) { owned.activity(active) } })
                    owned.observe()
                    owned
                }
                session.streams = streams.map { owned ->
                    val node = owned.native.ready.await()
                    val snapshot = owned.target.state.value.source ?: throw PipeWireException("The capture source disappeared while starting")
                    PipeWireCaptureStream(node.id, node.serial, owned.source, snapshot.logicalBounds)
                }
                check(!session.closed && producer.usable) { "Capture ended while starting" }
                session
            } catch (error: Throwable) {
                session.finish(error)
                throw error
            }
        }
    }

    private suspend fun producer(): PipeWireProducerGeneration {
        current?.takeIf { it.usable }?.let { return it }
        opening?.let { return it.await() }
        lateinit var pending: Deferred<PipeWireProducerGeneration>
        pending = scope.async(start = CoroutineStart.LAZY) {
            var generation: PipeWireProducerGeneration? = null
            try {
                val created = withContext(NonCancellable + Dispatchers.IO) {
                    PipeWireProducerGeneration.open(scope, ::generationFailed)
                }
                generation = created
                if (closed) throw CancellationException("The capture controller stopped while PipeWire was opening")
                withTimeout(30_000) { created.ready.await() }
                if (closed) throw CancellationException("The capture controller stopped while PipeWire was opening")
                created.checkUsable()
                current = created
                created
            } catch (error: Throwable) {
                generation?.let(::retire)
                throw error
            } finally {
                if (opening === pending) opening = null
            }
        }
        opening = pending
        pending.start()
        return pending.await()
    }

    private fun generationFailed(generation: PipeWireProducerGeneration, cause: Throwable) {
        val affected = sessions.values.filter { it.generation === generation }
        for (session in affected) session.finish(cause)
        if (current === generation) current = null
        retire(generation)
    }

    private fun retire(generation: PipeWireProducerGeneration) {
        if (!retiring.add(generation)) return
        generation.stop()
        lateinit var task: Deferred<Unit>
        task = scope.async(start = CoroutineStart.LAZY) {
            try {
                withContext(NonCancellable + Dispatchers.IO) { generation.destroy() }
            } catch (error: Throwable) {
                val previous = shutdownFailure
                if (previous == null) shutdownFailure = error else previous.addSuppressed(error)
            } finally {
                retiring.remove(generation)
                teardown.remove(task)
            }
        }
        teardown.add(task)
        task.start()
    }

    override fun close() {
        if (closed) return
        closed = true
        for (session in sessions.values.toList()) session.close()
        current?.let(::retire)
        current = null
        scope.launch {
            opening?.join()
            // Opening may have added its own teardown after close() invalidated it.
            while (teardown.isNotEmpty()) teardown.first().await()
            stopped.complete(Unit)
            lifetimeJob.complete()
        }
    }

    suspend fun closeAndJoin() {
        withContext(ownerContext) { close() }
        stopped.await()
        lifetimeJob.join()
        shutdownFailure?.let { throw it }
    }

    private inner class OwnedStream(
        private val session: PipeWireCaptureSession,
        val source: CaptureSource,
        val target: CaptureTarget,
    ) : AutoCloseable {
        lateinit var native: PipeWireProducerStream
        private var clock: Job? = null
        private var observation: Job? = null
        private var pending: AutoCloseable? = null
        private var inFlight = false
        private var frameGeneration = -1L
        private var firstFrame = true
        private var closed = false
        private val receiveFrame: (Result<CaptureFrame>) -> Unit = { result ->
            pending = null
            inFlight = false
            if (!closed && !session.closed) {
                result.fold(
                    onSuccess = { frame ->
                        firstFrame = false
                        native.writeFrame(frame, frameGeneration)
                    },
                    onFailure = { error ->
                        if (error is RendererLostException) throw error
                        session.finish(error)
                    },
                )
            }
        }

        fun observe() {
            observation = session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                target.state.collect { state ->
                    if (state.closed) session.finish(state.failure ?: PipeWireException("The shared capture source disappeared"))
                    else state.source?.let { source ->
                        try { native.resize(source.size.width, source.size.height) }
                        catch (error: Exception) { session.finish(error) }
                    }
                }
            }
        }

        fun activity(active: Boolean) {
            if (closed || session.closed) return
            if (!active) {
                clock?.cancel()
                clock = null
                pending?.close()
                pending = null
                inFlight = false
            } else if (clock == null) {
                clock = session.scope.launch {
                    var deadline = System.nanoTime()
                    while (isActive && !closed && !session.closed) {
                        try {
                            val requested = native.clockTick(!inFlight)
                            if (requested >= 0) {
                                frameGeneration = requested
                                inFlight = true
                                pending = target.requestFrame(afterNextRecording = firstFrame, callback = receiveFrame)
                            }
                        } catch (fatal: RendererLostException) {
                            throw fatal
                        } catch (error: Exception) {
                            session.finish(error)
                        }
                        deadline += FRAME_PERIOD_NANOS
                        val now = System.nanoTime()
                        if (deadline <= now) deadline = now + FRAME_PERIOD_NANOS
                        delay((deadline - now + 999_999) / 1_000_000)
                    }
                }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            clock?.cancel()
            observation?.cancel()
            pending?.close()
            pending = null
            inFlight = false
            target.close()
            if (::native.isInitialized) session.generation.removeStream(native)
        }
    }

    companion object {
        private const val FRAME_PERIOD_NANOS = 1_000_000_000L / 30
    }
}

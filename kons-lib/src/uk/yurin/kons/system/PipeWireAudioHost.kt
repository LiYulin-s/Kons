// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import uk.yurin.kons.scope.AudioControls
import uk.yurin.kons.scope.AudioState

internal fun interface AudioCommandRunner {
    suspend fun run(args: List<String>): Result<String>
}

internal class SystemWpctlRunner : AudioCommandRunner {
    override suspend fun run(args: List<String>): Result<String> = withContext(Dispatchers.IO) {
        var process: Process? = null
        try {
            process = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext Result.failure(IllegalStateException("Command timed out: ${args.joinToString(" ")}"))
            }
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            if (process.exitValue() == 0) {
                Result.success(output)
            } else {
                val msg = output.ifEmpty { "Exit code ${process.exitValue()}" }
                Result.failure(IllegalStateException(msg))
            }
        } catch (cancelled: CancellationException) {
            process?.destroyForcibly()
            throw cancelled
        } catch (error: Throwable) {
            process?.destroyForcibly()
            Result.failure(error)
        }
    }

    private companion object {
        const val COMMAND_TIMEOUT_SECONDS = 5L
    }
}

/**
 * Monitors PipeWire audio nodes via a single `pw-dump -m -N` event stream and
 * applies volume/mute/routing changes with `wpctl`.
 */
internal class PipeWireAudioHost(
    parentScope: CoroutineScope,
    private val commandRunner: AudioCommandRunner = SystemWpctlRunner(),
    private val dumpProcessFactory: () -> Process = {
        ProcessBuilder("pw-dump", "-m", "-N")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    },
    private val enableMonitor: Boolean = true,
) : AudioControls, AutoCloseable {
    private val logger = LoggerFactory.getLogger(PipeWireAudioHost::class.java)
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + job)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val stopped = CompletableDeferred<Unit>()
    private val parser = PipeWireGraphParser()

    private val _state = MutableStateFlow(AudioState())
    override val state: StateFlow<AudioState> = _state.asStateFlow()

    @Volatile
    private var monitorProcess: Process? = null

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        if (!enableMonitor) {
            stopped.complete(Unit)
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                runMonitorLoop()
            } finally {
                stopped.complete(Unit)
            }
        }
    }

    private suspend fun runMonitorLoop() {
        var backoffMs = INITIAL_RESTART_DELAY_MS
        while (!closed.get()) {
            val process = try {
                dumpProcessFactory()
            } catch (error: IOException) {
                _state.value = AudioState(
                    available = false,
                    errorMessage = error.message ?: "pw-dump unavailable",
                )
                return
            } catch (error: Throwable) {
                logger.debug("Failed to launch pw-dump monitor", error)
                _state.value = AudioState(available = false, errorMessage = error.message)
                return
            }

            monitorProcess = process
            if (closed.get()) {
                process.destroyForcibly()
                return
            }

            val frameBuffer = JsonArrayFrameBuffer()
            parser.reset()
            val buffer = CharArray(8192)
            var receivedFrame = false
            try {
                InputStreamReader(process.inputStream, Charsets.UTF_8).use { reader ->
                    while (!closed.get()) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        val frames = frameBuffer.appendChunk(String(buffer, 0, read))
                        for (frame in frames) {
                            parser.applyFrame(frame)?.let { nextState ->
                                _state.value = nextState
                                receivedFrame = true
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                process.destroyForcibly()
                throw cancelled
            } catch (error: Throwable) {
                if (!closed.get()) {
                    logger.debug("pw-dump reader interrupted: {}", error.message)
                }
            } finally {
                monitorProcess = null
                runCatching { process.destroyForcibly() }
            }

            if (closed.get()) return
            if (!receivedFrame) {
                val exit = runCatching { process.waitFor(200, TimeUnit.MILLISECONDS); process.exitValue() }.getOrNull()
                _state.value = _state.value.copy(
                    available = false,
                    errorMessage = if (exit == 127) "pw-dump not found" else "PipeWire monitor disconnected",
                )
                if (exit == 127) return
            } else {
                backoffMs = INITIAL_RESTART_DELAY_MS
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_RESTART_DELAY_MS)
        }
    }

    /** Intended for deterministic unit tests supplying a raw `pw-dump` JSON array. */
    internal fun applyRawDumpForTest(frameJson: String) {
        parser.applyFrame(frameJson)?.let { _state.value = it }
    }

    override suspend fun setOutputVolume(volume: Float): String? {
        val target = _state.value.defaultSinkId?.toString() ?: DEFAULT_SINK_ALIAS
        val clamped = volume.coerceIn(0f, MAX_OUTPUT_VOLUME)
        return runWpctl("wpctl", "set-volume", target, formatVolume(clamped))
    }

    override suspend fun adjustOutputVolume(delta: Float): String? {
        val current = _state.value.outputVolume
        val next = (current + delta).coerceIn(0f, MAX_OUTPUT_VOLUME)
        return setOutputVolume(next)
    }

    override suspend fun setOutputMuted(muted: Boolean): String? {
        val target = _state.value.defaultSinkId?.toString() ?: DEFAULT_SINK_ALIAS
        return runWpctl("wpctl", "set-mute", target, if (muted) "1" else "0")
    }

    override suspend fun toggleOutputMute(): String? {
        val target = _state.value.defaultSinkId?.toString() ?: DEFAULT_SINK_ALIAS
        return runWpctl("wpctl", "set-mute", target, "toggle")
    }

    override suspend fun setDefaultSink(id: Int): String? =
        runWpctl("wpctl", "set-default", id.toString())

    override suspend fun setInputVolume(volume: Float): String? {
        val target = _state.value.defaultSourceId?.toString() ?: DEFAULT_SOURCE_ALIAS
        val clamped = volume.coerceIn(0f, MAX_INPUT_VOLUME)
        return runWpctl("wpctl", "set-volume", target, formatVolume(clamped))
    }

    override suspend fun setInputMuted(muted: Boolean): String? {
        val target = _state.value.defaultSourceId?.toString() ?: DEFAULT_SOURCE_ALIAS
        return runWpctl("wpctl", "set-mute", target, if (muted) "1" else "0")
    }

    override suspend fun setDefaultSource(id: Int): String? =
        runWpctl("wpctl", "set-default", id.toString())

    override suspend fun setCardProfile(cardId: Int, profileIndex: Int): String? =
        runWpctl("wpctl", "set-profile", cardId.toString(), profileIndex.toString())

    private suspend fun runWpctl(vararg args: String): String? {
        val result = commandRunner.run(args.toList())
        return result.exceptionOrNull()?.let { err ->
            if (err is CancellationException) throw err
            err.message ?: "wpctl command failed"
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { monitorProcess?.destroyForcibly() }
        job.cancel()
    }

    suspend fun awaitClosed() {
        job.join()
        if (started.get()) stopped.await()
    }

    private companion object {
        const val MAX_OUTPUT_VOLUME = 1.5f
        const val MAX_INPUT_VOLUME = 1.0f
        const val DEFAULT_SINK_ALIAS = "@DEFAULT_AUDIO_SINK@"
        const val DEFAULT_SOURCE_ALIAS = "@DEFAULT_AUDIO_SOURCE@"
        const val INITIAL_RESTART_DELAY_MS = 1_000L
        const val MAX_RESTART_DELAY_MS = 10_000L

        fun formatVolume(volume: Float): String = String.format(Locale.US, "%.3f", volume)
    }
}

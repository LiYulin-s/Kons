package uk.yurin.kons.pipewire

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Run only against the smoke runner's private PipeWire + wireplumber(policy) environment. */
@EnabledIfEnvironmentVariable(named = "KONS_PIPEWIRE_NATIVE_TEST", matches = "1")
class PipeWireProducerTest {
    @Test
    fun startResolvesPausedAndServerSerialWithoutAnyConsumerOrBuffers() = runBlocking {
        withProducer { producer ->
            val streaming = AtomicInteger()
            val terminal = CompletableDeferred<Throwable>()
            val stream = producer.createStream("kons.test.no-consumer.${UUID.randomUUID()}", 96, 64,
                onTerminal = { terminal.complete(it) }, onActivity = { if (it) streaming.incrementAndGet() })
            try {
                val node = withTimeout(30_000) { stream.ready.await() }
                assertNotEquals(UInt.MAX_VALUE, node.id)
                assertTrue(node.serial > 0uL)
                assertEquals(0, streaming.get(), "No consumer must be needed to return a usable node")
                assertFalse(terminal.isCompleted)
                assertEquals(-1L, stream.clockTick(allowCapture = true), "A paused source must not request GPU capture")
            } finally { producer.removeStream(stream) }
        }
    }

    @Test
    fun simultaneousSourcesHaveDistinctRealNodesAndClosingLastStreamKeepsProducerUsable() = runBlocking {
        withProducer { producer ->
            val terminal = CompletableDeferred<Throwable>()
            fun stream(suffix: String) = producer.createStream("kons.test.$suffix.${UUID.randomUUID()}", 80, 48,
                onTerminal = { terminal.complete(it) }, onActivity = {})
            val first = stream("first")
            val second = stream("second")
            try {
                val one = withTimeout(30_000) { first.ready.await() }
                val two = withTimeout(30_000) { second.ready.await() }
                assertNotEquals(one.id, two.id)
                assertNotEquals(one.serial, two.serial)
                producer.removeStream(first)
                producer.removeStream(second)
                assertTrue(producer.usable)
                val next = stream("next")
                try {
                    val three = withTimeout(30_000) { next.ready.await() }
                    assertTrue(three.serial > maxOf(one.serial, two.serial), "Serial authority must come from this server generation")
                    assertTrue(producer.usable)
                    assertFalse(terminal.isCompleted, "No consumer-less source may fail")
                } finally { producer.removeStream(next) }
            } finally {
                producer.removeStream(first)
                producer.removeStream(second)
            }
        }
    }

    private suspend fun withProducer(operation: suspend (PipeWireProducerGeneration) -> Unit) {
        val runtime = System.getenv("PIPEWIRE_RUNTIME_DIR")
            ?: error("KONS_PIPEWIRE_NATIVE_TEST requires the isolated PIPEWIRE_RUNTIME_DIR")
        val socket = System.getenv("PIPEWIRE_REMOTE")?.let { Path.of(it) } ?: Path.of("pipewire-0")
        val path = if (socket.isAbsolute) socket else Path.of(runtime).resolve(socket)
        check(Files.exists(path)) { "The private PipeWire socket does not exist: $path" }
        val dispatcher = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "pipewire-test-owner") }.asCoroutineDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        var producer: PipeWireProducerGeneration? = null
        try {
            val opened = withContext(Dispatchers.IO) { PipeWireProducerGeneration.open(scope) { _, _ -> } }
            producer = opened
            withTimeout(30_000) { opened.ready.await() }
            withContext(dispatcher) { operation(opened) }
        } finally {
            producer?.let { opened ->
                opened.stop()
                withContext(Dispatchers.IO) { opened.destroy() }
            }
            scope.cancel()
            dispatcher.close()
        }
    }
}

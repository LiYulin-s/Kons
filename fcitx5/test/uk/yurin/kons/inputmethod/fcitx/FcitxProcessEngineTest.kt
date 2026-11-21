// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readLines
import kotlin.system.exitProcess
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodEngine
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodEvent
import uk.yurin.kons.inputmethod.InputMethodMessage
import uk.yurin.kons.inputmethod.InputMethodRequest
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.TargetInputMethodOperation

@Timeout(30)
class FcitxProcessEngineTest {
    @TempDir lateinit var directory: Path
    private val target = InputTargetToken(2, 7)

    @Test
    fun oneConsumerObservesEditsCandidatesAcknowledgementThenIndependentForwardInOrder() = runBlocking {
        val owner = SupervisorJob()
        val cleaned = AtomicInteger()
        val engine = startFixture(owner, "ordered", cleaned)
        val observed = Channel<InputMethodMessage>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { engine.messages.collect { observed.send(it) } }
        try {
            engine.send(InputMethodRequest(51, InputTargetToken.Global, GlobalInputMethodOperation.Hello))
            assertEquals(51L, assertIs<InputMethodMessage.Reply>(observed.receive()).requestId)
            engine.send(InputMethodRequest(52, target, TargetInputMethodOperation.CreateContext("fixture")))
            assertEquals(52L, assertIs<InputMethodMessage.Reply>(observed.receive()).requestId)
            engine.send(InputMethodRequest(53, target, testKey()))
            val edit = assertIs<InputMethodMessage.Event>(observed.receive())
            assertEquals(53L, edit.requestId)
            assertEquals(target, edit.target)
            assertEquals("你好", assertIs<InputMethodEvent.Edit>(edit.event).commit!!.text)
            val candidates = assertIs<InputMethodMessage.Event>(observed.receive())
            assertIs<InputMethodEvent.Candidates>(candidates.event)
            val reply = assertIs<InputMethodMessage.Reply>(observed.receive())
            assertEquals(53L, reply.requestId)
            assertTrue(assertIs<InputMethodValue.Key>(assertIs<InputMethodResult.Success>(reply.result).value).consumed)
            val forward = assertIs<InputMethodMessage.Event>(observed.receive())
            assertNull(forward.requestId)
            assertIs<InputMethodEvent.ForwardKey>(forward.event)
            engine.send(InputMethodRequest(54, InputTargetToken.Global, GlobalInputMethodOperation.Shutdown))
            assertEquals(54L, assertIs<InputMethodMessage.Reply>(observed.receive()).requestId)
            withTimeout(5_000) { engine.awaitClosed(); collector.join() }
            assertEquals(listOf("hello:51", "create-context:52", "key:53", "shutdown:54"), directory.resolve("requests").readLines())
            assertEquals(1, cleaned.get())
            assertChildReaped()
        } finally {
            engine.close()
            engine.awaitClosed()
            collector.cancelAndJoin()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun aSecondCollectorIsRejectedWithoutStealingOrClosingTheFirst() = runBlocking {
        val owner = SupervisorJob()
        val engine = startFixture(owner, "ordered")
        val observed = Channel<InputMethodMessage>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { engine.messages.collect { observed.send(it) } }
        try {
            assertFailsWith<IllegalStateException> { engine.messages.first() }
            engine.send(InputMethodRequest(11, InputTargetToken.Global, GlobalInputMethodOperation.Hello))
            assertEquals(11L, assertIs<InputMethodMessage.Reply>(observed.receive()).requestId)
        } finally {
            engine.close()
            withTimeout(5_000) { engine.awaitClosed() }
            collector.cancelAndJoin()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun malformedUtf8AndTruncatedEofProduceUnavailableAndNeverInventAReply() = runBlocking {
        for ((index, mode) in listOf("invalid-utf8", "truncated", "bad-version").withIndex()) {
            val root = Files.createDirectory(directory.resolve(index.toString()))
            val owner = SupervisorJob()
            val engine = startFixture(owner, mode, root = root)
            try {
                engine.send(InputMethodRequest(9, InputTargetToken.Global, GlobalInputMethodOperation.Hello))
                val messages = withTimeout(5_000) { engine.messages.toList() }
                assertFalse(messages.any { it is InputMethodMessage.Reply })
                val availability = assertIs<InputMethodEvent.Availability>(assertIs<InputMethodMessage.Event>(messages.last()).event)
                assertEquals(InputMethodAvailability.Unavailable, availability.state)
                assertEquals(if (mode == "bad-version") InputMethodErrorCode.UnsupportedVersion else InputMethodErrorCode.InvalidMessage, availability.error!!.code)
                withTimeout(5_000) { engine.awaitClosed() }
                assertChildReaped(root)
            } finally {
                engine.close()
                engine.awaitClosed()
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun cleanUnexpectedEofStillMeansUnavailableRatherThanSuccessfulPendingInput() = runBlocking {
        val owner = SupervisorJob()
        val engine = startFixture(owner, "exit")
        try {
            engine.send(InputMethodRequest(91, target, testKey()))
            val messages = withTimeout(5_000) { engine.messages.toList() }
            assertFalse(messages.any { it is InputMethodMessage.Reply })
            assertEquals(InputMethodAvailability.Unavailable, assertIs<InputMethodEvent.Availability>(assertIs<InputMethodMessage.Event>(messages.last()).event).state)
            withTimeout(5_000) { engine.awaitClosed() }
            assertChildReaped()
        } finally {
            engine.close()
            engine.awaitClosed()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun closeWithoutShutdownUsesOnlyEofAndCleansOnceWithoutInventingIds() = runBlocking<Unit> {
        val owner = SupervisorJob()
        val cleaned = AtomicInteger()
        val engine = startFixture(owner, "ordered", cleaned)
        try {
            engine.send(InputMethodRequest(72, InputTargetToken.Global, GlobalInputMethodOperation.Hello))
            awaitRequest("hello:72")
            repeat(3) { engine.close() }
            withTimeout(5_000) { engine.awaitClosed() }
            assertEquals(listOf("hello:72", "eof"), directory.resolve("requests").readLines())
            assertEquals(1, cleaned.get())
            assertChildReaped()
            assertFailsWith<IllegalStateException> { engine.send(InputMethodRequest(73, target, testKey())) }
        } finally {
            engine.close()
            engine.awaitClosed()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun shutdownDeadlineTerminatesOnlyTheOwnedChildAndReportsTheFault() = runBlocking {
        val owner = SupervisorJob()
        val engine = startFixture(owner, "shutdown-hang", shutdownTimeoutMillis = 1_000)
        try {
            awaitPid()
            engine.send(InputMethodRequest(19, InputTargetToken.Global, GlobalInputMethodOperation.Shutdown))
            val messages = withTimeout(5_000) { engine.messages.toList() }
            assertEquals(19L, assertIs<InputMethodMessage.Reply>(messages.first()).requestId)
            assertEquals(InputMethodAvailability.Unavailable, assertIs<InputMethodEvent.Availability>(assertIs<InputMethodMessage.Event>(messages.last()).event).state)
            withTimeout(5_000) { engine.awaitClosed() }
            assertChildReaped()
            assertTrue(ProcessHandle.current().isAlive)
        } finally {
            engine.close()
            engine.awaitClosed()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun collectorCancellationReapsTheChildEvenWhenItNeverReadsInput() = runBlocking {
        val owner = SupervisorJob()
        val cleaned = AtomicInteger()
        val engine = startFixture(owner, "ignore-stdin", cleaned, shutdownTimeoutMillis = 100)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { engine.messages.collect { } }
        try {
            awaitPid()
            val requests = List(600) { index -> async(Dispatchers.IO) {
                runCatching { engine.send(InputMethodRequest(index.toLong(), target, TargetInputMethodOperation.CreateContext("x".repeat(16_384)))) }
            } }
            collector.cancelAndJoin()
            withTimeout(5_000) {
                requests.forEach { it.await() }
                engine.awaitClosed()
            }
            assertEquals(1, cleaned.get())
            assertChildReaped()
        } finally {
            engine.close()
            engine.awaitClosed()
            collector.cancelAndJoin()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun parentCancellationClosesAnUncollectedEngineAndUnblocksItsIo() = runBlocking {
        val owner = SupervisorJob()
        val engine = startFixture(owner, "ignore-stdin", shutdownTimeoutMillis = 100)
        awaitPid()
        owner.cancel()
        withTimeout(5_000) { engine.awaitClosed(); owner.join() }
        assertChildReaped()
    }

    @Test
    fun boundedDeliveryOverflowFailsVisiblyWithoutDroppingTheHeadAndContinuing() = runBlocking {
        val owner = SupervisorJob()
        val engine = startFixture(owner, "spam")
        try {
            withTimeout(5_000) { engine.awaitClosed() }
            val messages = engine.messages.toList()
            assertEquals(257, messages.size)
            assertEquals("0", assertIs<InputMethodEvent.InputMethodChanged>(assertIs<InputMethodMessage.Event>(messages.first()).event).id)
            assertEquals(InputMethodAvailability.Unavailable, assertIs<InputMethodEvent.Availability>(assertIs<InputMethodMessage.Event>(messages.last()).event).state)
            assertChildReaped()
        } finally {
            engine.close()
            engine.awaitClosed()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun failedOrAlreadyCancelledStartStillReleasesItsOwnedResources() = runBlocking {
        val owner = SupervisorJob()
        val cleaned = AtomicInteger()
        assertFailsWith<IOException> {
            FcitxProcessEngine.startOwned(CoroutineScope(owner + Dispatchers.IO), ProcessBuilder(directory.resolve("missing-helper").toString()), AutoCloseable { cleaned.incrementAndGet() })
        }
        assertEquals(1, cleaned.get())
        owner.cancelAndJoin()
        assertFailsWith<CancellationException> {
            FcitxProcessEngine.startOwned(CoroutineScope(owner + Dispatchers.IO), fixtureBuilder("ordered", directory), AutoCloseable { cleaned.incrementAndGet() })
        }
        assertEquals(2, cleaned.get())
        assertFalse(Files.exists(directory.resolve("pid")))
    }

    private suspend fun startFixture(
        owner: Job,
        mode: String,
        cleaned: AtomicInteger = AtomicInteger(),
        root: Path = directory,
        shutdownTimeoutMillis: Long = 5_000,
    ): FcitxProcessEngine = FcitxProcessEngine.startOwned(
        CoroutineScope(owner + Dispatchers.IO), fixtureBuilder(mode, root), AutoCloseable { cleaned.incrementAndGet() }, shutdownTimeoutMillis,
    )

    private suspend fun awaitRequest(request: String) = withTimeout(5_000) {
        while (!Files.exists(directory.resolve("requests")) || request !in directory.resolve("requests").readLines()) delay(5)
    }

    private suspend fun awaitPid() = withTimeout(5_000) {
        while (!Files.exists(directory.resolve("pid"))) delay(5)
    }

    private fun assertChildReaped(root: Path = directory) {
        val pid = Files.readString(root.resolve("pid")).toLong()
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the engine must reap its child before awaitClosed returns")
    }
}

private fun fixtureBuilder(mode: String, root: Path): ProcessBuilder {
    val classpath = listOf(
        FcitxWireProcessFixture::class.java, FcitxFrameReader::class.java, InputMethodEngine::class.java,
        Unit::class.java, Json::class.java, KSerializer::class.java, Job::class.java,
    ).map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(System.getProperty("path.separator"))
    return ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin/java").toString(), "-cp", classpath,
        FcitxWireProcessFixture::class.java.name, mode, root.toString(),
    ).redirectError(ProcessBuilder.Redirect.INHERIT)
}

/** An external protocol peer, not an input-method implementation or a production fallback. */
internal object FcitxWireProcessFixture {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val mode = arguments[0]
        val root = Path.of(arguments[1])
        Files.writeString(root.resolve("pid"), ProcessHandle.current().pid().toString())
        val writer = FcitxFrameWriter(Channels.newChannel(System.out))
        fun record(value: String) { Files.writeString(root.resolve("requests"), "$value\n", CREATE, APPEND) }
        fun write(kind: String, type: String, payload: String, id: Long?, target: InputTargetToken) {
            writer.write(wireMessage(kind, type, payload, id, target))
        }
        if (mode == "ignore-stdin") {
            Thread.sleep(Long.MAX_VALUE)
            return
        }
        if (mode == "spam") {
            repeat(600) { index -> write("event", "input-method-changed", """{"id":"$index","name":"fixture"}""", null, InputTargetToken.Global) }
            Thread.sleep(Long.MAX_VALUE)
            return
        }
        val reader = FcitxFrameReader(Channels.newChannel(System.`in`))
        while (true) {
            val body = reader.read() ?: run { record("eof"); return }
            val request = Json.parseToJsonElement(body.decodeToString()).jsonObject
            val type = request.getValue("type").jsonPrimitive.content
            val id = request.getValue("requestId").jsonPrimitive.long
            val target = InputTargetToken(request.getValue("contextId").jsonPrimitive.long, request.getValue("focusGeneration").jsonPrimitive.long)
            record("$type:$id")
            when (mode) {
                "truncated" -> {
                    System.out.write(ByteBuffer.allocate(4).putInt(100).array())
                    System.out.write('{'.code)
                    System.out.flush()
                    return
                }
                "invalid-utf8" -> {
                    writer.write(byteArrayOf(0xc0.toByte(), 0xaf.toByte()))
                    return
                }
                "bad-version" -> {
                    writer.write(wireMessage("reply", "hello", "{}", id, target).decodeToString().replace("\"version\":1", "\"version\":2").toByteArray())
                    return
                }
                "exit" -> exitProcess(7)
            }
            when (type) {
                "hello" -> write("reply", type, """{"version":1,"pin":"$FCITX_SOURCE_PIN","state":"Ready"}""", id, target)
                "shutdown" -> {
                    write("reply", type, "{}", id, target)
                    if (mode == "shutdown-hang") Thread.sleep(Long.MAX_VALUE)
                    return
                }
                "key" -> {
                    write("event", "edit", """{"surroundingRevision":null,"commit":{"text":"你好"}}""", id, target)
                    write("event", "candidates", testCandidates(), id, target)
                    write("reply", type, """{"consumed":true}""", id, target)
                    write("event", "forward-key", """{"keysym":97,"states":0,"pressed":true,"timeMillis":19}""", null, target)
                }
                else -> write("reply", type, "{}", id, target)
            }
        }
    }
}

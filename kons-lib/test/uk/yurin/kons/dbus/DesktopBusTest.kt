package uk.yurin.kons.dbus

import java.io.StringReader
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.freedesktop.dbus.FileDescriptor
import org.freedesktop.dbus.types.UInt32
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import uk.yurin.kons.portal.support.PortalFdTransfer
import uk.yurin.kons.portal.support.PortalWireMessage
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.support.PrivatePortalClients

/** All calls originate in another process, using Python/libdbus rather than this bridge. */
class DesktopBusTest {
    @Test
    fun receivedMemfdSurvivesSenderCloseAndSuspensionThenIsReleasedAfterReply() = desktopBusTest {
        val contents = "independent sender\u0000有 空格\n".repeat(32)
        val expected = contents.toByteArray(Charsets.UTF_8)
        val entered = CompletableDeferred<Path>()
        val read = CompletableDeferred<Unit>()
        export(DbusMethod(
            name = "ReadAfterSenderCloses",
            inputSignature = "h",
            outputSignature = "u",
            inputNames = listOf("file"),
            outputNames = listOf("byte_count"),
        ) { call ->
            assertEquals(clients.stranger.uniqueName, call.sender)
            assertEquals("h", call.signature)
            val descriptor = assertIs<FileDescriptor>(call.values.single())
            val path = Path.of("/proc/self/fd/${descriptor.intFileDescriptor}")
            entered.complete(path)
            read.await()
            // Opening procfs duplicates the borrowed descriptor for this read only. Closing
            // that stream must not close the original descriptor owned by DesktopBus.
            val actual = withContext(Dispatchers.IO) { Files.readAllBytes(path) }
            assertContentEquals(expected, actual)
            DbusReply("u", listOf(UInt32(actual.size.toLong())))
        })
        assertDescriptorMethodIntrospection("ReadAfterSenderCloses")
        val transfer = sendMemfd("ReadAfterSenderCloses", contents)
        transfer.senderClosed.await()
        val descriptorPath = entered.await()
        assertTrue(descriptorPath in descriptorPaths(transfer.name))
        assertFalse(transfer.reply.isCompleted)
        withTimeout(5.seconds) { peerBarrier() }
        assertFalse(transfer.reply.isCompleted, "An unrelated call cannot complete the suspended read")
        read.complete(Unit)
        val reply = transfer.reply.await()
        assertEquals("u", reply.signature)
        assertEquals(expected.size, reply.values.single().jsonPrimitive.int)
        awaitDescriptorRelease(transfer)
        assertOneReply(transfer)
    }

    @Test
    fun cancellingSuspendedHandlerReleasesReceivedMemfdAndReturnsOneWireError() = desktopBusTest {
        val entered = CompletableDeferred<Path>()
        val leftHandler = CompletableDeferred<Unit>()
        export(DbusMethod("WaitForCancellation", "h", "u") { call ->
            val descriptor = assertIs<FileDescriptor>(call.values.single())
            entered.complete(Path.of("/proc/self/fd/${descriptor.intFileDescriptor}"))
            try {
                awaitCancellation()
            } finally {
                leftHandler.complete(Unit)
            }
        })
        val transfer = sendMemfd("WaitForCancellation", "cancelled while suspended")
        transfer.senderClosed.await()
        assertTrue(entered.await() in descriptorPaths(transfer.name))
        owner.coroutineContext.job.cancelAndJoin()
        leftHandler.await()
        assertIs<DbusFailure>(runCatching { transfer.reply.await() }.exceptionOrNull())
        awaitDescriptorRelease(transfer)
        assertOneReply(transfer)
    }

    @Test
    fun cancellingQueuedHandlerBeforeItStartsStillReleasesReceivedMemfd() = desktopBusTest {
        val dispatcher = PausedCallDispatcher()
        val lifetime = SupervisorJob()
        val entered = AtomicBoolean()
        export(DbusMethod("NeverStarted", "h", "u") {
            entered.set(true)
            error("The cancelled queued method must never execute")
        }, dispatcher + lifetime)
        try {
            val transfer = sendMemfd("NeverStarted", "cancelled before dispatch")
            transfer.senderClosed.await()
            // dispatch() is an actual bridge acceptance barrier, not a delay or a local call.
            dispatcher.enqueued.await()
            assertFalse(entered.get())
            assertTrue(descriptorPaths(transfer.name).isNotEmpty())
            lifetime.cancel()
            dispatcher.drain()
            lifetime.join()
            assertFalse(entered.get())
            assertIs<DbusFailure>(runCatching { transfer.reply.await() }.exceptionOrNull())
            awaitDescriptorRelease(transfer)
            assertOneReply(transfer)
        } finally {
            withContext(NonCancellable) {
                lifetime.cancel()
                dispatcher.drain()
                lifetime.join()
            }
        }
    }
}

private class PausedCallDispatcher : CoroutineDispatcher() {
    private val queued = ConcurrentLinkedQueue<Runnable>()
    val enqueued = CompletableDeferred<Unit>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queued.add(block)
        enqueued.complete(Unit)
    }

    fun drain() {
        while (true) (queued.poll() ?: return).run()
    }
}

private class DesktopBusFixture private constructor(
    private val bus: PrivatePortalBus,
    val clients: PrivatePortalClients,
    private val connection: DesktopBus,
    private val dispatcher: kotlinx.coroutines.ExecutorCoroutineDispatcher,
) {
    val owner = CoroutineScope(dispatcher + SupervisorJob())

    fun export(method: DbusMethod, context: CoroutineContext = owner.coroutineContext) {
        bus.own(connection.export(ObjectPath, context, listOf(DbusInterface(InterfaceName, listOf(method)))))
    }

    fun sendMemfd(member: String, contents: String): PortalFdTransfer =
        clients.sendMemfd(connection.uniqueName, ObjectPath, InterfaceName, member, contents)

    private suspend fun externalCall(
        interfaceName: String,
        member: String,
        destination: String = connection.uniqueName,
        path: String = ObjectPath,
    ): PortalWireMessage = clients.stranger.command("call") {
        put("destination", destination)
        put("path", path)
        put("interface", interfaceName)
        put("member", member)
        put("signature", "")
        put("args", buildJsonArray {})
    }.await()

    suspend fun peerBarrier() {
        assertEquals("", externalCall("org.freedesktop.DBus.Peer", "Ping").signature)
    }

    suspend fun awaitDescriptorRelease(transfer: PortalFdTransfer) {
        withTimeout(5.seconds) {
            while (descriptorPaths(transfer.name).isNotEmpty()) {
                // Keep making real exchanges through the same reader, including when its
                // exported handler context has been cancelled. No persistence sleeps.
                connection.call(BusName, BusPath, BusName, "GetId").use { assertEquals("s", it.signature) }
            }
        }
        assertTrue(descriptorPaths(transfer.name).isEmpty(), "The bridge retained a received memfd")
    }

    suspend fun assertOneReply(transfer: PortalFdTransfer) {
        assertEquals("s", externalCall(BusName, "GetId", BusName, BusPath).signature)
        assertEquals(1, clients.replyCount(transfer.requestId))
    }

    suspend fun assertDescriptorMethodIntrospection(member: String) {
        val reply = externalCall("org.freedesktop.DBus.Introspectable", "Introspect")
        assertEquals("s", reply.signature)
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(reply.values.single().jsonPrimitive.content)))
        val methods = document.getElementsByTagName("method")
        val method = (0 until methods.length).map { methods.item(it) as Element }
            .single { it.getAttribute("name") == member }
        val arguments = method.getElementsByTagName("arg")
        val attributes = (0 until arguments.length).map { index ->
            val argument = arguments.item(index) as Element
            listOf(argument.getAttribute("name"), argument.getAttribute("type"), argument.getAttribute("direction"))
        }
        assertEquals(listOf(listOf("file", "h", "in"), listOf("byte_count", "u", "out")), attributes)
    }

    suspend fun close() {
        var failure: Throwable? = null
        suspend fun clean(action: suspend () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        clean { owner.coroutineContext.job.cancelAndJoin() }
        clean { withContext(Dispatchers.IO) { bus.close() } }
        clean { dispatcher.close() }
        failure?.let { throw it }
    }

    companion object {
        suspend fun open(): DesktopBusFixture {
            val bus = PrivatePortalBus.start()
            val dispatcher = Executors.newSingleThreadExecutor { task -> Thread(task, "desktop-bus-test-owner") }
                .asCoroutineDispatcher()
            try {
                val connection = withContext(Dispatchers.IO) { bus.connect() }
                assertTrue(connection.fileDescriptorsSupported, "The junixsocket transport must negotiate Unix FDs")
                return DesktopBusFixture(bus, PrivatePortalClients.start(bus), connection, dispatcher)
            } catch (error: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { bus.close() }.exceptionOrNull()?.let(error::addSuppressed)
                    runCatching { dispatcher.close() }.exceptionOrNull()?.let(error::addSuppressed)
                }
                throw error
            }
        }
    }
}

private fun descriptorPaths(name: String): List<Path> = Files.list(Path.of("/proc/self/fd")).use { descriptors ->
    descriptors.filter { descriptor ->
        try {
            Files.readSymbolicLink(descriptor).toString().endsWith("memfd:$name (deleted)")
        } catch (_: NoSuchFileException) {
            false
        }
    }.toList()
}

private fun desktopBusTest(block: suspend DesktopBusFixture.() -> Unit) = runBlocking {
    val fixture = DesktopBusFixture.open()
    var failure: Throwable? = null
    try {
        withTimeout(30.seconds) { fixture.block() }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        withContext(NonCancellable) {
            try {
                fixture.close()
            } catch (cleanup: Throwable) {
                if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
            }
        }
    }
}

private const val ObjectPath = "/uk/yurin/kons/DbusTest"
private const val InterfaceName = "uk.yurin.kons.DbusTest"
private const val BusName = "org.freedesktop.DBus"
private const val BusPath = "/org/freedesktop/DBus"

package uk.yurin.kons.notification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.support.PrivatePortalClients

class DbusNotificationServiceTest {
    @Test
    fun externalClientReceivesLegacyRepliesAndOrderedSignalsBeforeShutdown() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { owner ->
            val scope = CoroutineScope(owner + SupervisorJob())
            try {
                PrivatePortalBus.start().use { bus ->
                    val host = NotificationHost(scope)
                    val attempts = AtomicInteger()
                    val service = DbusNotificationService(host, scope) {
                        attempts.incrementAndGet()
                        DesktopBus.connect(bus.address)
                    }
                    try {
                        val starts = List(8) { async { service.start() } }.awaitAll()
                        assertTrue(starts.all { it.isSuccess })
                        assertEquals(1, attempts.get())
                        LegacyNotificationClient.start(bus).use { client ->
                            val protocol = withTimeout(30_000L) { client.ready.await() }
                            val capabilities = protocol.getValue("capabilities").jsonObject
                            assertEquals("as", capabilities.getValue("signature").jsonPrimitive.content)
                            assertEquals(
                                DbusNotificationService.CAPABILITIES,
                                capabilities.getValue("values").jsonArray.single().jsonArray.map { it.jsonPrimitive.content },
                            )
                            val info = protocol.getValue("information").jsonObject
                            assertEquals("ssss", info.getValue("signature").jsonPrimitive.content)
                            assertEquals(listOf("Kons", "yurin", "1.0", "1.2"), info.getValue("values").jsonArray.map { it.jsonPrimitive.content })
                            assertEquals("org.freedesktop.DBus.Error.InvalidArgs", protocol.getValue("invalid_error").jsonPrimitive.content)
                            assertLegacyIntrospection(protocol.getValue("introspection").jsonPrimitive.content)
                            val notification = protocol.getValue("notification").jsonObject
                            val replacement = protocol.getValue("replacement").jsonObject
                            assertEquals("u", notification.getValue("signature").jsonPrimitive.content)
                            assertEquals("u", replacement.getValue("signature").jsonPrimitive.content)
                            val id = notification.getValue("values").jsonArray.single().jsonPrimitive.int.toUInt()
                            assertEquals(id, replacement.getValue("values").jsonArray.single().jsonPrimitive.int.toUInt())
                            withContext(owner) {
                                val item = host.notifications.single()
                                assertEquals(id, item.id)
                                assertEquals("org.example.Chat", item.appName)
                                assertEquals("mail-unread", item.appIcon)
                                assertEquals("Updated", item.summary)
                                assertEquals("Ready & waiting", item.body)
                                assertEquals(NotificationUrgency.Critical, item.urgency)
                                assertEquals("im.received", item.category)
                                assertTrue(item.resident)
                                assertFalse(item.transient)
                                host.invokeAction(id, "open")
                            }
                            assertSignal(client.nextSignal(), "ActionInvoked", "us", listOf(id.toString(), "open"))
                            client.command("close")
                            assertSignal(client.nextSignal(), "NotificationClosed", "uu", listOf(id.toString(), "3"))
                            assertEquals("", withTimeout(30_000L) { client.closeReply.await() }.getValue("signature").jsonPrimitive.content)
                            withContext(owner) { assertTrue(host.notifications.isEmpty()) }

                            client.command("notify_for_shutdown")
                            val shutdownId = withTimeout(30_000L) { client.shutdownNotification.await() }
                                .getValue("values").jsonArray.single().jsonPrimitive.int.toUInt()
                            withContext(owner) {
                                host.invokeAction(shutdownId, "open")
                                service.close()
                            }
                            withTimeout(30_000L) { service.awaitClosed() }
                            assertSignal(client.nextSignal(), "ActionInvoked", "us", listOf(shutdownId.toString(), "open"))
                            assertSignal(client.nextSignal(), "NotificationClosed", "uu", listOf(shutdownId.toString(), "2"))
                            assertEquals(2, client.actionCount.get())
                            assertEquals(2, client.closedCount.get())
                            assertTrue(service.start().isFailure, "closed services cannot reacquire the notification name")
                            assertEquals(1, attempts.get())
                            assertFalse(bus.connect().nameHasOwner(DbusNotificationService.SERVICE_NAME))
                        }
                    } finally {
                        service.close()
                        withTimeout(30_000L) { service.awaitClosed() }
                    }
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun nameConflictNeverReplacesOrQueuesAndFailedStartupIsCached() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { owner ->
            val scope = CoroutineScope(owner + SupervisorJob())
            try {
                PrivatePortalBus.start().use { bus ->
                    val clients = PrivatePortalClients.start(bus)
                    // Even an owner which permits replacement must never be displaced.
                    assertEquals(1u, clients.stranger.requestName(DbusNotificationService.SERVICE_NAME, 1u))
                    val monitor = bus.connect()
                    val attempts = AtomicInteger()
                    val service = DbusNotificationService(NotificationHost(scope), scope) {
                        attempts.incrementAndGet()
                        DesktopBus.connect(bus.address)
                    }
                    try {
                        val failures = List(8) { async { service.start().exceptionOrNull() } }.awaitAll()
                        val failure = failures.first()
                        assertTrue(failure is DbusFailure)
                        assertEquals("org.freedesktop.DBus.Error.NameExists", failure.name)
                        failures.forEach { assertSame(failure, it) }
                        assertEquals(1, attempts.get())
                        assertEquals(clients.stranger.uniqueName, monitor.getNameOwner(DbusNotificationService.SERVICE_NAME))
                        assertEquals(1u, clients.stranger.releaseName(DbusNotificationService.SERVICE_NAME))
                        assertFalse(monitor.nameHasOwner(DbusNotificationService.SERVICE_NAME), "failed startup must not remain queued")
                        assertSame(failure, service.start().exceptionOrNull(), "a failed service requires a new instance, not an implicit retry")
                        assertEquals(1, attempts.get())
                    } finally {
                        service.close()
                        withTimeout(30_000L) { service.awaitClosed() }
                    }
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun closeDuringConnectClosesTheLateConnectionWithoutExportingOrAcquiringName() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { owner ->
            val scope = CoroutineScope(owner + SupervisorJob())
            val release = CountDownLatch(1)
            try {
                PrivatePortalBus.start().use { bus ->
                    val connected = CompletableDeferred<String>()
                    val monitor = bus.connect()
                    val service = DbusNotificationService(NotificationHost(scope), scope) {
                        val connection = DesktopBus.connect(bus.address)
                        connected.complete(connection.uniqueName)
                        try {
                            check(release.await(30, TimeUnit.SECONDS)) { "Test did not release the connection factory" }
                            connection
                        } catch (error: Throwable) {
                            connection.close()
                            throw error
                        }
                    }
                    try {
                        val startup = async { service.start() }
                        val uniqueName = withTimeout(30_000L) { connected.await() }
                        service.close()
                        release.countDown()
                        assertTrue(withTimeout(30_000L) { startup.await() }.isFailure)
                        withTimeout(30_000L) { service.awaitClosed() }
                        assertFalse(monitor.nameHasOwner(uniqueName), "the late connection must be closed before awaitClosed returns")
                        assertFalse(monitor.nameHasOwner(DbusNotificationService.SERVICE_NAME))
                        assertTrue(service.start().isFailure)
                    } finally {
                        release.countDown()
                        service.close()
                        withTimeout(30_000L) { service.awaitClosed() }
                    }
                }
            } finally {
                release.countDown()
                scope.cancel()
            }
        }
    }

    private fun assertSignal(signal: JsonObject, member: String, signature: String, values: List<String>) {
        assertEquals(member, signal.getValue("member").jsonPrimitive.content)
        assertEquals(signature, signal.getValue("signature").jsonPrimitive.content)
        assertEquals(values, signal.getValue("values").jsonArray.map { it.jsonPrimitive.content })
    }

    private fun assertLegacyIntrospection(xml: String) {
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        val document = parser.newDocumentBuilder().parse(xml.byteInputStream())
        val interfaces = document.getElementsByTagName("interface")
        val notifications = (0 until interfaces.length).map { interfaces.item(it) as Element }
            .single { it.getAttribute("name") == DbusNotificationService.INTERFACE_NAME }
        fun arguments(tag: String, name: String, direction: String? = null): List<Pair<String, String>> {
            val nodes = notifications.getElementsByTagName(tag)
            val member = (0 until nodes.length).map { nodes.item(it) as Element }.single { it.getAttribute("name") == name }
            val args = member.getElementsByTagName("arg")
            return (0 until args.length).map { args.item(it) as Element }
                .filter { direction == null || it.getAttribute("direction") == direction }
                .map { it.getAttribute("name") to it.getAttribute("type") }
        }
        assertEquals(
            listOf("app_name" to "s", "replaces_id" to "u", "app_icon" to "s", "summary" to "s", "body" to "s", "actions" to "as", "hints" to "a{sv}", "expire_timeout" to "i"),
            arguments("method", "Notify", "in"),
        )
        assertEquals(listOf("id" to "u"), arguments("method", "Notify", "out"))
        assertEquals(listOf("capabilities" to "as"), arguments("method", "GetCapabilities", "out"))
        assertEquals(listOf("name" to "s", "vendor" to "s", "version" to "s", "spec_version" to "s"), arguments("method", "GetServerInformation", "out"))
        assertEquals(listOf("id" to "u", "reason" to "u"), arguments("signal", "NotificationClosed"))
        assertEquals(listOf("id" to "u", "action_key" to "s"), arguments("signal", "ActionInvoked"))
    }
}

/** A separate libdbus client observes real reply and signal signatures, not Kotlin DTOs. */
private class LegacyNotificationClient private constructor(private val process: Process) : AutoCloseable {
    val ready = CompletableDeferred<JsonObject>()
    val closeReply = CompletableDeferred<JsonObject>()
    val shutdownNotification = CompletableDeferred<JsonObject>()
    val actionCount = AtomicInteger()
    val closedCount = AtomicInteger()
    private val signals = Channel<JsonObject>(Channel.UNLIMITED)
    private val writer = process.outputStream.bufferedWriter()
    private val errors = StringBuilder()
    private val stderr = thread(name = "notification-client-errors", isDaemon = true) {
        process.errorStream.bufferedReader().useLines { lines ->
            lines.forEach { line -> synchronized(errors) { if (errors.length < 16_384) errors.appendLine(line) } }
        }
    }
    private val stdout = thread(name = "notification-client-results", isDaemon = true) {
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val message = Json.parseToJsonElement(line).jsonObject
                    when (message.getValue("event").jsonPrimitive.content) {
                        "ready" -> ready.complete(message)
                        "closed_reply" -> closeReply.complete(message)
                        "shutdown_notification" -> shutdownNotification.complete(message)
                        "signal" -> {
                            when (message.getValue("member").jsonPrimitive.content) {
                                "ActionInvoked" -> actionCount.incrementAndGet()
                                "NotificationClosed" -> closedCount.incrementAndGet()
                            }
                            signals.trySend(message).getOrThrow()
                        }
                    }
                }
            }
            fail(IllegalStateException("External notification client exited: ${synchronized(errors) { errors.toString() }}"))
        } catch (error: Throwable) {
            fail(error)
        }
    }

    fun command(value: String) = synchronized(writer) {
        writer.write(value)
        writer.newLine()
        writer.flush()
    }

    suspend fun nextSignal(): JsonObject = withTimeout(30_000L) { signals.receive() }

    private fun fail(error: Throwable) {
        ready.completeExceptionally(error)
        closeReply.completeExceptionally(error)
        shutdownNotification.completeExceptionally(error)
        signals.close(error)
    }

    override fun close() {
        runCatching { command("quit") }
        runCatching { writer.close() }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Owned notification client did not exit" }
            }
        }
        stdout.join(5_000L)
        stderr.join(5_000L)
        process.inputStream.close()
        process.errorStream.close()
        fail(IllegalStateException("External notification client closed"))
    }

    companion object {
        fun start(bus: PrivatePortalBus): LegacyNotificationClient = LegacyNotificationClient(
            ProcessBuilder("/usr/bin/python", "-u", "-c", PythonClient, bus.address).start(),
        )

        private val PythonClient = """
            import json
            import sys
            import threading
            import dbus
            from dbus.lowlevel import MethodCallMessage, ErrorMessage
            from dbus.mainloop.glib import DBusGMainLoop
            from gi.repository import GLib

            DBusGMainLoop(set_as_default=True)
            loop = GLib.MainLoop()
            connection = dbus.bus.BusConnection(sys.argv[1])
            connection.set_exit_on_disconnect(False)
            name = "org.freedesktop.Notifications"
            path = "/org/freedesktop/Notifications"

            def plain(value):
                if isinstance(value, (list, tuple)):
                    return [plain(item) for item in value]
                if isinstance(value, (dbus.Boolean, bool)):
                    return bool(value)
                if isinstance(value, (int, float)):
                    return value
                return str(value)

            def emit(event, **values):
                print(json.dumps(dict(event=event, **values), ensure_ascii=True), flush=True)

            def call(member, signature="", args=(), interface=name):
                message = MethodCallMessage(destination=name, path=path, interface=interface, method=member)
                message.append(*args, signature=signature)
                return connection.send_message_with_reply_and_block(message, 30.0)

            def wire(reply):
                return dict(signature=str(reply.get_signature()), values=plain(reply.get_args_list()))

            def signal(*args, **kwargs):
                message = kwargs["message"]
                emit("signal", member=message.get_member(), signature=str(message.get_signature()), values=plain(args))

            subscriptions = [connection.add_signal_receiver(
                signal, signal_name=member, dbus_interface=name, bus_name=name, path=path, message_keyword="message")
                for member in ("ActionInvoked", "NotificationClosed")]
            connection.call_blocking("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetId", "", ())
            capabilities = wire(call("GetCapabilities"))
            information = wire(call("GetServerInformation"))
            introspection = str(call("Introspect", interface="org.freedesktop.DBus.Introspectable").get_args_list()[0])
            hints = dbus.Dictionary({
                "urgency": dbus.Byte(2, variant_level=1),
                "desktop-entry": dbus.String("org.example.Chat", variant_level=1),
                "category": dbus.String("im.received", variant_level=1),
                "resident": dbus.Boolean(True, variant_level=1),
                "transient": dbus.Boolean(False, variant_level=1),
            }, signature="sv")

            def notify(replaces, summary, resident):
                values = dbus.Dictionary(hints, signature="sv")
                values["resident"] = dbus.Boolean(resident, variant_level=1)
                return call("Notify", "susssasa{sv}i", (
                    "", dbus.UInt32(replaces), "mail-unread", summary, "Ready &amp; waiting",
                    dbus.Array(["open", "Open"], signature="s"), values, dbus.Int32(0)))

            notification = wire(notify(0, "<b>Chat</b>", True))
            notification_id = notification["values"][0]
            replacement = wire(notify(notification_id, "<b>Updated</b>", True))
            try:
                invalid_reply = call("Notify", "s", ("invalid",))
                invalid_error = invalid_reply.get_error_name() if isinstance(invalid_reply, ErrorMessage) else "unexpected_success"
            except dbus.DBusException as error:
                invalid_error = error.get_dbus_name()
            emit("ready", capabilities=capabilities, information=information, introspection=introspection,
                 notification=notification, replacement=replacement, invalid_error=invalid_error)

            def command(value):
                if value == "quit":
                    loop.quit()
                elif value == "close":
                    emit("closed_reply", **wire(call("CloseNotification", "u", (dbus.UInt32(notification_id),))))
                elif value == "notify_for_shutdown":
                    emit("shutdown_notification", **wire(notify(0, "Shutdown", False)))
                else:
                    raise RuntimeError("Unknown notification test command: " + value)
                return False

            def read_commands():
                try:
                    for line in sys.stdin:
                        GLib.idle_add(command, line.strip())
                finally:
                    GLib.idle_add(loop.quit)

            threading.Thread(target=read_commands, daemon=True).start()
            try:
                loop.run()
            finally:
                for subscription in subscriptions:
                    subscription.remove()
                connection.close()
        """.trimIndent()
    }
}

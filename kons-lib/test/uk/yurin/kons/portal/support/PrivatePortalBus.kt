package uk.yurin.kons.portal.support

import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DesktopBus
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.Json
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.withTimeout

/** A real bus whose address and entire lifetime belong to one test. */
internal class PrivatePortalBus private constructor(
    private val process: Process,
    val address: String,
    private val directory: Path,
) : AutoCloseable {
    private val resources = mutableListOf<AutoCloseable>()
    private var closed = false

    fun connect(): DesktopBus = own(DesktopBus.connect(address))

    fun <T : AutoCloseable> own(resource: T): T = synchronized(resources) {
        if (closed) {
            resource.close()
            error("Private portal bus is already closed")
        }
        resources += resource
        resource
    }

    override fun close() {
        val owned = synchronized(resources) {
            if (closed) return
            closed = true
            resources.asReversed().toList().also { resources.clear() }
        }
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        owned.forEach { resource -> clean { resource.close() } }
        clean { terminate(process) }
        clean { removeDirectory(directory) }
        failure?.let { throw it }
    }

    companion object {
        suspend fun start(): PrivatePortalBus {
            val directory = Files.createTempDirectory(
                "kons-portal-bus-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
            val diagnostics = directory.resolve("dbus-daemon.log")
            val config = directory.resolve("bus.conf")
            val process = try {
                Files.writeString(
                    config,
                    """
                    <busconfig>
                      <type>session</type>
                      <listen>unix:path=${directory.resolve("bus")}</listen>
                      <auth>EXTERNAL</auth>
                      <policy context="default">
                        <allow user="*"/>
                        <allow own="*"/>
                        <allow send_destination="*"/>
                        <allow receive_sender="*"/>
                      </policy>
                    </busconfig>
                    """.trimIndent(),
                )
                ProcessBuilder(
                    "dbus-daemon",
                    "--config-file=$config",
                    "--nofork",
                    "--nopidfile",
                    "--print-address=1",
                ).redirectError(diagnostics.toFile()).start()
            } catch (error: Throwable) {
                removeDirectory(directory)
                throw error
            }
            val ready = CompletableDeferred<String>()
            val reader = thread(name = "portal-test-bus-address", isDaemon = true) {
                try {
                    val address = process.inputStream.bufferedReader().use { it.readLine() }
                    if (address == null) {
                        ready.completeExceptionally(IllegalStateException("dbus-daemon emitted no address"))
                    } else {
                        ready.complete(address)
                    }
                } catch (error: Throwable) {
                    ready.completeExceptionally(error)
                }
            }
            process.onExit().thenRun {
                ready.completeExceptionally(
                    IllegalStateException("dbus-daemon exited with status ${process.exitValue()}"),
                )
            }
            try {
                val address = withTimeout(30.seconds) { ready.await() }
                check(address.startsWith("unix:")) { "Unexpected private D-Bus address: $address" }
                return PrivatePortalBus(process, address, directory)
            } catch (error: Throwable) {
                val log = runCatching { Files.readString(diagnostics) }.getOrDefault("")
                runCatching { terminate(process) }.exceptionOrNull()?.let(error::addSuppressed)
                runCatching { reader.join(5_000L) }.exceptionOrNull()?.let(error::addSuppressed)
                runCatching { removeDirectory(directory) }.exceptionOrNull()?.let(error::addSuppressed)
                throw IllegalStateException("Unable to start isolated dbus-daemon: $log", error)
            }
        }

        private fun terminate(process: Process) {
            if (process.isAlive) process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Owned dbus-daemon did not exit" }
            }
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }

        private fun removeDirectory(directory: Path) {
            Files.walk(directory).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }
}

/** Persistent external libdbus clients keep protocol checks independent of the Kotlin bridge. */
internal class PrivatePortalClients private constructor(private val process: Process) : AutoCloseable {
    private val writer = process.outputStream.bufferedWriter()
    private val nextId = AtomicInteger()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<PortalWireMessage>>()
    private val descriptorClosures = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
    private val observations = ConcurrentHashMap<Int, PortalClosedObservation>()
    private val replyCounts = ConcurrentHashMap<Int, Int>()
    private val ready = CompletableDeferred<JsonObject>()
    val settingChanges = Channel<PortalSettingsSignal>(Channel.UNLIMITED)
    private val errors = StringBuilder()
    private val stderr = thread(name = "portal-test-client-errors", isDaemon = true) {
        process.errorStream.bufferedReader().useLines { lines ->
            lines.forEach { line -> synchronized(errors) { if (errors.length < 16_384) errors.appendLine(line) } }
        }
    }
    private val stdout = thread(name = "portal-test-client-results", isDaemon = true) {
        try {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach(::receive) }
            fail(IllegalStateException("External portal clients exited: ${synchronized(errors) { errors.toString() }}"))
        } catch (error: Throwable) {
            fail(error)
        }
    }
    lateinit var frontend: PortalBusClient
        private set
    lateinit var stranger: PortalBusClient
        private set
    lateinit var observer: PortalBusClient
        private set

    private fun receive(line: String) {
        val message = Json.parseToJsonElement(line).jsonObject
        when (message["event"]?.jsonPrimitive?.contentOrNull) {
            "ready" -> ready.complete(message.getValue("clients").jsonObject)
            "fd_closed" -> descriptorClosures[message.getValue("request").jsonPrimitive.int]?.complete(Unit)
            "setting_changed" -> settingChanges.trySend(PortalSettingsSignal(
                message.getValue("signature").jsonPrimitive.content,
                message.getValue("namespace").jsonPrimitive.content,
                message.getValue("key").jsonPrimitive.content,
                message.getValue("type").jsonPrimitive.content,
                message.getValue("value"),
            ))
            "closed" -> {
                observations[message.getValue("watch").jsonPrimitive.int]?.let { observation ->
                    observation.count.incrementAndGet()
                    observation.received.complete(
                        PortalClosedSignal(
                            message.getValue("path").jsonPrimitive.content,
                            message.getValue("sender").jsonPrimitive.content,
                            message.getValue("signature").jsonPrimitive.content,
                        ),
                    )
                }
            }
            "reply" -> replyCounts[message.getValue("request").jsonPrimitive.int] = message.getValue("count").jsonPrimitive.int
            else -> {
                val id = message.getValue("id").jsonPrimitive.int
                val result = pending.remove(id) ?: error("Unexpected or second JSON result for command $id")
                when {
                    "error" in message -> result.completeExceptionally(
                        DbusFailure(message.getValue("error").jsonPrimitive.content, message.getValue("message").jsonPrimitive.content),
                    )
                    "fixture_error" in message -> result.completeExceptionally(
                        IllegalStateException(message.getValue("fixture_error").jsonPrimitive.content),
                    )
                    else -> result.complete(
                        PortalWireMessage(
                            id,
                            message.getValue("signature").jsonPrimitive.content,
                            message.getValue("values").jsonArray,
                            message["variants"]?.jsonObject ?: JsonObject(emptyMap()),
                        ),
                    )
                }
            }
        }
    }

    private fun fail(error: Throwable) {
        ready.completeExceptionally(error)
        pending.values.forEach { it.completeExceptionally(error) }
        descriptorClosures.values.forEach { it.completeExceptionally(error) }
        pending.clear()
        observations.values.forEach { it.received.completeExceptionally(error) }
        settingChanges.close(error)
    }

    fun command(client: String, command: String, body: JsonObjectBuilder.() -> Unit = {}): Deferred<PortalWireMessage> =
        sendCommand(nextId.incrementAndGet(), client, command, body)

    private fun sendCommand(
        id: Int,
        client: String,
        command: String,
        body: JsonObjectBuilder.() -> Unit,
    ): Deferred<PortalWireMessage> {
        val result = CompletableDeferred<PortalWireMessage>()
        pending[id] = result
        val message = buildJsonObject {
            put("id", id)
            put("client", client)
            put("command", command)
            body()
        }
        try {
            synchronized(writer) {
                writer.write(message.toString())
                writer.newLine()
                writer.flush()
            }
        } catch (error: Throwable) {
            pending.remove(id)
            result.completeExceptionally(error)
        }
        return result
    }

    fun sendMemfd(
        destination: String,
        path: String,
        interfaceName: String,
        member: String,
        contents: String,
    ): PortalFdTransfer {
        val closed = CompletableDeferred<Unit>()
        val requestId = nextId.incrementAndGet()
        val name = "kons-desktop-bus-${UUID.randomUUID()}"
        descriptorClosures[requestId] = closed
        val reply = sendCommand(requestId, "stranger", "send_memfd") {
            put("destination", destination)
            put("path", path)
            put("interface", interfaceName)
            put("member", member)
            put("name", name)
            put("contents", contents)
        }
        return PortalFdTransfer(requestId, name, closed, reply)
    }

    suspend fun watchClosed(handle: String): PortalClosedObservation {
        val watch = nextId.incrementAndGet()
        val observation = PortalClosedObservation()
        observations[watch] = observation
        command("observer", "watch_closed") {
            put("watch", watch)
            put("path", handle)
        }.await()
        return observation
    }

    suspend fun watchSettings() {
        command("observer", "watch_settings").await()
    }

    fun replyCount(request: Int): Int = replyCounts[request] ?: 0

    override fun close() {
        runCatching { synchronized(writer) { writer.close() } }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Owned Python portal clients did not exit" }
            }
        }
        stdout.join(5_000L)
        stderr.join(5_000L)
        process.inputStream.close()
        process.errorStream.close()
        fail(IllegalStateException("External portal clients closed"))
    }

    companion object {
        suspend fun start(bus: PrivatePortalBus): PrivatePortalClients {
            val clients = PrivatePortalClients(ProcessBuilder("/usr/bin/python", "-u", "-c", PythonClient, bus.address).start())
            try {
                val names = withTimeout(30.seconds) { clients.ready.await() }
                clients.frontend = PortalBusClient(clients, "frontend", names.getValue("frontend").jsonPrimitive.content)
                clients.stranger = PortalBusClient(clients, "stranger", names.getValue("stranger").jsonPrimitive.content)
                clients.observer = PortalBusClient(clients, "observer", names.getValue("observer").jsonPrimitive.content)
                return bus.own(clients)
            } catch (error: Throwable) {
                runCatching { clients.close() }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
        }

        private val PythonClient = """
            import collections
            import json
            import os
            import sys
            import threading
            import traceback
            import dbus
            from dbus.lowlevel import MethodCallMessage, MethodReturnMessage, ErrorMessage
            from dbus.mainloop.glib import DBusGMainLoop
            from gi.repository import GLib

            DBusGMainLoop(set_as_default=True)
            loop = GLib.MainLoop()
            clients = {name: dbus.bus.BusConnection(sys.argv[1]) for name in ("frontend", "stranger", "observer")}
            serials = {}
            counts = collections.Counter()
            calls = {}
            subscriptions = []
            backend = "org.freedesktop.impl.portal.desktop.kons"
            root = "/org/freedesktop/portal/desktop"

            def emit(value):
                print(json.dumps(value, ensure_ascii=True), flush=True)

            def plain(value):
                if isinstance(value, dict):
                    return {str(key): plain(item) for key, item in value.items()}
                if isinstance(value, (list, tuple, bytes)):
                    return [plain(item) for item in value]
                if isinstance(value, (dbus.Boolean, bool)):
                    return bool(value)
                if isinstance(value, (int, float)):
                    return value
                return str(value)

            def value_signature(value):
                if isinstance(value, dbus.Array):
                    return "a" + str(value.signature)
                if isinstance(value, dbus.Struct):
                    return "(" + "".join(value_signature(field) for field in value) + ")"
                return {dbus.Boolean: "b", dbus.UInt32: "u", dbus.String: "s", dbus.Double: "d"}.get(type(value), "")

            def observe(name, message):
                if isinstance(message, (MethodReturnMessage, ErrorMessage)):
                    key = (name, message.get_reply_serial())
                    request = serials.get(key)
                    if request is not None:
                        counts[key] += 1
                        emit({"event": "reply", "request": request, "count": counts[key]})
                return False

            for name, connection in clients.items():
                connection.set_exit_on_disconnect(False)
                connection.add_message_filter(lambda connection, message, name=name: observe(name, message))

            def filter_value(value, variant_level=0):
                rules = dbus.Array(
                    [dbus.Struct((dbus.UInt32(rule[0]), dbus.String(rule[1])), signature="us") for rule in value[1]],
                    signature="(us)",
                )
                return dbus.Struct((dbus.String(value[0]), rules), signature="sa(us)", variant_level=variant_level)

            def typed_variant(signature, value):
                if signature == "s":
                    return dbus.String(value, variant_level=1)
                if signature == "b":
                    return dbus.Boolean(value, variant_level=1)
                if signature == "i":
                    return dbus.Int32(value, variant_level=1)
                if signature == "u":
                    return dbus.UInt32(value, variant_level=1)
                if signature == "ay":
                    return dbus.ByteArray(bytes(value), variant_level=1)
                if signature == "aay":
                    return dbus.Array([dbus.ByteArray(bytes(item)) for item in value], signature="ay", variant_level=1)
                if signature == "as":
                    return dbus.Array([dbus.String(item) for item in value], signature="s", variant_level=1)
                if signature == "a(ss)":
                    return dbus.Array(
                        [dbus.Struct(tuple(dbus.String(field) for field in item), signature="ss") for item in value],
                        signature="(ss)", variant_level=1,
                    )
                if signature == "(sa(us))":
                    return filter_value(value, variant_level=1)
                if signature == "a(sa(us))":
                    return dbus.Array([filter_value(item) for item in value], signature="(sa(us))", variant_level=1)
                if signature == "a(ssa(ss)s)":
                    choices = []
                    for choice in value:
                        options = dbus.Array(
                            [dbus.Struct((dbus.String(option[0]), dbus.String(option[1])), signature="ss") for option in choice[2]],
                            signature="(ss)",
                        )
                        choices.append(dbus.Struct(
                            (dbus.String(choice[0]), dbus.String(choice[1]), options, dbus.String(choice[3])),
                            signature="ssa(ss)s",
                        ))
                    return dbus.Array(choices, signature="(ssa(ss)s)", variant_level=1)
                raise ValueError("Unsupported explicit fixture variant signature: " + signature)

            def variant(name, value):
                # Explicit signatures keep deliberate wrong-type inputs on the wire instead
                # of rejecting or silently correcting them inside this independent fixture.
                if isinstance(value, dict) and "wire_signature" in value:
                    return typed_variant(value["wire_signature"], value["value"])
                if isinstance(value, bool):
                    return typed_variant("b", value)
                if isinstance(value, str):
                    return typed_variant("s", value)
                if isinstance(value, int):
                    return typed_variant("i", value)
                signature = {
                    "current_folder": "ay", "current_file": "ay", "files": "aay",
                    "filters": "a(sa(us))", "current_filter": "(sa(us))", "choices": "a(ssa(ss)s)",
                }.get(name)
                if signature is None:
                    raise ValueError("An array option needs an explicit fixture signature: " + name)
                return typed_variant(signature, value)

            def option_dictionary(command):
                return dbus.Dictionary(
                    {key: variant(key, value) for key, value in command["options"].items()}, signature="sv",
                )

            def answer(name, request, reply):
                # libdbus routes pending replies before general message filters. Count that
                # delivery here; a duplicate after completion reaches observe() as unsolicited.
                observe(name, reply)
                calls.pop(request, None)
                values = reply.get_args_list(byte_arrays=True)
                if isinstance(reply, ErrorMessage):
                    emit({"id": request, "error": reply.get_error_name(), "message": str(values[0]) if values else ""})
                else:
                    variants = {str(key): value_signature(value) for key, value in values[1].items()} if len(values) == 2 and isinstance(values[1], dict) else {}
                    emit({"id": request, "signature": str(reply.get_signature()), "values": plain(values), "variants": variants})

            def handle(command):
                request = command["id"]
                try:
                    connection = clients[command["client"]]
                    operation = command["command"]
                    if operation == "request_name":
                        result = connection.request_name(command["name"], command["flags"])
                        emit({"id": request, "signature": "u", "values": [int(result)]})
                        return False
                    if operation == "release_name":
                        result = connection.release_name(command["name"])
                        emit({"id": request, "signature": "u", "values": [int(result)]})
                        return False
                    if operation == "watch_settings":
                        def setting_changed(namespace, key, value, **kwargs):
                            emit({"event": "setting_changed", "signature": str(kwargs["message"].get_signature()),
                                  "namespace": str(namespace), "key": str(key), "type": value_signature(value), "value": plain(value)})
                        subscriptions.append(connection.add_signal_receiver(
                            setting_changed, signal_name="SettingChanged", dbus_interface="org.freedesktop.impl.portal.Settings",
                            bus_name=backend, path=root, message_keyword="message"))
                        connection.call_blocking("org.freedesktop.DBus", "/org/freedesktop/DBus",
                                                 "org.freedesktop.DBus", "GetId", "", ())
                        emit({"id": request, "signature": "", "values": []})
                        return False
                    if operation == "watch_closed":
                        def closed(*args, **kwargs):
                            message = kwargs["message"]
                            emit({"event": "closed", "watch": command["watch"], "path": message.get_path(),
                                  "sender": message.get_sender(), "signature": str(message.get_signature())})
                        subscriptions.append(connection.add_signal_receiver(
                            closed, signal_name="Closed", dbus_interface="org.freedesktop.impl.portal.Session",
                            bus_name=backend, path=command["path"], message_keyword="message"))
                        connection.call_blocking("org.freedesktop.DBus", "/org/freedesktop/DBus",
                                                 "org.freedesktop.DBus", "GetId", "", ())
                        emit({"id": request, "signature": "", "values": []})
                        return False
                    descriptor = None
                    if operation == "send_memfd":
                        descriptor = os.memfd_create(command["name"], os.MFD_CLOEXEC)
                        try:
                            os.write(descriptor, command["contents"].encode("utf-8"))
                            os.lseek(descriptor, 0, os.SEEK_SET)
                            descriptor_value = dbus.types.UnixFd(descriptor)
                        finally:
                            # UnixFd owns a duplicate. The sender's original closes before any
                            # asynchronous result or handler barrier can be observed.
                            os.close(descriptor)
                        interface = command["interface"]
                        member = command["member"]
                        path = command["path"]
                        signature = "h"
                        args = (descriptor_value,)
                    elif operation == "access":
                        interface = "org.freedesktop.impl.portal.Access"
                        member = "AccessDialog"
                        path = root
                        options = option_dictionary(command)
                        signature = ("s" if command.get("invalid_handle_type") else "o") + "sssssa{sv}"
                        args = (command["handle"], command["app_id"], command["parent"], command["title"], command["subtitle"], command["body"], options)
                    elif operation == "file_chooser":
                        interface = "org.freedesktop.impl.portal.FileChooser"
                        member = command["mode"]
                        path = root
                        signature = command.get("signature", "osssa{sv}")
                        args = (command["handle"], command["app_id"], command["parent"], command["title"], option_dictionary(command))
                    elif operation == "app_chooser":
                        interface = "org.freedesktop.impl.portal.AppChooser"
                        member = "ChooseApplication"
                        path = root
                        signature = command.get("signature", "ossasa{sv}")
                        choices = dbus.Array([dbus.String(choice) for choice in command["choices"]], signature="s")
                        args = (command["handle"], command["app_id"], command["parent"], choices, option_dictionary(command))
                    elif operation == "update_choices":
                        interface = "org.freedesktop.impl.portal.AppChooser"
                        member = "UpdateChoices"
                        path = root
                        signature = command.get("signature", "oas")
                        args = (command["handle"], dbus.Array([dbus.String(choice) for choice in command["choices"]], signature="s"))
                    else:
                        interface = command["interface"]
                        member = command["member"]
                        path = command["path"]
                        signature = command.get("signature", "")
                        args = command.get("args", [])
                    message = MethodCallMessage(destination=command.get("destination", backend), path=path, interface=interface, method=member)
                    message.append(*args, signature=signature)
                    calls[request] = connection.send_message_with_reply(message, lambda reply: answer(command["client"], request, reply), 30.0)
                    serial = message.get_serial()
                    del message
                    if descriptor is not None:
                        # Flush ensures libdbus has sent SCM_RIGHTS before releasing its copy.
                        connection.flush()
                        del args
                        del descriptor_value
                        emit({"event": "fd_closed", "request": request})
                    if not serial:
                        raise RuntimeError("libdbus did not assign an outgoing method serial")
                    serials[(command["client"], serial)] = request
                except dbus.DBusException as error:
                    emit({"id": request, "error": error.get_dbus_name(), "message": str(error)})
                except Exception:
                    emit({"id": request, "fixture_error": traceback.format_exc()})
                return False

            def read_commands():
                try:
                    for line in sys.stdin:
                        GLib.idle_add(handle, json.loads(line))
                finally:
                    GLib.idle_add(loop.quit)

            emit({"event": "ready", "clients": {name: connection.get_unique_name() for name, connection in clients.items()}})
            threading.Thread(target=read_commands, daemon=True).start()
            try:
                loop.run()
            finally:
                for call in list(calls.values()):
                    call.cancel()
                for subscription in subscriptions:
                    subscription.remove()
                for connection in clients.values():
                    connection.close()
        """.trimIndent()
    }
}

internal class PortalBusClient(
    private val clients: PrivatePortalClients,
    private val id: String,
    val uniqueName: String,
) {
    fun command(command: String, body: JsonObjectBuilder.() -> Unit = {}): Deferred<PortalWireMessage> =
        clients.command(id, command, body)

    suspend fun requestName(name: String, flags: UInt = 4u): UInt {
        val result = command("request_name") {
            put("name", name)
            put("flags", flags.toInt())
        }.await()
        check(result.signature == "u")
        return result.values.single().jsonPrimitive.content.toUInt()
    }

    suspend fun releaseName(name: String): UInt {
        val result = command("release_name") { put("name", name) }.await()
        check(result.signature == "u")
        return result.values.single().jsonPrimitive.content.toUInt()
    }
}

internal data class PortalFdTransfer(
    val requestId: Int,
    val name: String,
    val senderClosed: Deferred<Unit>,
    val reply: Deferred<PortalWireMessage>,
)

internal data class PortalWireMessage(
    val requestId: Int,
    val signature: String,
    val values: JsonArray,
    val variants: JsonObject,
)

internal class PortalClosedObservation {
    val received = CompletableDeferred<PortalClosedSignal>()
    val count = AtomicInteger()
}

internal data class PortalClosedSignal(val path: String, val sender: String, val signature: String)

internal data class PortalSettingsSignal(
    val signature: String,
    val namespace: String,
    val key: String,
    val type: String,
    val value: kotlinx.serialization.json.JsonElement,
)

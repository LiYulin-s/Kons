package uk.yurin.kons.dbus

import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.connections.transports.AbstractTransport
import org.freedesktop.dbus.connections.transports.TransportBuilder
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.messages.Error as DbusError
import org.freedesktop.dbus.messages.Message
import org.freedesktop.dbus.messages.MethodCall
import org.freedesktop.dbus.messages.MethodReturn
import org.freedesktop.dbus.messages.constants.Flags
import org.freedesktop.dbus.types.UInt32
import org.slf4j.LoggerFactory

/**
 * Coroutine service adapter over dbus-java's public authenticated transport and message APIs.
 * The library owns wire encoding, SASL and SCM_RIGHTS. User interaction never parks a serving
 * thread: one reader copies identity/FD ownership and dispatches an owner-context coroutine.
 */
class DesktopBus private constructor(private val transport: AbstractTransport) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(DesktopBus::class.java)
    private val closed = AtomicBoolean()
    private val closeFinished = CompletableFuture<Unit>()
    private val disconnectCause = AtomicReference<Throwable?>()
    private val lifecycleLock = Any()
    private val writeLock = Any()
    private val exports = ConcurrentHashMap<String, DbusExport>()
    private val pending = ConcurrentHashMap<Long, PendingCall>()
    private val handlers = ConcurrentHashMap.newKeySet<Job>()
    private val signals = CopyOnWriteArrayList<SignalSubscription>()
    private val disconnectListeners = CopyOnWriteArrayList<(Throwable) -> Unit>()
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val machineId = listOf(Path.of("/etc/machine-id"), Path.of("/var/lib/dbus/machine-id"))
        .firstNotNullOfOrNull { path ->
            runCatching { Files.readString(path).trim().takeIf { it.matches(Regex("[0-9a-fA-F]{32}")) } }.getOrNull()
        }
    @Volatile
    private var assignedName = ""
    val uniqueName: String get() = assignedName
    val fileDescriptorsSupported: Boolean get() = transport.isFileDescriptorSupported
    val isClosed: Boolean get() = closed.get()
    private val reader = thread(start = false, name = "kons-dbus-reader", isDaemon = true, block = ::readLoop)

    init { reader.start() }

    fun callBlocking(
        destination: String,
        path: String,
        interfaceName: String,
        member: String,
        signature: String = "",
        values: List<Any?> = emptyList(),
        timeoutMillis: Long = 30_000,
        autoStart: Boolean = false,
    ): DbusReply {
        val (message, call) = prepareCall(destination, path, interfaceName, member, signature, values, autoStart)
        try {
            writeMessage(message)
            return call.result.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: TimeoutException) {
            discard(call)
            throw DbusFailure("org.freedesktop.DBus.Error.Timeout", "Timed out calling $interfaceName.$member")
        } catch (error: Throwable) {
            discard(call)
            throw error
        } finally {
            pending.remove(message.serial, call)
        }
    }

    suspend fun call(
        destination: String,
        path: String,
        interfaceName: String,
        member: String,
        signature: String = "",
        values: List<Any?> = emptyList(),
        timeoutMillis: Long? = 30_000,
        autoStart: Boolean = false,
    ): DbusReply {
        val (message, call) = prepareCall(destination, path, interfaceName, member, signature, values, autoStart)
        try {
            withContext(Dispatchers.IO) { writeMessage(message) }
            return if (timeoutMillis == null) call.result.await()
            else withTimeout(timeoutMillis) { call.result.await() }
        } catch (error: Throwable) {
            discard(call)
            throw error
        } finally {
            pending.remove(message.serial, call)
        }
    }

    private fun prepareCall(
        destination: String, path: String, interfaceName: String, member: String,
        signature: String, values: List<Any?>, autoStart: Boolean,
    ): Pair<MethodCall, PendingCall> {
        checkOpen()
        val message = DescriptorMessages.call(
            transport.messageFactory.endianess, destination, path, interfaceName, member,
            if (autoStart) 0.toByte() else Flags.NO_AUTO_START,
            signature.ifEmpty { null }, values.toTypedArray(),
        )
        val call = PendingCall(CompletableFuture(), destination.takeIf { it.startsWith(':') || it == Broker })
        synchronized(lifecycleLock) {
            checkOpen()
            pending[message.serial] = call
        }
        return message to call
    }

    private fun discard(call: PendingCall) {
        if (!call.result.cancel(false) && !call.result.isCompletedExceptionally) call.result.getNow(null)?.close()
    }

    fun requestName(name: String, flags: UInt = 4u): UInt =
        broker("RequestName", "su", listOf(name, UInt32(flags.toLong()))).use { (it.values.single() as UInt32).toLong().toUInt() }

    fun releaseName(name: String): UInt =
        broker("ReleaseName", "s", listOf(name)).use { (it.values.single() as UInt32).toLong().toUInt() }

    fun getNameOwner(name: String): String? = try {
        broker("GetNameOwner", "s", listOf(name)).use { it.values.single() as String }
    } catch (error: DbusFailure) {
        if (error.name != "org.freedesktop.DBus.Error.NameHasNoOwner") throw error
        null
    }

    fun nameHasOwner(name: String): Boolean = broker("NameHasOwner", "s", listOf(name)).use { it.values.single() as Boolean }
    fun listNames(): List<String> = broker("ListNames").use { reply ->
        when (val raw = reply.values.singleOrNull()) {
            is List<*> -> raw.filterIsInstance<String>()
            is Array<*> -> raw.filterIsInstance<String>()
            else -> emptyList()
        }
    }
    fun getUnixUser(sender: String): UInt =
        broker("GetConnectionUnixUser", "s", listOf(sender)).use { (it.values.single() as UInt32).toLong().toUInt() }

    private fun broker(member: String, signature: String = "", values: List<Any?> = emptyList()): DbusReply =
        callBlocking(Broker, BrokerPath, Broker, member, signature, values)

    fun export(
        path: String,
        context: CoroutineContext,
        interfaces: List<DbusInterface>,
        authorize: (String) -> Unit = {},
    ): AutoCloseable {
        require(ObjectPath.matches(path)) { "Invalid D-Bus object path $path" }
        require(interfaces.isNotEmpty() && interfaces.map { it.name }.distinct().size == interfaces.size)
        for (iface in interfaces) {
            require(InterfaceName.matches(iface.name)) { "Invalid D-Bus interface ${iface.name}" }
            require(iface.methods.map { it.name }.distinct().size == iface.methods.size)
            require(iface.methods.all { MemberName.matches(it.name) })
        }
        val export = DbusExport(context, interfaces.associateBy { it.name }, authorize)
        synchronized(lifecycleLock) {
            checkOpen()
            require(exports.putIfAbsent(path, export) == null) { "Object already exported at $path" }
        }
        return AutoCloseable { exports.remove(path, export) }
    }

    /** A well-known sender is resolved once; ownership handover requires a new subscription. */
    fun subscribeSignal(
        interfaceName: String,
        member: String,
        path: String? = null,
        sender: String? = null,
        listener: (DbusCall) -> Unit,
    ): AutoCloseable {
        val owner = when {
            sender == null || sender.startsWith(':') || sender == Broker -> sender
            else -> getNameOwner(sender) ?: throw DbusFailure("org.freedesktop.DBus.Error.NameHasNoOwner", sender)
        }
        val fields = linkedMapOf("type" to "signal", "interface" to interfaceName, "member" to member)
        path?.let { fields["path"] = it }
        owner?.let { fields["sender"] = it }
        require(fields.values.none { '\'' in it || '\\' in it }) { "Invalid signal match field" }
        val rule = fields.entries.joinToString(",") { (key, value) -> "$key='$value'" }
        val subscription = SignalSubscription(interfaceName, member, path, owner, listener)
        signals.add(subscription)
        try {
            broker("AddMatch", "s", listOf(rule)).close()
        } catch (error: Throwable) {
            signals.remove(subscription)
            throw error
        }
        return AutoCloseable {
            if (signals.remove(subscription) && !closed.get()) broker("RemoveMatch", "s", listOf(rule)).close()
        }
    }

    fun onDisconnect(listener: (Throwable) -> Unit): AutoCloseable {
        disconnectListeners.add(listener)
        disconnectCause.get()?.let(listener)
        return AutoCloseable { disconnectListeners.remove(listener) }
    }

    suspend fun emit(
        path: String,
        interfaceName: String,
        member: String,
        signature: String = "",
        values: List<Any?> = emptyList(),
        destination: String? = null,
    ) = withContext(Dispatchers.IO) {
        val message = DescriptorMessages.signal(
            transport.messageFactory.endianess, destination, path, interfaceName, member,
            signature.ifEmpty { null }, values.toTypedArray(),
        )
        writeMessage(message)
    }

    private fun readLoop() {
        try {
            while (!closed.get()) {
                val message = transport.readMessage() ?: continue
                when (message) {
                    is MethodCall -> receiveCall(message)
                    is MethodReturn, is DbusError -> receiveReply(message)
                    is DBusSignal -> receiveSignal(message)
                    else -> ReceivedDescriptors(message).close()
                }
            }
        } catch (error: Throwable) {
            if (!closed.get()) terminate(error)
        }
    }

    private fun receiveReply(message: Message) {
        val descriptors = ReceivedDescriptors(message)
        val record = pending[message.replySerial]
        if (record == null || (record.source != null && record.source != message.source)) {
            descriptors.close()
            return
        }
        if (!pending.remove(message.replySerial, record)) {
            descriptors.close()
            return
        }
        try {
            if (message is DbusError) {
                val text = message.parameters?.firstOrNull()?.toString().orEmpty()
                descriptors.close()
                record.result.completeExceptionally(DbusFailure(message.name, text))
            } else {
                val reply = DbusReply(message.sig.orEmpty(), message.parameters?.asList().orEmpty())
                reply.releaseReceived = descriptors::close
                if (!record.result.complete(reply)) reply.close()
            }
        } catch (error: Throwable) {
            descriptors.close()
            record.result.completeExceptionally(error)
        }
    }

    private fun receiveSignal(message: DBusSignal) {
        val descriptors = ReceivedDescriptors(message)
        try {
            var decoded: DbusCall? = null
            for (subscription in signals) {
                if (!subscription.matches(message)) continue
                val call = decoded ?: decode(message).also { decoded = it }
                try {
                    subscription.listener(call)
                } catch (error: Throwable) {
                    logger.warn("D-Bus signal subscriber failed", error)
                }
            }
        } finally {
            descriptors.close()
        }
    }

    private fun receiveCall(message: MethodCall) {
        val descriptors = ReceivedDescriptors(message)
        val response = AtomicBoolean()
        fun fail(error: Throwable) = sendFailure(message, error, response)
        try {
            val path = message.path ?: throw DbusFailure(InvalidArgs, "Missing object path")
            val exported = exports[path]
            val standard = standardReply(message, exported)
            if (standard != null) {
                ioScope.launch { sendSuccess(message, standard, response) }
                    .invokeOnCompletion { descriptors.close() }
                return
            }
            if (exported == null) throw DbusFailure("org.freedesktop.DBus.Error.UnknownObject", path)
            val iface = exported.methods[message.getInterface()]
                ?: throw DbusFailure("org.freedesktop.DBus.Error.UnknownInterface", message.getInterface().orEmpty())
            val method = iface[message.name]
                ?: throw DbusFailure("org.freedesktop.DBus.Error.UnknownMethod", message.name.orEmpty())
            if (message.sig.orEmpty() != method.inputSignature) throw DbusFailure(InvalidArgs, "Incorrect method signature")
            val sender = message.source ?: throw DbusFailure("org.freedesktop.DBus.Error.AccessDenied", "Missing sender")
            exported.authorize(sender)
            val call = decode(message)
            val context = exported.context + method.captureContext(call)
            val job = CoroutineScope(context).launch(start = CoroutineStart.LAZY) {
                try {
                    method.handler(call).use { reply ->
                        if (reply.signature != method.outputSignature) throw DbusFailure("org.freedesktop.DBus.Error.Failed", "Incorrect implementation reply signature")
                        sendSuccess(message, reply, response)
                    }
                } catch (cancellation: CancellationException) {
                    withContext(NonCancellable + Dispatchers.IO) { fail(cancellation) }
                    throw cancellation
                } catch (error: Throwable) {
                    withContext(NonCancellable + Dispatchers.IO) { fail(error) }
                } finally {
                    descriptors.close()
                }
            }
            synchronized(lifecycleLock) {
                if (closed.get()) job.cancel() else handlers.add(job)
            }
            job.invokeOnCompletion { error ->
                handlers.remove(job)
                descriptors.close()
                if (error != null && !response.get() && !closed.get()) ioScope.launch { fail(error) }
            }
            job.start()
        } catch (error: Throwable) {
            ioScope.launch { fail(error) }.invokeOnCompletion { descriptors.close() }
        }
    }

    private suspend fun sendSuccess(message: MethodCall, reply: DbusReply, response: AtomicBoolean) {
        withContext(Dispatchers.IO) {
            val wireReply = DescriptorMessages.reply(message, reply.signature.ifEmpty { null }, reply.values.toTypedArray())
            if (response.compareAndSet(false, true) && message.flags and Flags.NO_REPLY_EXPECTED.toInt() == 0) {
                writeMessage(wireReply)
            }
        }
    }

    private fun sendFailure(message: MethodCall, error: Throwable, response: AtomicBoolean) {
        if (!response.compareAndSet(false, true) || closed.get() || message.flags and Flags.NO_REPLY_EXPECTED.toInt() != 0) return
        val name = when (error) {
            is DbusFailure -> error.name
            is CancellationException -> "org.freedesktop.DBus.Error.NoReply"
            else -> "org.freedesktop.DBus.Error.Failed"
        }
        try {
            writeMessage(transport.messageFactory.createError(message.source, name, message.serial, "s", error.message ?: name))
        } catch (failure: IOException) {
            if (!closed.get()) terminate(failure)
        }
    }

    private fun decode(message: Message) = DbusCall(
        sender = message.source.orEmpty(), path = message.path.orEmpty(), interfaceName = message.getInterface().orEmpty(),
        member = message.name.orEmpty(), signature = message.sig.orEmpty(), values = message.parameters?.asList().orEmpty(),
    )

    private fun standardReply(message: MethodCall, exported: DbusExport?): DbusReply? {
        val iface = message.getInterface()
        if (iface !in StandardInterfaces) return null
        val path = message.path.orEmpty()
        if (exported == null && exports.keys.none { it.startsWith(if (path == "/") "/" else "$path/") }) {
            throw DbusFailure("org.freedesktop.DBus.Error.UnknownObject", path)
        }
        val expected = when (iface to message.name) {
            Peer to "Ping", Peer to "GetMachineId", Introspectable to "Introspect" -> ""
            Properties to "Get" -> "ss"
            Properties to "GetAll" -> "s"
            Properties to "Set" -> "ssv"
            else -> throw DbusFailure("org.freedesktop.DBus.Error.UnknownMethod", message.name.orEmpty())
        }
        if (message.sig.orEmpty() != expected) throw DbusFailure(InvalidArgs, "Incorrect method signature")
        return when (iface) {
            Peer -> if (message.name == "Ping") DbusReply() else DbusReply("s", listOf(machineId
                ?: throw DbusFailure("org.freedesktop.DBus.Error.Failed", "No valid machine ID is available")))
            Introspectable -> DbusReply("s", listOf(introspect(path, exported)))
            else -> {
                val call = decode(message)
                val target = exported?.interfaces?.get(call.string(0))
                    ?: throw DbusFailure("org.freedesktop.DBus.Error.UnknownInterface", call.string(0))
                when (message.name) {
                    "GetAll" -> DbusReply("a{sv}", listOf(target.properties))
                    "Get" -> DbusReply("v", listOf(target.properties[call.string(1)]
                        ?: throw DbusFailure("org.freedesktop.DBus.Error.UnknownProperty", call.string(1))))
                    else -> throw DbusFailure("org.freedesktop.DBus.Error.PropertyReadOnly", call.string(1))
                }
            }
        }
    }

    private fun introspect(path: String, exported: DbusExport?): String = buildString {
        append("<node>").append(StandardIntrospection).append(exported?.xml.orEmpty())
        val prefix = if (path == "/") "/" else "$path/"
        val children = sortedSetOf<String>()
        for (candidate in exports.keys) if (candidate.startsWith(prefix)) {
            candidate.removePrefix(prefix).substringBefore('/').takeIf { it.isNotEmpty() }?.let(children::add)
        }
        for (child in children) append("<node name=\"").append(xml(child)).append("\"/>")
        append("</node>")
    }

    private fun writeMessage(message: Message) = synchronized(writeLock) {
        checkOpen()
        transport.writeMessage(message)
    }

    private fun checkOpen() {
        if (closed.get()) throw IOException("D-Bus connection is closed")
    }

    override fun close() = terminate(null)

    private fun terminate(cause: Throwable?) {
        if (!closed.compareAndSet(false, true)) {
            if (Thread.currentThread() !== reader) closeFinished.get(30, TimeUnit.SECONDS)
            return
        }
        if (cause != null) disconnectCause.set(cause)
        try {
            val failure = cause ?: IOException("D-Bus connection closed")
            for ((serial, call) in pending) if (pending.remove(serial, call)) call.result.completeExceptionally(failure)
            for (handler in handlers) handler.cancel()
            exports.clear()
            signals.clear()
            transport.close()
            ioScope.cancel()
            if (Thread.currentThread() !== reader) reader.join(30_000)
            if (cause != null) for (listener in disconnectListeners) {
                try { listener(cause) } catch (error: Throwable) { logger.warn("D-Bus disconnect observer failed", error) }
            }
        } finally {
            disconnectListeners.clear()
            closeFinished.complete(Unit)
        }
    }

    private inner class ReceivedDescriptors(message: Message) : AutoCloseable {
        private val descriptors = message.filedescriptors.orEmpty()
        private val released = AtomicBoolean()
        private val provider = transport.transportConnection?.socketProviderImpl
        override fun close() {
            if (!released.compareAndSet(false, true)) return
            for (index in descriptors.indices) {
                val descriptor = descriptors[index]
                var duplicate = false
                for (previous in 0 until index) {
                    if (descriptors[previous].intFileDescriptor == descriptor.intFileDescriptor) {
                        duplicate = true
                        break
                    }
                }
                if (duplicate) continue
                try {
                    FileInputStream(descriptor.toJavaFileDescriptor(provider)).close()
                } catch (error: Throwable) {
                    logger.warn("Failed to close received D-Bus descriptor {}", descriptor.intFileDescriptor, error)
                }
            }
        }
    }

    private class PendingCall(val result: CompletableFuture<DbusReply>, val source: String?)
    private class SignalSubscription(
        val interfaceName: String, val member: String, val path: String?, val sender: String?, val listener: (DbusCall) -> Unit,
    ) {
        fun matches(message: DBusSignal): Boolean = message.getInterface() == interfaceName && message.name == member &&
            (path == null || path == message.path) && (sender == null || sender == message.source)
    }

    companion object {
        private const val Broker = "org.freedesktop.DBus"
        private const val BrokerPath = "/org/freedesktop/DBus"
        private const val Peer = "org.freedesktop.DBus.Peer"
        private const val Introspectable = "org.freedesktop.DBus.Introspectable"
        private const val Properties = "org.freedesktop.DBus.Properties"
        private const val InvalidArgs = "org.freedesktop.DBus.Error.InvalidArgs"
        private val StandardInterfaces = setOf(Peer, Introspectable, Properties)
        private val ObjectPath = Regex("/(?:[A-Za-z0-9_]+(?:/[A-Za-z0-9_]+)*)?")
        private val InterfaceName = Regex("(?:[A-Za-z_][A-Za-z0-9_]*\\.)+[A-Za-z_][A-Za-z0-9_]*")
        private val MemberName = Regex("[A-Za-z_][A-Za-z0-9_]*")

        fun connect(address: String = requireNotNull(System.getenv("DBUS_SESSION_BUS_ADDRESS")) { "No session D-Bus address" }): DesktopBus {
            val builder = TransportBuilder.create(address)
            builder.configure().withAutoConnect(false).withTimeout(30_000)
            val transport = builder.build()
            var bus: DesktopBus? = null
            try {
                transport.connect()
                bus = DesktopBus(transport)
                bus.assignedName = bus.broker("Hello").use { it.values.single() as String }
                return bus
            } catch (error: Throwable) {
                if (bus == null) transport.close() else bus.close()
                throw error
            }
        }

        fun connectSystem(
            address: String = System.getenv("DBUS_SYSTEM_BUS_ADDRESS")
                ?.takeIf { it.isNotBlank() }
                ?: "unix:path=/run/dbus/system_bus_socket",
        ): DesktopBus = connect(address)
    }
}


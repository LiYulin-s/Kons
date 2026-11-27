package uk.yurin.kons.extra.appindicator

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.transports.AbstractTransport
import org.freedesktop.dbus.connections.transports.TransportBuilder
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.messages.Error as DbusError
import org.freedesktop.dbus.messages.Message
import org.freedesktop.dbus.messages.MethodCall
import org.freedesktop.dbus.messages.MethodReturn
import org.freedesktop.dbus.messages.constants.Flags
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory

/**
 * Self-contained session D-Bus client/server implementing:
 * - `org.kde.StatusNotifierWatcher` (with automatic fallback to host-only mode if another watcher owns the name)
 * - `org.kde.StatusNotifierHost-<pid>` registration
 * - `org.kde.StatusNotifierItem` / `org.ayatana.StatusNotifierItem` / `org.freedesktop.StatusNotifierItem` property & signal tracking
 * - `com.canonical.dbusmenu` menu loading and click dispatch
 */
class StatusNotifierService(
    private val scope: CoroutineScope,
    private val busAddress: String? = System.getenv("DBUS_SESSION_BUS_ADDRESS"),
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(StatusNotifierService::class.java)
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val registryLock = Any()
    private val registry = StatusNotifierRegistry()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<List<Any?>>>()
    private val itemsMap = LinkedHashMap<String, TrayItem>()

    private val _state = MutableStateFlow(AppIndicatorState())
    val state: StateFlow<AppIndicatorState> = _state.asStateFlow()

    @Volatile
    private var transport: AbstractTransport? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var uniqueName: String = ""
    @Volatile
    private var ownsWatcher: Boolean = false

    fun start() {
        val address = busAddress?.takeIf { it.isNotBlank() }
        if (address == null) {
            _state.value = AppIndicatorState(connected = false, error = "No session D-Bus address")
            return
        }
        scope.launch(Dispatchers.IO) {
            connectAndInitialize(address)
        }
    }

    private fun connectAndInitialize(address: String) {
        if (closed.get()) return
        try {
            val builder = TransportBuilder.create(address)
            builder.configure().withAutoConnect(false).withTimeout(15_000)
            val created = builder.build()
            created.connect()
            transport = created

            val thread = thread(start = true, isDaemon = true, name = "kons-appindicator-dbus") {
                readLoop(created)
            }
            readerThread = thread

            val helloReply = callBlocking(Broker, BrokerPath, Broker, "Hello")
            uniqueName = helloReply.singleOrNull() as? String ?: ""

            // Subscribe to NameOwnerChanged + SNI item update signals.
            addMatch("type='signal',interface='$Broker',member='NameOwnerChanged'")
            for (iface in ItemInterfaces) {
                for (member in ItemSignalMembers) {
                    addMatch("type='signal',interface='$iface',member='$member'")
                }
            }

            // Register our StatusNotifierHost name.
            val hostName = "org.kde.StatusNotifierHost-${ProcessHandle.current().pid()}"
            runCatching { requestName(hostName) }

            // Try to claim org.kde.StatusNotifierWatcher; if already owned, attach as a host.
            val watcherResult = runCatching { requestName(WatcherName) }.getOrDefault(0u)
            ownsWatcher = watcherResult == 1u || watcherResult == 4u
            if (ownsWatcher) {
                synchronized(registryLock) {
                    registry.registerHost(hostName)
                }
            } else {
                addMatch("type='signal',interface='$WatcherName',member='StatusNotifierItemRegistered'")
                addMatch("type='signal',interface='$WatcherName',member='StatusNotifierItemUnregistered'")
                runCatching {
                    callBlocking(WatcherName, WatcherPath, WatcherName, "RegisterStatusNotifierHost", "s", listOf(hostName))
                }
                val existing = runCatching {
                    val reply = callBlocking(
                        WatcherName,
                        WatcherPath,
                        PropertiesIface,
                        "Get",
                        "ss",
                        listOf(WatcherName, "RegisteredStatusNotifierItems"),
                    )
                    extractStrings(reply.firstOrNull())
                }.getOrDefault(emptyList())
                for (rawKey in existing) {
                    onExternalItemRegistered(rawKey)
                }
            }

            _state.update { it.copy(connected = true, ownsWatcher = ownsWatcher, error = null) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            if (!closed.get()) {
                logger.warn("AppIndicator D-Bus service unavailable: {}", error.message)
                _state.value = AppIndicatorState(
                    connected = false,
                    ownsWatcher = false,
                    error = error.message ?: "D-Bus unavailable",
                )
            }
        }
    }

    suspend fun activate(item: TrayItem, x: Int = 0, y: Int = 0) {
        withContext(Dispatchers.IO) {
            runCatching {
                callBlocking(item.service, item.objectPath, PrimaryItemIface, "Activate", "ii", listOf(x, y))
            }
        }
    }

    suspend fun secondaryActivate(item: TrayItem, x: Int = 0, y: Int = 0) {
        withContext(Dispatchers.IO) {
            runCatching {
                callBlocking(item.service, item.objectPath, PrimaryItemIface, "SecondaryActivate", "ii", listOf(x, y))
            }
        }
    }

    suspend fun loadMenu(item: TrayItem): List<TrayMenuNode> = withContext(Dispatchers.IO) {
        val menuPath = item.menuPath?.takeIf { it.startsWith("/") } ?: return@withContext emptyList()
        runCatching {
            runCatching {
                callBlocking(item.service, menuPath, DbusMenuIface, "AboutToShow", "i", listOf(0))
            }
            val reply = callBlocking(
                item.service,
                menuPath,
                DbusMenuIface,
                "GetLayout",
                "iias",
                listOf(0, -1, emptyList<String>()),
            )
            // GetLayout returns (u revision, (ia{sv}av) layout)
            val rootLayout = reply.getOrNull(1)
            DbusMenuParser.parseLayoutRoot(rootLayout)
        }.getOrDefault(emptyList())
    }

    suspend fun triggerMenuItem(item: TrayItem, menuId: Int) {
        val menuPath = item.menuPath?.takeIf { it.startsWith("/") } ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                callBlocking(
                    item.service,
                    menuPath,
                    DbusMenuIface,
                    "Event",
                    "isvu",
                    listOf(menuId, "clicked", Variant(""), UInt32(0L)),
                )
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val failure = IOException("StatusNotifierService closed")
        for ((serial, future) in pending) {
            if (pending.remove(serial, future)) future.completeExceptionally(failure)
        }
        runCatching { transport?.close() }
        transport = null
        val thread = readerThread
        if (thread != null && Thread.currentThread() !== thread) {
            runCatching { thread.join(2_000) }
        }
        readerThread = null
    }

    private fun readLoop(conn: AbstractTransport) {
        try {
            while (!closed.get()) {
                val message = conn.readMessage() ?: continue
                when (message) {
                    is MethodReturn -> {
                        pending.remove(message.replySerial)?.complete(message.parameters?.asList().orEmpty())
                    }
                    is DbusError -> {
                        val text = message.parameters?.firstOrNull()?.toString().orEmpty()
                        pending.remove(message.replySerial)?.completeExceptionally(
                            IOException("${message.name}: $text"),
                        )
                    }
                    is MethodCall -> handleIncomingCall(conn, message)
                    is DBusSignal -> handleIncomingSignal(message)
                }
            }
        } catch (error: Throwable) {
            if (!closed.get()) {
                logger.debug("AppIndicator D-Bus reader ended: {}", error.message)
                _state.update { it.copy(connected = false) }
            }
        }
    }

    private fun handleIncomingCall(conn: AbstractTransport, message: MethodCall) {
        val path = message.path.orEmpty()
        val iface = message.getInterface().orEmpty()
        val member = message.name.orEmpty()
        val sender = message.source.orEmpty()
        try {
            when {
                iface == PeerIface && member == "Ping" -> sendReply(conn, message, null, emptyArray())
                iface == IntrospectableIface && member == "Introspect" && path == WatcherPath -> {
                    sendReply(conn, message, "s", arrayOf(WatcherIntrospectionXml))
                }
                iface == PropertiesIface && path == WatcherPath -> handleWatcherProperty(conn, message, member)
                iface == WatcherName && path == WatcherPath && ownsWatcher -> handleWatcherMethod(conn, message, member, sender)
                else -> sendError(conn, message, "org.freedesktop.DBus.Error.UnknownMethod", "$iface.$member at $path")
            }
        } catch (error: Throwable) {
            sendError(conn, message, "org.freedesktop.DBus.Error.Failed", error.message ?: "Watcher call failed")
        }
    }

    private fun handleWatcherProperty(conn: AbstractTransport, message: MethodCall, member: String) {
        val params = message.parameters?.asList().orEmpty()
        val items = synchronized(registryLock) { registry.registeredItemKeys }
        val hostRegistered = synchronized(registryLock) { registry.isHostRegistered }
        when (member) {
            "Get" -> {
                val propName = params.getOrNull(1) as? String ?: ""
                val variant: Variant<*> = when (propName) {
                    "RegisteredStatusNotifierItems" -> Variant(items.toTypedArray(), "as")
                    "IsStatusNotifierHostRegistered" -> Variant(hostRegistered)
                    "ProtocolVersion" -> Variant(0)
                    else -> {
                        sendError(conn, message, "org.freedesktop.DBus.Error.UnknownProperty", propName)
                        return
                    }
                }
                sendReply(conn, message, "v", arrayOf(variant))
            }
            "GetAll" -> {
                val map = linkedMapOf<String, Variant<*>>(
                    "RegisteredStatusNotifierItems" to Variant(items.toTypedArray(), "as"),
                    "IsStatusNotifierHostRegistered" to Variant(hostRegistered),
                    "ProtocolVersion" to Variant(0),
                )
                sendReply(conn, message, "a{sv}", arrayOf(map))
            }
            else -> sendError(conn, message, "org.freedesktop.DBus.Error.PropertyReadOnly", member)
        }
    }

    private fun handleWatcherMethod(
        conn: AbstractTransport,
        message: MethodCall,
        member: String,
        sender: String,
    ) {
        val arg = message.parameters?.firstOrNull() as? String ?: ""
        when (member) {
            "RegisterStatusNotifierItem" -> {
                val parsed = StatusNotifierRegistry.parseServiceAndPath(arg, sender)
                val resolvedOwner = parsed?.first?.let { service ->
                    if (service.startsWith(":")) service else runCatching { getNameOwner(service) }.getOrNull()
                }
                val entry = synchronized(registryLock) {
                    registry.registerItem(arg, sender, resolvedOwner)
                }
                sendReply(conn, message, null, emptyArray())
                if (entry != null) {
                    emitSignal(conn, WatcherPath, WatcherName, "StatusNotifierItemRegistered", "s", arrayOf(entry.key))
                    scope.launch(Dispatchers.IO) { refreshItem(entry.key, entry.service, entry.objectPath) }
                }
            }
            "RegisterStatusNotifierHost" -> {
                val added = synchronized(registryLock) { registry.registerHost(arg.ifBlank { sender }) }
                sendReply(conn, message, null, emptyArray())
                if (added) {
                    emitSignal(conn, WatcherPath, WatcherName, "StatusNotifierHostRegistered", null, emptyArray())
                }
            }
            else -> sendError(conn, message, "org.freedesktop.DBus.Error.UnknownMethod", member)
        }
    }

    private fun handleIncomingSignal(signal: DBusSignal) {
        val iface = signal.getInterface().orEmpty()
        val member = signal.name.orEmpty()
        val params = signal.parameters?.asList().orEmpty()
        when {
            iface == Broker && member == "NameOwnerChanged" -> {
                val name = params.getOrNull(0) as? String ?: return
                val oldOwner = params.getOrNull(1) as? String ?: ""
                val newOwner = params.getOrNull(2) as? String ?: ""
                if (newOwner.isEmpty()) {
                    val removed = synchronized(registryLock) {
                        val vanished = registry.onNameOwnerVanished(name, oldOwner)
                        vanished.forEach { itemsMap.remove(it.key) }
                        vanished
                    }
                    if (removed.isNotEmpty()) {
                        val conn = transport
                        if (ownsWatcher && conn != null) {
                            for (entry in removed) {
                                emitSignal(conn, WatcherPath, WatcherName, "StatusNotifierItemUnregistered", "s", arrayOf(entry.key))
                            }
                        }
                        publishItems()
                    }
                }
            }
            iface == WatcherName && member == "StatusNotifierItemRegistered" && !ownsWatcher -> {
                val rawKey = params.firstOrNull() as? String ?: return
                onExternalItemRegistered(rawKey)
            }
            iface == WatcherName && member == "StatusNotifierItemUnregistered" && !ownsWatcher -> {
                val rawKey = params.firstOrNull() as? String ?: return
                synchronized(registryLock) {
                    registry.unregisterKey(rawKey)
                    itemsMap.remove(rawKey)
                }
                publishItems()
            }
            iface in ItemInterfaces && member in ItemSignalMembers -> {
                val sender = signal.source ?: return
                val path = signal.path ?: "/StatusNotifierItem"
                val matching = synchronized(registryLock) {
                    itemsMap.values.filter {
                        (it.service == sender || it.key.startsWith("$sender/")) && it.objectPath == path
                    }
                }
                for (item in matching) {
                    scope.launch(Dispatchers.IO) { refreshItem(item.key, item.service, item.objectPath) }
                }
            }
        }
    }

    private fun onExternalItemRegistered(rawKey: String) {
        val entry = synchronized(registryLock) {
            registry.registerItem(rawKey, sender = "")
        } ?: return
        scope.launch(Dispatchers.IO) {
            refreshItem(entry.key, entry.service, entry.objectPath)
        }
    }

    private fun refreshItem(key: String, service: String, objectPath: String) {
        if (closed.get()) return
        val props = fetchItemProperties(service, objectPath) ?: return
        val item = TrayItem(
            key = key,
            service = service,
            objectPath = objectPath,
            id = props.string("Id").orEmpty(),
            title = props.string("Title").orEmpty(),
            status = TrayStatus.parse(props.string("Status")),
            category = props.string("Category") ?: "ApplicationStatus",
            iconName = props.string("IconName")?.takeIf { it.isNotBlank() },
            iconThemePath = props.string("IconThemePath")?.takeIf { it.isNotBlank() },
            attentionIconName = props.string("AttentionIconName")?.takeIf { it.isNotBlank() },
            pixmaps = parsePixmaps(props["IconPixmap"]),
            attentionPixmaps = parsePixmaps(props["AttentionIconPixmap"]),
            tooltip = parseTooltip(props["ToolTip"]),
            itemIsMenu = props["ItemIsMenu"] as? Boolean ?: false,
            menuPath = parseObjectPath(props["Menu"]),
        )
        synchronized(registryLock) {
            if (key in registry.registeredItemKeys) {
                itemsMap[key] = item
            }
        }
        publishItems()
    }

    private fun fetchItemProperties(service: String, objectPath: String): Map<String, Any?>? {
        for (iface in ItemInterfaces) {
            val result = runCatching {
                val reply = callBlocking(service, objectPath, PropertiesIface, "GetAll", "s", listOf(iface))
                val map = reply.firstOrNull() as? Map<*, *> ?: return@runCatching null
                buildMap<String, Any?> {
                    for ((k, v) in map) {
                        val propKey = k as? String ?: continue
                        put(propKey, if (v is Variant<*>) v.value else v)
                    }
                }
            }.getOrNull()
            if (result != null && result.isNotEmpty()) return result
        }
        return null
    }

    private fun publishItems() {
        val snapshot = synchronized(registryLock) { itemsMap.values.toList() }
        _state.update { it.copy(items = snapshot) }
    }

    private fun requestName(name: String): UInt {
        val reply = callBlocking(Broker, BrokerPath, Broker, "RequestName", "su", listOf(name, UInt32(4L)))
        return (reply.singleOrNull() as? UInt32)?.toLong()?.toUInt() ?: 0u
    }

    private fun getNameOwner(name: String): String? =
        callBlocking(Broker, BrokerPath, Broker, "GetNameOwner", "s", listOf(name)).singleOrNull() as? String

    private fun addMatch(rule: String) {
        callBlocking(Broker, BrokerPath, Broker, "AddMatch", "s", listOf(rule))
    }

    private fun callBlocking(
        destination: String,
        path: String,
        interfaceName: String,
        member: String,
        signature: String = "",
        values: List<Any?> = emptyList(),
        timeoutMs: Long = 5_000L,
    ): List<Any?> {
        val conn = transport ?: throw IOException("D-Bus transport not connected")
        val message = conn.messageFactory.createMethodCall(
            null,
            destination,
            path,
            interfaceName,
            member,
            Flags.NO_AUTO_START,
            signature.ifEmpty { null },
            *values.toTypedArray(),
        )
        val future = CompletableFuture<List<Any?>>()
        pending[message.serial] = future
        try {
            writeMessage(conn, message)
            return future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            pending.remove(message.serial, future)
        }
    }

    private fun sendReply(conn: AbstractTransport, call: MethodCall, signature: String?, args: Array<Any?>) {
        if (call.flags and Flags.NO_REPLY_EXPECTED.toInt() != 0) return
        val reply = conn.messageFactory.createMethodReturn(call, signature, *args)
        writeMessage(conn, reply)
    }

    private fun sendError(conn: AbstractTransport, call: MethodCall, errorName: String, message: String) {
        if (call.flags and Flags.NO_REPLY_EXPECTED.toInt() != 0) return
        val err = conn.messageFactory.createError(call.source, errorName, call.serial, "s", message)
        writeMessage(conn, err)
    }

    private fun emitSignal(
        conn: AbstractTransport,
        path: String,
        interfaceName: String,
        member: String,
        signature: String?,
        args: Array<Any?>,
    ) {
        runCatching {
            val sig = conn.messageFactory.createSignal(null, path, interfaceName, member, signature, *args)
            writeMessage(conn, sig)
        }
    }

    private fun writeMessage(conn: AbstractTransport, message: Message) = synchronized(writeLock) {
        if (!closed.get()) conn.writeMessage(message)
    }

    companion object {
        private const val Broker = "org.freedesktop.DBus"
        private const val BrokerPath = "/org/freedesktop/DBus"
        private const val PeerIface = "org.freedesktop.DBus.Peer"
        private const val IntrospectableIface = "org.freedesktop.DBus.Introspectable"
        private const val PropertiesIface = "org.freedesktop.DBus.Properties"
        const val WatcherName = "org.kde.StatusNotifierWatcher"
        const val WatcherPath = "/StatusNotifierWatcher"
        const val PrimaryItemIface = "org.kde.StatusNotifierItem"
        const val DbusMenuIface = "com.canonical.dbusmenu"

        private val ItemInterfaces = listOf(
            "org.kde.StatusNotifierItem",
            "org.ayatana.StatusNotifierItem",
            "org.freedesktop.StatusNotifierItem",
        )

        private val ItemSignalMembers = listOf(
            "NewTitle",
            "NewIcon",
            "NewAttentionIcon",
            "NewOverlayIcon",
            "NewToolTip",
            "NewStatus",
        )

        private const val WatcherIntrospectionXml = """<node>
<interface name="org.kde.StatusNotifierWatcher">
  <method name="RegisterStatusNotifierItem"><arg name="service" type="s" direction="in"/></method>
  <method name="RegisterStatusNotifierHost"><arg name="service" type="s" direction="in"/></method>
  <property name="RegisteredStatusNotifierItems" type="as" access="read"/>
  <property name="IsStatusNotifierHostRegistered" type="b" access="read"/>
  <property name="ProtocolVersion" type="i" access="read"/>
  <signal name="StatusNotifierItemRegistered"><arg name="service" type="s"/></signal>
  <signal name="StatusNotifierItemUnregistered"><arg name="service" type="s"/></signal>
  <signal name="StatusNotifierHostRegistered"/>
</interface>
</node>"""

        internal fun parsePixmaps(raw: Any?): List<TrayPixmap> {
            val value = if (raw is Variant<*>) raw.value else raw
            val list = when (value) {
                is List<*> -> value
                is Array<*> -> value.asList()
                else -> return emptyList()
            }
            return list.mapNotNull { entry ->
                val tuple = when (entry) {
                    is Array<*> -> entry.asList()
                    is List<*> -> entry
                    else -> return@mapNotNull null
                }
                val width = (tuple.getOrNull(0) as? Number)?.toInt() ?: return@mapNotNull null
                val height = (tuple.getOrNull(1) as? Number)?.toInt() ?: return@mapNotNull null
                val bytes = when (val data = tuple.getOrNull(2)) {
                    is ByteArray -> data
                    is List<*> -> ByteArray(data.size) { (data[it] as? Number)?.toByte() ?: 0 }
                    else -> return@mapNotNull null
                }
                TrayPixmap(width, height, bytes)
            }
        }

        internal fun parseTooltip(raw: Any?): TrayTooltip? {
            val value = if (raw is Variant<*>) raw.value else raw
            val tuple = when (value) {
                is Array<*> -> value.asList()
                is List<*> -> value
                else -> return null
            }
            val title = tuple.getOrNull(2) as? String ?: ""
            val description = tuple.getOrNull(3) as? String ?: ""
            return if (title.isBlank() && description.isBlank()) null else TrayTooltip(title, description)
        }

        private fun parseObjectPath(raw: Any?): String? = when (val value = if (raw is Variant<*>) raw.value else raw) {
            is DBusPath -> value.path
            is String -> value.takeIf { it.startsWith("/") }
            else -> null
        }

        private fun extractStrings(raw: Any?): List<String> = when (val value = if (raw is Variant<*>) raw.value else raw) {
            is List<*> -> value.filterIsInstance<String>()
            is Array<*> -> value.filterIsInstance<String>()
            else -> emptyList()
        }

        private fun Map<String, Any?>.string(key: String): String? = this[key] as? String
    }
}

package uk.yurin.kons.notification

import com.monkopedia.sdbus.BusName
import com.monkopedia.sdbus.Connection
import com.monkopedia.sdbus.InterfaceName
import com.monkopedia.sdbus.MemberName
import com.monkopedia.sdbus.Object
import com.monkopedia.sdbus.ObjectPath
import com.monkopedia.sdbus.RequestNameFlag
import com.monkopedia.sdbus.Resource
import com.monkopedia.sdbus.Variant
import com.monkopedia.sdbus.addVTable
import com.monkopedia.sdbus.createObject
import com.monkopedia.sdbus.createSessionBusConnection
import com.monkopedia.sdbus.emitSignal
import com.monkopedia.sdbus.method
import com.monkopedia.sdbus.signal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * Freedesktop `org.freedesktop.Notifications` D-Bus service powered by `sdbus-kotlin`.
 */
class DbusNotificationService(
    private val host: NotificationHost,
    private val scope: CoroutineScope,
    private val requestBusName: Boolean = true,
    private val connectionFactory: () -> Connection = { createSessionBusConnection() },
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(DbusNotificationService::class.java)

    @Volatile
    private var connection: Connection? = null

    @Volatile
    private var dbusObject: Object? = null

    @Volatile
    private var vtableResource: Resource? = null

    private var loopJob: Job? = null

    fun start() {
        if (loopJob != null) return
        loopJob = scope.launch(Dispatchers.IO) {
            try {
                val conn = connectionFactory()
                connection = conn
                val obj = createObject(conn, OBJECT_PATH)
                dbusObject = obj
                vtableResource = obj.addVTable(INTERFACE_NAME) {
                    method(MemberName("GetCapabilities")) {
                        outputParamNames = listOf("capabilities")
                        call { -> CAPABILITIES }
                    }
                    method(MemberName("Notify")) {
                        inputParamNames = listOf(
                            "app_name",
                            "replaces_id",
                            "app_icon",
                            "summary",
                            "body",
                            "actions",
                            "hints",
                            "expire_timeout",
                        )
                        outputParamNames = listOf("id")
                        call {
                                appName: String,
                                replacesId: UInt,
                                appIcon: String,
                                summary: String,
                                body: String,
                                actions: List<String>,
                                hints: Map<String, Variant>,
                                expireTimeout: Int,
                            ->
                            host.notify(
                                appName = appName,
                                replacesId = replacesId,
                                appIcon = appIcon,
                                summary = summary,
                                body = body,
                                actions = actions,
                                hints = hints,
                                expireTimeout = expireTimeout,
                            )
                        }
                    }
                    method(MemberName("CloseNotification")) {
                        inputParamNames = listOf("id")
                        call { id: UInt -> host.closeFromDbus(id) }
                    }
                    method(MemberName("GetServerInformation")) {
                        outputParamNames = listOf("name", "vendor", "version", "spec_version")
                        call { -> NotificationServerInformation() }
                    }
                    signal(MemberName("NotificationClosed")) {
                        with<UInt>("id")
                        with<UInt>("reason")
                    }
                    signal(MemberName("ActionInvoked")) {
                        with<UInt>("id")
                        with<String>("action_key")
                    }
                }
                host.onSignalClosed = { id, reason ->
                    runCatching {
                        obj.emitSignal(INTERFACE_NAME, MemberName("NotificationClosed")) {
                            call(id, reason)
                        }
                    }
                }
                host.onSignalAction = { id, actionKey ->
                    runCatching {
                        obj.emitSignal(INTERFACE_NAME, MemberName("ActionInvoked")) {
                            call(id, actionKey)
                        }
                    }
                }
                if (requestBusName) {
                    conn.requestName(
                        SERVICE_NAME,
                        RequestNameFlag.REPLACE_EXISTING,
                        RequestNameFlag.ALLOW_REPLACEMENT,
                    )
                }
                conn.startEventLoop()
            } catch (t: Throwable) {
                logger.warn("D-Bus notification service unavailable; continuing with local notification host", t)
            }
        }
    }

    override fun close() {
        host.onSignalClosed = { _, _ -> }
        host.onSignalAction = { _, _ -> }
        loopJob?.cancel()
        loopJob = null
        runCatching { vtableResource?.release() }
        vtableResource = null
        runCatching { dbusObject?.release() }
        dbusObject = null
        val conn = connection
        connection = null
        if (conn != null) {
            if (requestBusName) {
                runCatching { conn.releaseName(SERVICE_NAME) }
            }
            runCatching { conn.release() }
        }
    }

    companion object {
        val SERVICE_NAME = BusName("org.freedesktop.Notifications")
        val OBJECT_PATH = ObjectPath("/org/freedesktop/Notifications")
        val INTERFACE_NAME = InterfaceName("org.freedesktop.Notifications")
        val CAPABILITIES = listOf("actions", "body", "body-markup", "icon-static", "persistence")
    }
}

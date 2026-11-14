package uk.yurin.kons.portal.notification

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.FileDescriptor
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.jetbrains.skia.Image
import org.slf4j.LoggerFactory
import uk.yurin.kons.apps.SkiaAppIconLoader
import uk.yurin.kons.apps.createAppIconLoader
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DbusSignalSpec
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.notification.NotificationCloseReason
import uk.yurin.kons.notification.NotificationEvent
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationItem
import uk.yurin.kons.notification.NotificationOrigin
import uk.yurin.kons.portal.appchooser.PortalApplicationChoice
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.option
import uk.yurin.kons.portal.wire.wireArray
import uk.yurin.kons.portal.wire.wireString
import uk.yurin.kons.portal.wire.wireStruct

/** The serialized GIcon tuple. Received tuples are also accepted in dbus-java's array form. */
internal class PortalNotificationIconWire(
    @field:Position(0) val kind: String,
    @field:Position(1) val value: Variant<*>,
) : Struct()

/** All methods, attachment lifecycle and host events belong to the injected owner context. */
internal class NotificationPortal(
    private val service: PortalBackendService,
    private val scope: CoroutineScope,
    private val host: NotificationHost,
    private val createActivationToken: (String) -> String?,
    private val lookupApplication: suspend (String) -> PortalApplicationChoice?,
) {
    private sealed interface Action {
        data object ActivateApplication : Action
        data class Invoke(val name: String, val target: NotificationTarget?) : Action
    }

    private class Entry(
        val actions: Map<String, Action>,
        var item: NotificationItem?,
        var predecessor: Entry? = null,
        var ready: Boolean = false,
    )
    private class Attachment(val bus: DesktopBus, val scope: CoroutineScope) {
        var open = true
        var subscription: AutoCloseable? = null
    }
    private data class Decoded(
        val title: String,
        val body: String,
        val urgency: Byte,
        val category: String?,
        val transient: Boolean,
        val trayOnly: Boolean,
        val uiActions: List<String>,
        val actions: Map<String, Action>,
        val icon: Variant<*>?,
    )
    private data class Icon(val name: String, val image: ImageBitmap?)

    private val logger = LoggerFactory.getLogger(NotificationPortal::class.java)
    private val iconLoader by lazy { createAppIconLoader() }
    private val entries = HashMap<NotificationOrigin.Portal, Entry>()
    private var attachment: Attachment? = null
    private var nextActionToken = 1L

    fun definition() = DbusInterface(
        name = INTERFACE,
        methods = listOf(
            service.frontendMethod("AddNotification", "ssa{sv}", "", listOf("app_id", "id", "notification")) { call ->
                add(call)
                DbusReply()
            },
            service.frontendMethod("RemoveNotification", "ss", "", listOf("app_id", "id")) { call ->
                requireAttachment()
                remove(NotificationOrigin.Portal(call.string(0), call.string(1)))
                DbusReply()
            },
        ),
        properties = mapOf(
            "version" to Variant(UInt32(2)),
            "SupportedOptions" to Variant(emptyMap<String, Variant<*>>(), "a{sv}"),
        ),
        signals = listOf(DbusSignalSpec("ActionInvoked", "sssav", listOf("app_id", "id", "action", "parameter"))),
    )

    /** Called once on the owner, before advertising this interface as ready. */
    fun attach(bus: DesktopBus): AutoCloseable {
        check(attachment == null) { "Notification portal is already attached" }
        val lifetime = SupervisorJob(scope.coroutineContext[Job])
        val active = Attachment(bus, CoroutineScope(scope.coroutineContext.minusKey(Job) + lifetime))
        try {
            active.subscription = host.subscribe { event -> onEvent(active, event) }
            attachment = active
        } catch (error: Throwable) {
            active.open = false
            active.subscription?.close()
            lifetime.cancel()
            throw error
        }
        return AutoCloseable {
            if (active.open) {
                active.open = false
                active.subscription?.close()
                active.scope.cancel()
                if (attachment === active) attachment = null
                val items = entries.values.mapNotNull { it.item }
                entries.values.forEach { entry ->
                    closeActions(entry.actions)
                    entry.predecessor?.let { closeActions(it.actions) }
                }
                entries.clear()
                items.forEach { host.dismissNotification(it.id, NotificationCloseReason.ClosedByCall) }
            }
        }
    }

    private fun requireAttachment(): Attachment = attachment?.takeIf { it.open }
        ?: throw DbusFailure("org.freedesktop.DBus.Error.Disconnected", "Notification portal is not attached")

    private suspend fun add(call: DbusCall) {
        val active = requireAttachment()
        val origin = NotificationOrigin.Portal(call.string(0), call.string(1))
        val decoded = decode(call.options(2))
        // Reserve the revision before suspending. Another Add or Remove invalidates this exact
        // entry, not just its numeric host ID; late metadata/IO may never resurrect it.
        val previous = entries[origin]
        val entry = Entry(decoded.actions, previous?.item, if (previous?.ready == true) previous else previous?.predecessor)
        entries[origin] = entry
        try {
            val application = try {
                lookupApplication(origin.appId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.debug("Unable to resolve notification application {}", origin.appId, error)
                null
            }
            if (!active.open || attachment !== active || entries[origin] !== entry) return
            val icon = withContext(Dispatchers.IO) { decodeIcon(decoded.icon, application?.icon.orEmpty()) }
            currentCoroutineContext().ensureActive()
            service.ensureFrontendCaller()
            if (!active.open || attachment !== active || entries[origin] !== entry) return
            val previousId = entry.item?.id ?: 0u
            // host.notify synchronously publishes Discarded for the previous revision. Do not
            // let that event clear the incoming entry or its new action targets.
            entry.item = null
            val hints = buildMap<String, Variant<*>> {
                put("urgency", Variant(decoded.urgency))
                put("desktop-entry", Variant(origin.appId))
                put("transient", Variant(decoded.transient))
                decoded.category?.let { put("category", Variant(it)) }
            }
            val id = host.notify(
                appName = application?.name ?: origin.appId.ifBlank { "Unidentified application" },
                replacesId = previousId,
                appIcon = icon.name,
                summary = decoded.title,
                body = decoded.body,
                actions = decoded.uiActions,
                hints = hints,
                showPopup = !decoded.trayOnly,
                iconImage = icon.image,
                origin = origin,
            )
            entry.item = host.notifications.firstOrNull { it.id == id } ?: host.activePopups.firstOrNull { it.id == id }
            entry.predecessor?.let { closeActions(it.actions) }
            entry.predecessor = null
            entry.ready = true
        } catch (error: Throwable) {
            // Failed preparation does not withdraw an already-posted revision. Never restore
            // a pending Add, since that would let an older operation win out of order.
            if (entries[origin] === entry) {
                val predecessor = entry.predecessor
                if (predecessor?.item != null && predecessor.item?.generation == entry.item?.generation) {
                    entries[origin] = predecessor
                } else {
                    entries.remove(origin)
                }
            }
            throw error
        } finally {
            if (!entry.ready) closeActions(entry.actions)
        }
    }

    private fun remove(origin: NotificationOrigin.Portal) {
        val entry = entries.remove(origin) ?: return
        closeActions(entry.actions)
        entry.predecessor?.let { closeActions(it.actions) }
        entry.item?.let { host.dismissNotification(it.id, NotificationCloseReason.ClosedByCall) }
    }

    private fun onEvent(active: Attachment, event: NotificationEvent) {
        if (!active.open) return
        val origin = event.item.origin as? NotificationOrigin.Portal ?: return
        val entry = entries[origin] ?: return
        if (entry.item?.generation != event.item.generation) return
        if (!entry.ready) {
            if (event is NotificationEvent.Closed || event is NotificationEvent.Discarded) {
                entry.predecessor?.let { closeActions(it.actions) }
                entry.item = null
                entry.predecessor = null
            }
            return
        }
        when (event) {
            is NotificationEvent.Closed, is NotificationEvent.Discarded -> {
                entries.remove(origin, entry)
                closeActions(entry.actions)
            }
            is NotificationEvent.ActionInvoked -> {
                val action = entry.actions[event.actionKey] ?: return
                // A real UI interaction, on the owner, is the only source of a fresh token.
                val token = createActivationToken(origin.appId)?.takeIf { it.isNotBlank() }
                val platformData = if (token == null) emptyMap() else mapOf("activation-token" to Variant(token))
                // Dispatch owns a separate handle-valued target until the asynchronous write
                // finishes, even if the notification is immediately dismissed/replaced.
                val dispatched = if (action is Action.Invoke) action.copy(target = action.target?.copy()) else action
                active.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        dispatch(active.bus, origin, dispatched, platformData)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        logger.warn("Unable to activate notification for {}", origin.appId, error)
                    } finally {
                        if (dispatched is Action.Invoke) dispatched.target?.close()
                    }
                }
            }
        }
    }

    private suspend fun dispatch(
        bus: DesktopBus,
        origin: NotificationOrigin.Portal,
        action: Action,
        platformData: Map<String, Variant<String>>,
    ) {
        when {
            action == Action.ActivateApplication -> {
                if (origin.appId.isNotEmpty()) bus.call(
                    origin.appId, applicationPath(origin.appId), "org.freedesktop.Application", "Activate",
                    "a{sv}", listOf(platformData), autoStart = true,
                ).close()
            }
            action is Action.Invoke && action.name.startsWith("app.") -> {
                if (origin.appId.isNotEmpty()) bus.call(
                    origin.appId, applicationPath(origin.appId), "org.freedesktop.Application", "ActivateAction",
                    "sava{sv}", listOf(action.name.removePrefix("app."), listOfNotNull(action.target?.variant), platformData),
                    autoStart = true,
                ).close()
            }
            action is Action.Invoke -> {
                val parameters = buildList<Variant<*>> {
                    action.target?.variant?.let(::add)
                    add(Variant(platformData, "a{sv}"))
                }
                bus.emit(
                    PortalBackendService.OBJECT_PATH, INTERFACE, "ActionInvoked", "sssav",
                    listOf(origin.appId, origin.id, action.name, parameters),
                    destination = PortalBackendService.FRONTEND_NAME,
                )
            }
        }
    }
    private fun closeActions(actions: Map<String, Action>) {
        actions.values.forEach { action ->
            if (action is Action.Invoke) {
                runCatching { action.target?.close() }.exceptionOrNull()?.let {
                    logger.warn("Unable to release notification action target", it)
                }
            }
        }
    }


    private fun decode(notification: Map<String, Variant<*>>): Decoded {
        val actions = LinkedHashMap<String, Action>()
        try {
            val displayHint = notification["display-hint"]?.let {
                if (it.sig != "as") invalidPortalArgument("Invalid notification display-hint")
                wireArray(it.value).map(::wireString)
            }.orEmpty()
            val uiActions = ArrayList<String>()
            val defaultAction = notification.option<String>("default-action")?.takeIf { it.isNotBlank() }
            actions["default"] = defaultAction?.let {
                Action.Invoke(it, notification["default-action-target"]?.let(NotificationTarget::own))
            } ?: Action.ActivateApplication
            uiActions += "default"
            uiActions += "Open"
            notification["buttons"]?.let { buttons ->
                if (buttons.sig != "aa{sv}") invalidPortalArgument("Invalid notification buttons")
                wireArray(buttons.value).forEachIndexed { index, raw ->
                    val values = raw as? Map<*, *> ?: invalidPortalArgument("Invalid notification button")
                    if (values.any { it.key !is String || it.value !is Variant<*> }) invalidPortalArgument("Invalid notification button")
                    @Suppress("UNCHECKED_CAST")
                    val button = values as Map<String, Variant<*>>
                    val label = button.option<String>("label")?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
                    val name = button.option<String>("action")?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
                    // Unknown purposes with labels are ordinary buttons; unlabelled ones are
                    // ignored. Tokens are unique across replacements and never wire actions.
                    val key = "portal-button:${nextActionToken++}:$index"
                    actions[key] = Action.Invoke(name, button["target"]?.let(NotificationTarget::own))
                    uiActions += key
                    uiActions += label
                }
            }
            return Decoded(
                title = notification.option<String>("title").orEmpty(),
                body = notification.option<String>("markup-body") ?: notification.option<String>("body").orEmpty(),
                urgency = when (notification.option<String>("priority")) {
                    "low" -> 0
                    "urgent" -> 2
                    else -> 1
                }.toByte(),
                category = notification.option<String>("category"),
                transient = "transient" in displayHint,
                trayOnly = "tray" in displayHint,
                uiActions = uiActions,
                actions = actions,
                icon = notification["icon"],
            )
        } catch (error: Throwable) {
            closeActions(actions)
            throw error
        }
    }

    private fun decodeIcon(raw: Variant<*>?, fallback: String): Icon {
        try {
            val icon = if (raw?.sig == "v") raw.value as? Variant<*> else raw
            if (icon == null) return Icon(fallback, null)
            if (icon.sig == "s") return themedIcon(listOf(icon.value as String), fallback)
            if (icon.sig != "(sv)") return Icon(fallback, null)
            val fields = wireStruct(icon.value, 2)
            val data = fields[1] as? Variant<*> ?: return Icon(fallback, null)
            return when (fields[0]) {
                "themed" -> if (data.sig == "as") themedIcon(wireArray(data.value).map(::wireString), fallback) else Icon(fallback, null)
                "file-descriptor" -> {
                    val descriptor = data.value as? FileDescriptor
                    if (data.sig != "h" || descriptor == null) return Icon(fallback, null)
                    // Opening this descriptor creates an owned readable handle; the bus retains
                    // and releases the received FD when the suspend method finishes. Neither
                    // the descriptor nor a /proc path reaches asynchronous UI rendering.
                    val bytes = Files.newInputStream(Path.of("/proc/self/fd/${descriptor.intFileDescriptor}")).use { it.readAllBytes() }
                    val image = try {
                        Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
                    } catch (_: IllegalArgumentException) {
                        SkiaAppIconLoader.rasterizeSvg(bytes, ICON_SIZE)
                    }
                    Icon(fallback, image)
                }
                else -> Icon(fallback, null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.debug("Ignoring an invalid portal notification icon", error)
            return Icon(fallback, null)
        }
    }

    private fun themedIcon(names: List<String>, fallback: String): Icon {
        for (name in names) {
            if (name.isBlank()) continue
            val image = iconLoader.load(name, ICON_SIZE)
            if (image != null) return Icon(name, image)
        }
        return Icon(fallback, null)
    }

    private fun applicationPath(appId: String): String = "/" + appId.replace('.', '/').replace('-', '_')

    companion object {
        const val INTERFACE = "org.freedesktop.impl.portal.Notification"
        private const val ICON_SIZE = 64
    }
}

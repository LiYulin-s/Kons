package uk.yurin.kons.portal.globalshortcuts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DbusSignalSpec
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.keybind.label
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.wire.PortalResponse
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.option
import uk.yurin.kons.portal.wire.wireArray
import uk.yurin.kons.portal.wire.wireString
import uk.yurin.kons.portal.wire.wireStruct

@JvmSuppressWildcards
internal class PortalShortcutWire(
    @field:Position(0) val id: String,
    @field:Position(1) val properties: Map<String, Variant<*>>,
) : Struct()

/** Frontend-only protocol adapter. Configuration and input events share compositor ownership. */
internal class GlobalShortcutsPortal(
    private val service: PortalBackendService,
    private val dialogs: PortalDialogHost,
    private val signals: CoroutineScope,
    private val controller: GlobalShortcutsController,
) {
    private val logger = LoggerFactory.getLogger(GlobalShortcutsPortal::class.java)
    private class SignalBarrier(val delivered: CompletableDeferred<Unit>) : GlobalShortcutMessage

    private class SignalAttachment(
        val queue: Channel<GlobalShortcutMessage>,
        val worker: Job,
    ) {
        suspend fun awaitSent() {
            val delivered = CompletableDeferred<Unit>(worker)
            if (queue.trySend(SignalBarrier(delivered)).isSuccess) {
                delivered.await()
            } else {
                // Backend shutdown may have already sealed this attachment. Its worker still
                // drains the earlier releases before the session's Closed notification.
                delivered.cancel()
                worker.join()
            }
        }
    }

    private var attachment: SignalAttachment? = null

    fun definition() = DbusInterface(
        INTERFACE,
        methods = listOf(
            service.frontendMethod("CreateSession", "oosa{sv}", "ua{sv}",
                listOf("handle", "session_handle", "app_id", "options"), listOf("response", "results")) { create(it).toReply() },
            service.frontendMethod("BindShortcuts", "ooa(sa{sv})sa{sv}", "ua{sv}",
                listOf("handle", "session_handle", "shortcuts", "parent_window", "options"), listOf("response", "results")) { bind(it).toReply() },
            service.frontendMethod("ListShortcuts", "oo", "ua{sv}",
                listOf("handle", "session_handle"), listOf("response", "results")) { list(it).toReply() },
            service.frontendMethod("ConfigureShortcuts", "osa{sv}", "", listOf("session_handle", "parent_window", "options")) {
                configure(it)
                DbusReply()
            },
        ),
        properties = mapOf("version" to Variant(UInt32(2))),
        signals = listOf(
            DbusSignalSpec("Activated", "osta{sv}", listOf("session_handle", "shortcut_id", "timestamp", "options")),
            DbusSignalSpec("Deactivated", "osta{sv}", listOf("session_handle", "shortcut_id", "timestamp", "options")),
            DbusSignalSpec("ShortcutsChanged", "oa(sa{sv})", listOf("session_handle", "shortcuts")),
        ),
    )

    /** Closing seals, rather than cancels, the ordered signal queue; backend drains signals before IO. */
    fun attach(bus: DesktopBus): AutoCloseable {
        check(attachment == null) { "Global shortcuts protocol is already attached" }
        val queue = Channel<GlobalShortcutMessage>(Channel.UNLIMITED)
        val subscription = controller.subscribe { event ->
            check(queue.trySend(event).isSuccess) { "Global shortcuts signal attachment is closed" }
        }
        val worker = signals.launch(start = CoroutineStart.UNDISPATCHED) {
            for (event in queue) {
                try {
                    when (event) {
                        is SignalBarrier -> event.delivered.complete(Unit)
                        is GlobalShortcutEvent.Activation -> bus.emit(
                            PortalBackendService.OBJECT_PATH, INTERFACE, if (event.activated) "Activated" else "Deactivated", "osta{sv}",
                            listOf(DBusPath(event.sessionHandle), event.shortcutId, UInt64(event.timestampMillis.toString()),
                                event.activationToken?.let { mapOf("activation_token" to Variant(it)) }.orEmpty()),
                            destination = event.owner,
                        )
                        is GlobalShortcutEvent.Changed -> bus.emit(
                            PortalBackendService.OBJECT_PATH, INTERFACE, "ShortcutsChanged", "oa(sa{sv})",
                            listOf(DBusPath(event.sessionHandle), encode(event.shortcuts)), destination = event.owner,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    logger.warn("Unable to deliver global shortcut event", error)
                }
            }
        }
        val current = SignalAttachment(queue, worker)
        attachment = current
        var open = true
        return AutoCloseable {
            if (open) {
                open = false
                subscription.close()
                queue.close()
                if (attachment === current) attachment = null
            }
        }
    }

    private fun requireAttached(): SignalAttachment = attachment
        ?: throw DbusFailure("org.freedesktop.DBus.Error.Disconnected", "Global shortcuts protocol is not attached")

    private suspend fun create(call: DbusCall): PortalResponse {
        val signalAttachment = requireAttached()
        call.options(3)
        val handle = call.objectPath(0)
        val sessionHandle = call.objectPath(1)
        val identity = PortalIdentity(handle, call.string(2), sessionHandle = sessionHandle)
        return service.withRequest(identity, call.sender) {
            val portal = service.createSession(sessionHandle, call.sender, identity.appId, beforeClosed = signalAttachment::awaitSent)
            try {
                controller.createSession(portal)
                PortalResponse(0u)
            } catch (error: Throwable) {
                portal.close()
                throw error
            }
        }
    }

    private suspend fun bind(call: DbusCall): PortalResponse {
        requireAttached()
        val session = controller.requireSession(call.objectPath(1), call.sender)
        if (session.bindAttempted) invalidPortalArgument("BindShortcuts may only be called once per session")
        if (session.editing) invalidPortalArgument("The session is already being configured")
        val definitions = decodeDefinitions(call.values[2])
        call.options(4)
        session.bindAttempted = true
        session.definitions = definitions
        val identity = PortalIdentity(call.objectPath(0), session.appId, call.string(3), session.handle)
        return service.withRequest(identity, call.sender) {
            edit(session, identity, definitions, configuring = false)
        }
    }

    private suspend fun list(call: DbusCall): PortalResponse {
        requireAttached()
        val session = controller.requireSession(call.objectPath(1), call.sender)
        val identity = PortalIdentity(call.objectPath(0), session.appId, sessionHandle = session.handle)
        return service.withRequest(identity, call.sender) {
            val shortcuts = controller.list(session)
            service.ensureFrontendCaller()
            PortalResponse(0u, mapOf("shortcuts" to Variant(encode(shortcuts), "a(sa{sv})")))
        }
    }

    private suspend fun configure(call: DbusCall) {
        requireAttached()
        val session = controller.requireSession(call.objectPath(0), call.sender)
        val options = call.options(2)
        options.option<String>("activation_token")
        if (!session.bindAttempted) invalidPortalArgument("Bind shortcuts before configuring the session")
        // A session has a single UI-only Configure identity, not a fabricated Request export.
        if (session.editing && !session.configuring) invalidPortalArgument("A BindShortcuts request is still active")
        while (true) {
            val previous = session.operation ?: break
            previous.cancelAndJoin()
            service.ensureFrontendCaller()
            controller.requireSession(session.handle, call.sender)
        }
        val identity = PortalIdentity(session.handle, session.appId, call.string(1), session.handle)
        val current = checkNotNull(currentCoroutineContext()[Job])
        session.operation = current
        try {
            val parent = controller.prepareSessionDialog(identity) { current.cancel() }
            try {
                edit(session, identity, session.definitions, configuring = true)
            } finally {
                parent.close()
            }
        } finally {
            if (session.operation === current) session.operation = null
        }
    }

    private suspend fun edit(
        session: GlobalShortcutsController.Session,
        identity: PortalIdentity,
        definitions: List<GlobalShortcutDefinition>,
        configuring: Boolean,
    ): PortalResponse {
        if (session.editing) invalidPortalArgument("The session is already being configured")
        session.editing = true
        session.configuring = configuring
        val current = checkNotNull(currentCoroutineContext()[Job])
        session.operation = current
        try {
            val model = controller.model(session, definitions)
            service.ensureFrontendCaller()
            return when (val decision = dialogs.request(PortalPrompt.GlobalShortcuts(identity, model, configuring))) {
                PortalDecision.Cancelled -> PortalResponse(1u)
                is PortalDecision.Failed -> PortalResponse(2u)
                is PortalDecision.GlobalShortcuts -> {
                    service.ensureFrontendCaller()
                    val committed = controller.approve(session, definitions, decision.chords, configuring)
                    if (committed.isSuccess) PortalResponse(0u, mapOf("shortcuts" to Variant(encode(controller.list(session)), "a(sa{sv})")))
                    else PortalResponse(2u)
                }
                else -> invalidPortalArgument("Incorrect decision for a global shortcuts request")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: DbusFailure) {
            throw error
        } catch (error: Exception) {
            logger.warn("Unable to prepare global shortcut configuration", error)
            return PortalResponse(2u)
        } finally {
            session.editing = false
            session.configuring = false
            if (session.operation === current) session.operation = null
        }
    }

    private fun decodeDefinitions(value: Any?): List<GlobalShortcutDefinition> {
        val ids = HashSet<String>()
        return wireArray(value).map { item ->
            val fields = wireStruct(item, 2)
            val id = wireString(fields[0])
            if (id.isEmpty() || !ids.add(id)) invalidPortalArgument("Duplicate or empty shortcut ID")
            val properties = fields[1] as? Map<*, *> ?: invalidPortalArgument("Expected shortcut properties")
            if (properties.any { it.key !is String || it.value !is Variant<*> }) invalidPortalArgument("Invalid shortcut properties")
            @Suppress("UNCHECKED_CAST")
            val options = properties as Map<String, Variant<*>>
            val description = options.option<String>("description") ?: invalidPortalArgument("A shortcut description is required")
            if (description.isEmpty()) invalidPortalArgument("Empty shortcut description")
            GlobalShortcutDefinition(id, description, options.option<String>("preferred_trigger"))
        }
    }

    companion object {
        const val INTERFACE = "org.freedesktop.impl.portal.GlobalShortcuts"

        private fun encode(shortcuts: List<GlobalShortcutDraft>): List<PortalShortcutWire> = shortcuts.filter { it.chords.isNotEmpty() }.map {
            PortalShortcutWire(it.id, mapOf(
                "description" to Variant(it.description),
                "trigger_description" to Variant(it.chords.joinToString(" / ") { chord -> chord.label() }),
            ))
        }
    }
}

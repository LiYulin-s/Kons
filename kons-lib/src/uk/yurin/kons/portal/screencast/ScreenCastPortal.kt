package uk.yurin.kons.portal.screencast

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import uk.yurin.kons.capture.CaptureCursorMode
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.pipewire.PipeWireCaptureController
import uk.yurin.kons.pipewire.PipeWireCaptureSession
import uk.yurin.kons.pipewire.PipeWireCaptureStream
import uk.yurin.wlroots.RendererLostException
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.PortalRequestState
import uk.yurin.kons.portal.session.PortalSession
import uk.yurin.kons.portal.wire.PortalResponse
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.option

internal class PortalLogicalPair(
    @field:Position(0) val first: Int,
    @field:Position(1) val second: Int,
) : Struct()

@JvmSuppressWildcards
internal class PortalScreenCastStreamWire(
    @field:Position(0) val nodeId: UInt32,
    @field:Position(1) val properties: Map<String, Variant<*>>,
) : Struct()

/** Authenticated backend only: the official frontend owns OpenPipeWireRemote and its restricted FD. */
internal class ScreenCastPortal(
    private val service: PortalBackendService,
    private val dialogs: PortalDialogHost,
    private val scope: CoroutineScope,
    private val capture: CaptureService,
    private val controller: PipeWireCaptureController,
) : AutoCloseable {
    private enum class Phase { Created, Selected, Starting, Started, Closed }
    private class Session(val portal: PortalSession) {
        var phase = Phase.Created
        var types = 1u
        var multiple = false
        var cursorMode = CaptureCursorMode.Hidden
        var media: PipeWireCaptureSession? = null
        var subscription: AutoCloseable? = null
        var sources: List<CaptureSource> = emptyList()
    }
    private val logger = LoggerFactory.getLogger(ScreenCastPortal::class.java)
    private val sessions = LinkedHashMap<String, Session>()
    private val published = MutableStateFlow<List<ScreenCastSharingSession>>(emptyList())
    val sharing: StateFlow<List<ScreenCastSharingSession>> = published.asStateFlow()
    private var closed = false

    fun definition() = DbusInterface(
        INTERFACE,
        methods = listOf(
            service.frontendMethod("CreateSession", "oosa{sv}", "ua{sv}",
                listOf("handle", "session_handle", "app_id", "options"), listOf("response", "results")) { create(it).toReply() },
            service.frontendMethod("SelectSources", "oosa{sv}", "ua{sv}",
                listOf("handle", "session_handle", "app_id", "options"), listOf("response", "results")) { select(it).toReply() },
            service.frontendMethod("Start", "oossa{sv}", "ua{sv}",
                listOf("handle", "session_handle", "app_id", "parent_window", "options"), listOf("response", "results")) { start(it).toReply() },
        ),
        properties = mapOf(
            "version" to Variant(UInt32(6)),
            "AvailableSourceTypes" to Variant(UInt32(3)),
            "AvailableCursorModes" to Variant(UInt32(3)),
        ),
    )

    private suspend fun create(call: DbusCall): PortalResponse {
        checkOpen()
        call.options(3)
        val identity = PortalIdentity(call.objectPath(0), call.string(2), sessionHandle = call.objectPath(1))
        return service.withRequest(identity, call.sender) { request ->
            val portal = service.createSession(checkNotNull(identity.sessionHandle), call.sender, identity.appId)
            val session = Session(portal)
            sessions[portal.handle] = session
            portal.own(AutoCloseable {
                session.phase = Phase.Closed
                sessions.remove(portal.handle, session)
                session.subscription?.close()
                session.subscription = null
                session.media?.close()
                session.media = null
                publishSharing()
            })
            request.own(AutoCloseable { if (request.state == PortalRequestState.Cancelled) portal.close() })
            PortalResponse(0u, mapOf("session_id" to Variant(portal.handle)))
        }
    }

    private suspend fun select(call: DbusCall): PortalResponse {
        checkOpen()
        val session = requireSession(call)
        if (session.phase != Phase.Created) reject(session, "SelectSources must be called exactly once before Start")
        val options = call.options(3)
        try {
            val types = options.uintOption("types") ?: 1u
            if (types == 0u || types and 3u != types) reject(session, "Unsupported capture source types")
            val multiple = options.option<Boolean>("multiple") ?: false
            val mode = when (options.uintOption("cursor_mode") ?: 1u) {
                1u -> CaptureCursorMode.Hidden
                2u -> CaptureCursorMode.Embedded
                else -> reject(session, "Unsupported capture cursor mode")
            }
            val persistence = options.uintOption("persist_mode") ?: 0u
            if (persistence > 2u) reject(session, "Invalid capture persistence mode")
            options["restore_data"]?.let {
                if (it.sig != "(suv)") reject(session, "Invalid type for restore_data")
                // Stored authorization is never restored; every Start needs fresh consent.
            }
            session.types = types
            session.multiple = multiple
            session.cursorMode = mode
            session.phase = Phase.Selected
        } catch (error: Throwable) {
            session.portal.close()
            throw error
        }
        val identity = PortalIdentity(call.objectPath(0), session.portal.appId, sessionHandle = session.portal.handle)
        return try {
            service.withRequest(identity, call.sender) { request ->
                request.own(AutoCloseable { if (request.state == PortalRequestState.Cancelled) session.portal.close() })
                PortalResponse(0u)
            }
        } catch (error: Throwable) {
            session.portal.close()
            throw error
        }
    }

    private suspend fun start(call: DbusCall): PortalResponse {
        checkOpen()
        val session = requireSession(call)
        if (session.phase != Phase.Selected) reject(session, "Start requires SelectSources and may only be called once")
        call.options(4)
        session.phase = Phase.Starting
        val identity = PortalIdentity(call.objectPath(0), session.portal.appId, call.string(3), session.portal.handle)
        return try {
            service.withRequest(identity, call.sender) { request ->
                request.own(AutoCloseable { if (request.state == PortalRequestState.Cancelled) session.portal.close() })
                val model = ScreenCastSelectionModel(scope, capture, session.types, session.multiple)
                val decision = try {
                    dialogs.request(PortalPrompt.ScreenCast(identity, model))
                } finally { model.close() }
                when (decision) {
                    PortalDecision.Cancelled -> { session.portal.close(); PortalResponse(1u) }
                    is PortalDecision.Failed -> { session.portal.close(); PortalResponse(2u) }
                    is PortalDecision.ScreenCast -> {
                        service.ensureFrontendCaller()
                        requireSelectedSources(session, decision.sources)
                        val media = controller.start(session.portal.handle, decision.sources, session.cursorMode)
                        session.media = media
                        session.sources = decision.sources.toList()
                        session.subscription = media.onClosed { session.portal.close() }
                        currentCoroutineContext().ensureActive()
                        service.ensureFrontendCaller()
                        if (session.phase == Phase.Closed || media.closed) throw CancellationException("The capture session ended while starting")
                        session.phase = Phase.Started
                        publishSharing()
                        PortalResponse(0u, mapOf(
                            "streams" to Variant(media.streams.map(::encodeStream), "a(ua{sv})"),
                            "persist_mode" to Variant(UInt32(0)),
                        ))
                    }
                    else -> reject(session, "Incorrect decision for a screen sharing request")
                }
            }
        } catch (cancelled: CancellationException) {
            session.portal.close()
            throw cancelled
        } catch (invalid: DbusFailure) {
            session.portal.close()
            throw invalid
        } catch (fatal: RendererLostException) {
            session.portal.close()
            throw fatal
        } catch (error: Exception) {
            session.portal.close()
            logger.warn("Unable to start authorized screen sharing", error)
            PortalResponse(2u)
        }
    }

    private fun requireSelectedSources(session: Session, sources: List<CaptureSource>) {
        if (sources.isEmpty() || sources.distinct().size != sources.size || (!session.multiple && sources.size != 1)) {
            reject(session, "Select one or more distinct permitted capture sources")
        }
        for (source in sources) {
            val type = if (source is CaptureSource.Monitor) 1u else 2u
            if (session.types and type == 0u) reject(session, "The selected capture source type is not permitted")
            if (capture.inventory.value.sources.none { it.source == source }) reject(session, "The selected capture source is unavailable")
        }
    }

    private fun requireSession(call: DbusCall): Session {
        val handle = call.objectPath(1)
        val appId = call.string(2)
        val portal = try { service.sessions.require(handle, call.sender, appId) }
        catch (invalid: IllegalArgumentException) { invalidPortalArgument(invalid.message ?: "Unknown screen capture session") }
        return sessions[handle]?.takeIf { it.portal === portal && it.phase != Phase.Closed }
            ?: invalidPortalArgument("This is not a screen capture session")
    }

    private fun reject(session: Session, reason: String): Nothing {
        session.portal.close()
        invalidPortalArgument(reason)
    }

    private fun checkOpen() {
        if (closed) throw DbusFailure("org.freedesktop.DBus.Error.Disconnected", "The screen capture portal is closed")
    }

    fun stop(sessionHandle: String) {
        sessions[sessionHandle]?.portal?.close()
    }

    private fun publishSharing() {
        published.value = sessions.values.filter { it.phase == Phase.Started }.map { session ->
            ScreenCastSharingSession(session.portal.handle, session.portal.appId, session.sources.map { source ->
                capture.inventory.value.sources.firstOrNull { it.source == source }?.title
                    ?.takeIf { it.isNotBlank() } ?: if (source is CaptureSource.Monitor) "Monitor" else "Window"
            })
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        for (session in sessions.values.toList()) session.portal.close()
        published.value = emptyList()
    }

    companion object {
        const val INTERFACE = "org.freedesktop.impl.portal.ScreenCast"

        private fun encodeStream(stream: PipeWireCaptureStream): PortalScreenCastStreamWire {
            val properties = linkedMapOf<String, Variant<*>>(
                "source_type" to Variant(UInt32(if (stream.source is CaptureSource.Monitor) 1 else 2)),
                "size" to Variant(PortalLogicalPair(stream.logicalBounds.width, stream.logicalBounds.height), "(ii)"),
                "pipewire-serial" to Variant(UInt64(stream.serial.toString())),
            )
            if (stream.source is CaptureSource.Monitor) {
                properties["position"] = Variant(PortalLogicalPair(stream.logicalBounds.left, stream.logicalBounds.top), "(ii)")
            }
            return PortalScreenCastStreamWire(UInt32(stream.nodeId.toLong()), properties)
        }
    }
}

private fun Map<String, Variant<*>>.uintOption(name: String): UInt? {
    val variant = this[name] ?: return null
    if (variant.sig != "u" || variant.value !is UInt32) invalidPortalArgument("Invalid type for $name")
    return (variant.value as UInt32).toLong().toUInt()
}

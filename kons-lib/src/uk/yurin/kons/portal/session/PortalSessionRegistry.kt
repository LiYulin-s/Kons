package uk.yurin.kons.portal.session

import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.request.PortalRequestRegistry
import uk.yurin.kons.portal.request.portalCleanup

/** All access is confined to the compositor owner context. */
class PortalSessionRegistry(
    private val requests: PortalRequestRegistry,
    private val dialogs: PortalDialogHost,
) : AutoCloseable {
    private val sessions = LinkedHashMap<String, PortalSession>()
    private var closed = false

    /** Takes ownership of export only after creation succeeds; paths are never overwritten. */
    fun create(
        handle: String,
        owner: String,
        appId: String,
        export: AutoCloseable,
        onClosed: () -> Unit,
    ): PortalSession {
        check(!closed) { "The portal session registry is closed" }
        require(handle !in sessions) { "A portal session already exists at $handle" }
        return PortalSession(handle, owner, appId, export, onClosed, requests, dialogs, this).also {
            sessions[handle] = it
        }
    }

    fun require(handle: String, owner: String, appId: String): PortalSession {
        val session = sessions[handle]
            ?: throw IllegalArgumentException("Unknown portal session $handle")
        require(session.owner == owner) { "Portal session $handle belongs to a different frontend owner" }
        require(session.appId == appId) { "Portal session $handle belongs to a different application" }
        return session
    }

    fun closeOwner(owner: String) {
        closeMatching { it.owner == owner }
    }

    override fun close() {
        if (closed) return
        closed = true
        closeMatching { true }
    }

    internal fun remove(session: PortalSession) {
        if (sessions[session.handle] === session) sessions.remove(session.handle)
    }

    private inline fun closeMatching(predicate: (PortalSession) -> Boolean) {
        val closedSessions = sessions.values.filter(predicate)
        var failure: Throwable? = null
        for (session in closedSessions) failure = portalCleanup(failure) { session.close() }
        failure?.let { throw it }
    }
}

/** Session shutdown keeps its export alive through onClosed, then always unexports it. */
class PortalSession internal constructor(
    val handle: String,
    val owner: String,
    val appId: String,
    private val export: AutoCloseable,
    private val onClosed: () -> Unit,
    private val requests: PortalRequestRegistry,
    private val dialogs: PortalDialogHost,
    private val registry: PortalSessionRegistry,
) : AutoCloseable {
    private val resources = ArrayDeque<AutoCloseable>()
    private var closed = false

    fun own(resource: AutoCloseable) {
        if (closed) resource.close() else resources.addLast(resource)
    }

    override fun close() {
        if (closed) return
        closed = true
        registry.remove(this)
        var failure: Throwable? = null
        failure = portalCleanup(failure) { requests.cancelSession(handle) }
        failure = portalCleanup(failure) { dialogs.cancelSession(handle) }
        while (resources.isNotEmpty()) {
            val resource = resources.removeLast()
            failure = portalCleanup(failure) { resource.close() }
        }
        failure = portalCleanup(failure, onClosed)
        failure = portalCleanup(failure) { export.close() }
        failure?.let { throw it }
    }
}

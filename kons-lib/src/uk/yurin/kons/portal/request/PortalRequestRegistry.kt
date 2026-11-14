package uk.yurin.kons.portal.request

import kotlinx.coroutines.CompletableDeferred
import uk.yurin.kons.portal.dialog.PortalDialogHost

/** All access is confined to the compositor owner context. */
class PortalRequestRegistry(private val dialogs: PortalDialogHost) : AutoCloseable {
    private val requests = LinkedHashMap<String, PortalRequest>()
    private var closed = false

    /** Takes ownership of export only after registration succeeds. */
    fun register(identity: PortalIdentity, owner: String, export: AutoCloseable): PortalRequest {
        check(!closed) { "The portal request registry is closed" }
        require(identity.handle !in requests) { "A portal request already exists at ${identity.handle}" }
        return PortalRequest(identity, owner, export, dialogs, this).also {
            requests[identity.handle] = it
        }
    }

    fun require(handle: String, owner: String, appId: String? = null): PortalRequest {
        val request = requests[handle]
            ?: throw IllegalArgumentException("Unknown portal request $handle")
        require(request.owner == owner) { "Portal request $handle belongs to a different frontend owner" }
        require(appId == null || request.identity.appId == appId) {
            "Portal request $handle belongs to a different application"
        }
        return request
    }

    fun cancelOwner(owner: String) {
        cancelMatching { it.owner == owner }
    }

    fun cancelSession(handle: String) {
        cancelMatching { it.identity.sessionHandle == handle }
    }

    override fun close() {
        if (closed) return
        closed = true
        cancelMatching { true }
    }

    internal fun remove(request: PortalRequest) {
        if (requests[request.identity.handle] === request) requests.remove(request.identity.handle)
    }

    private inline fun cancelMatching(predicate: (PortalRequest) -> Boolean) {
        // Terminal cleanup removes entries and may reenter the registry through owned resources.
        val cancelled = requests.values.filter(predicate)
        var failure: Throwable? = null
        for (request in cancelled) failure = portalCleanup(failure) { request.cancel() }
        failure?.let { throw it }
    }
}

enum class PortalRequestState {
    Pending,
    Completed,
    Cancelled,
}

/** A request's first terminal transition owns all cleanup, even if a resource close fails. */
class PortalRequest internal constructor(
    val identity: PortalIdentity,
    val owner: String,
    private val export: AutoCloseable,
    private val dialogs: PortalDialogHost,
    private val registry: PortalRequestRegistry,
) {
    private val resources = ArrayDeque<AutoCloseable>()
    private val cancellation = CompletableDeferred<Unit>()

    private var currentState = PortalRequestState.Pending

    val state: PortalRequestState
        get() = currentState

    fun complete(): Boolean = finish(PortalRequestState.Completed)

    fun cancel(): Boolean = finish(PortalRequestState.Cancelled)

    /** Late resources are released immediately instead of reviving a terminal request. */
    fun own(resource: AutoCloseable) {
        if (state == PortalRequestState.Pending) resources.addLast(resource) else resource.close()
    }

    /** Returns only for cancellation; normal completion does not signal cancellation. */
    suspend fun awaitCancellation() {
        cancellation.await()
    }

    private fun finish(terminal: PortalRequestState): Boolean {
        if (state != PortalRequestState.Pending) return false
        currentState = terminal
        registry.remove(this)
        var failure: Throwable? = null
        failure = portalCleanup(failure) { dialogs.cancel(identity.handle) }
        while (resources.isNotEmpty()) {
            val resource = resources.removeLast()
            failure = portalCleanup(failure) { resource.close() }
        }
        failure = portalCleanup(failure) { export.close() }
        if (terminal == PortalRequestState.Cancelled) cancellation.complete(Unit)
        failure?.let { throw it }
        return true
    }
}

/** Preserves the first failure while ensuring subsequent cleanup is still attempted. */
internal inline fun portalCleanup(failure: Throwable?, action: () -> Unit): Throwable? = try {
    action()
    failure
} catch (error: Throwable) {
    if (failure == null) {
        error
    } else {
        if (failure !== error) failure.addSuppressed(error)
        failure
    }
}

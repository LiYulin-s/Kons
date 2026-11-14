package uk.yurin.kons.portal.support

import kotlin.coroutines.CoroutineContext
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.PortalRequestRegistry
import uk.yurin.kons.portal.request.portalCleanup
import uk.yurin.kons.portal.session.PortalSessionRegistry

internal fun accessPrompt(
    handle: String,
    appId: String = "test.app",
    session: String? = null,
    modal: Boolean = true,
) = PortalPrompt.Access(
    identity = PortalIdentity(handle, appId, sessionHandle = session),
    title = "Access request",
    subtitle = "Requested permission",
    body = "Allow this operation?",
    modal = modal,
)

/** A manually driven serial dispatcher keeps contender order explicit without timing sleeps. */
internal class PortalLifecycleTestOwner : AutoCloseable {
    private class SerialDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun drain() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private val dispatcher = SerialDispatcher()
    private val job = SupervisorJob()
    val scope = CoroutineScope(job + dispatcher)
    val dialogs = PortalDialogHost(scope)
    val requests = PortalRequestRegistry(dialogs)
    val sessions = PortalSessionRegistry(requests, dialogs)

    fun drain() = dispatcher.drain()

    fun <T> async(block: suspend CoroutineScope.() -> T): Deferred<T> = scope.async(block = block)

    fun <T> onOwner(block: () -> T): T {
        var result: Result<T>? = null
        scope.launch { result = runCatching(block) }
        drain()
        return checkNotNull(result).getOrThrow()
    }

    fun <T> completed(result: Deferred<T>): T {
        assertTrue(result.isCompleted, "The result must complete while draining the owner")
        return runBlocking { result.await() }
    }

    override fun close() {
        try {
            onOwner {
                var failure: Throwable? = null
                failure = portalCleanup(failure) { sessions.close() }
                failure = portalCleanup(failure) { requests.close() }
                failure = portalCleanup(failure) { dialogs.close() }
                failure?.let { throw it }
            }
        } finally {
            job.cancel()
            drain()
        }
    }
}

internal class PortalTestResource(
    private val name: String,
    private val events: MutableList<String>,
    private val failure: Throwable? = null,
) : AutoCloseable {
    var closes = 0
        private set

    override fun close() {
        closes++
        events += name
        failure?.let { throw it }
    }
}

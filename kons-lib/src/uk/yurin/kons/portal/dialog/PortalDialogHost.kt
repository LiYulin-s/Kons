package uk.yurin.kons.portal.dialog

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * FIFO dialog owner. Non-suspending mutations must run on the injected compositor context.
 * Requests enter that context without replacing the requesting coroutine's cancellation job.
 */
class PortalDialogHost(
    scope: CoroutineScope,
    private val beforePresent: (PortalPrompt) -> Unit = {},
) : AutoCloseable {
    private class Entry(val prompt: PortalPrompt, val holdAfterPresentation: Boolean) {
        val result = CompletableDeferred<PortalDecision>()
    }

    private val ownerContext = scope.coroutineContext.minusKey(Job)
    private val ownerJob = scope.coroutineContext[Job]
    private val pending = LinkedHashMap<String, Entry>()
    private val mutablePrompt = MutableStateFlow<PortalPrompt?>(null)
    private var active: Entry? = null
    private var presentationBarrier: Entry? = null
    private var canPresentModal = true
    private var closed = false

    val prompt: StateFlow<PortalPrompt?> = mutablePrompt.asStateFlow()

    suspend fun request(prompt: PortalPrompt): PortalDecision = enqueue(prompt, holdAfterPresentation = false) { it }

    /**
     * Keeps later portal UI out of the next normal scene recording. The prompt enters FIFO normally;
     * only its actually presented entry can hold the empty presentation slot after the decision.
     * The owner operation must finish (or be cancelled) before another prompt can be presented.
     */
    suspend fun <T> withPresentationBarrier(
        prompt: PortalPrompt,
        operation: suspend (PortalDecision) -> T,
    ): T = enqueue(prompt, holdAfterPresentation = true, operation)

    private suspend fun <T> enqueue(
        prompt: PortalPrompt,
        holdAfterPresentation: Boolean,
        operation: suspend (PortalDecision) -> T,
    ): T = withContext(ownerContext) {
        if (closed || ownerJob?.isActive == false) return@withContext operation(PortalDecision.Cancelled)
        val handle = prompt.identity.handle
        require(handle !in pending && presentationBarrier?.prompt?.identity?.handle != handle) {
            "A portal dialog already exists for request $handle"
        }
        val entry = Entry(prompt, holdAfterPresentation)
        pending[handle] = entry
        try {
            presentNext()
            operation(entry.result.await())
        } finally {
            // Old completion/cancellation may not remove a replacement or release another barrier.
            finish(entry, PortalDecision.Cancelled)
            if (presentationBarrier === entry) {
                presentationBarrier = null
                presentNext()
            }
        }
    }

    /** Only an actually presented request can be approved or denied by the UI. */
    fun complete(handle: String, decision: PortalDecision) {
        val entry = active ?: return
        if (entry.prompt.identity.handle == handle) finish(entry, decision)
    }

    fun cancel(handle: String) {
        pending[handle]?.let { finish(it, PortalDecision.Cancelled) }
    }

    fun cancelSession(handle: String) {
        val cancelled = pending.values.filter { it.prompt.identity.sessionHandle == handle }
        if (cancelled.isEmpty()) return
        for (entry in cancelled) pending.remove(entry.prompt.identity.handle)
        active?.takeIf { it.prompt.identity.sessionHandle == handle }?.let(::removeActive)
        presentNext()
        for (entry in cancelled) entry.result.complete(PortalDecision.Cancelled)
    }

    /** Gates queued modal work, without retracting an already presented dialog or bypassing FIFO. */
    fun setCanPresentModal(value: Boolean) {
        canPresentModal = value
        presentNext()
    }

    override fun close() {
        if (closed) return
        closed = true
        val cancelled = pending.values.toList()
        pending.clear()
        active = null
        presentationBarrier = null
        mutablePrompt.value = null
        for (entry in cancelled) entry.result.complete(PortalDecision.Cancelled)
    }

    private fun finish(entry: Entry, decision: PortalDecision) {
        val handle = entry.prompt.identity.handle
        if (pending[handle] !== entry) return
        pending.remove(handle)
        if (active === entry) removeActive(entry)
        entry.result.complete(decision)
        presentNext()
    }

    private fun removeActive(entry: Entry) {
        active = null
        mutablePrompt.value = null
        if (entry.holdAfterPresentation && !closed) presentationBarrier = entry
    }

    private fun presentNext() {
        while (!closed && active == null && presentationBarrier == null) {
            val next = pending.values.firstOrNull() ?: return
            if (next.prompt.modal && !canPresentModal) return
            try {
                beforePresent(next.prompt)
            } catch (cancellation: CancellationException) {
                pending.remove(next.prompt.identity.handle)
                next.result.completeExceptionally(cancellation)
                throw cancellation
            } catch (error: Exception) {
                pending.remove(next.prompt.identity.handle)
                next.result.complete(PortalDecision.Failed(error.message ?: "Unable to present portal request"))
                continue
            }
            if (pending[next.prompt.identity.handle] !== next) continue
            active = next
            mutablePrompt.value = next.prompt
        }
    }
}

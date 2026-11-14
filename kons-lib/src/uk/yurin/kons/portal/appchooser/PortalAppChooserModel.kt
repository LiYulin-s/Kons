package uk.yurin.kons.portal.appchooser

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Owner-context application selection; metadata IO never decides or launches an application. */
class PortalAppChooserModel(
    scope: CoroutineScope,
    initialChoices: List<String>,
    lastChoice: String?,
    private val lookup: suspend (List<String>) -> Map<String, PortalApplicationChoice>,
) : AutoCloseable {
    private val modelJob = SupervisorJob(scope.coroutineContext[Job])
    private val modelScope = CoroutineScope(scope.coroutineContext + modelJob)
    private val mutableState = MutableStateFlow(PortalAppChooserSnapshot())
    val state: StateFlow<PortalAppChooserSnapshot> = mutableState.asStateFlow()

    private var generation = 0L
    private var lookupJob: Job? = null
    private var closed = false

    init {
        load(initialChoices, initialLastChoice = lastChoice)
    }

    /** Removed selections disappear synchronously, before any new metadata can arrive. */
    fun updateChoices(choices: List<String>) {
        if (closed) return
        load(choices)
    }

    fun refresh() {
        if (closed) return
        load(mutableState.value.candidates.map { it.id })
    }

    fun select(id: String) {
        if (closed || !modelJob.isActive) return
        val current = mutableState.value
        if (!current.loading && current.candidates.any { it.id == id && it.available }) {
            mutableState.value = current.copy(selectedId = id)
        }
    }

    /** Revalidates the live candidate set at the actual confirmation action. */
    fun selectedChoice(): PortalApplicationChoice? {
        if (closed || !modelJob.isActive) return null
        val current = mutableState.value
        if (!current.canConfirm) return null
        return current.candidates.firstOrNull { it.id == current.selectedId }?.application
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        lookupJob?.cancel()
        modelJob.cancel()
        mutableState.value = mutableState.value.copy(selectedId = null, loading = false)
    }

    private fun load(choices: List<String>, initialLastChoice: String? = null) {
        val requestGeneration = ++generation
        lookupJob?.cancel()
        val ids = choices.distinct()
        val previous = mutableState.value
        val previousCandidates = previous.candidates.associateBy { it.id }
        mutableState.value = PortalAppChooserSnapshot(
            candidates = ids.map { id -> previousCandidates[id] ?: PortalAppChooserCandidate(id, null) },
            selectedId = previous.selectedId?.takeIf { it in ids },
            loading = true,
        )
        lookupJob = modelScope.launch {
            try {
                val metadata = lookup(ids)
                if (closed || !modelJob.isActive || generation != requestGeneration) return@launch
                val candidates = ids.map { id ->
                    val application = metadata[id]?.takeIf { id.isNotEmpty() && it.name.isNotBlank() }
                        ?.let { if (it.id == id) it else it.copy(id = id) }
                    PortalAppChooserCandidate(id, application)
                }
                val selection = (mutableState.value.selectedId ?: initialLastChoice)
                    ?.takeIf { id -> candidates.any { it.id == id && it.available } }
                mutableState.value = PortalAppChooserSnapshot(candidates, selection)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                if (closed || !modelJob.isActive || generation != requestGeneration) return@launch
                mutableState.value = PortalAppChooserSnapshot(
                    candidates = ids.map { PortalAppChooserCandidate(it, null) },
                    errorMessage = failure.message?.takeIf { it.isNotBlank() }
                        ?: failure::class.simpleName ?: "Application metadata could not be loaded",
                )
            }
        }
    }
}

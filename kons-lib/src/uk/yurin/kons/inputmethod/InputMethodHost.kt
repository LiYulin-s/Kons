// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uk.yurin.kons.inputmethod.fcitx.startFcitxInputMethod

/** Session-owned service. Native/Compose routing stays in the required base platform. */
class InputMethodHost internal constructor(
    private val parentScope: CoroutineScope,
    private val platform: InputMethodPlatform,
) : AutoCloseable {
    private val serviceJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + serviceJob)
    private val closingJob = SupervisorJob()
    private val closingScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + closingJob)
    private val stopped = CompletableDeferred<Unit>()
    private val state = MutableStateFlow(platform.uiState.value)
    val uiState: StateFlow<InputMethodUiState> = state.asStateFlow()
    private val inventory = MutableStateFlow(InputMethodValue.Methods(emptyList(), emptyList(), ""))
    val methods: StateFlow<InputMethodValue.Methods> = inventory.asStateFlow()
    private var engine: InputMethodEngine? = null
    private var registration: AutoCloseable? = null
    private var startup: Job? = null
    private var started = false
    private var closing = false
    private var startupError: InputMethodError? = null
    private var lastNonKeyboard: String? = null
    private val selection = Mutex()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            platform.uiState.collect { value ->
                if (!closing) state.value = if (startupError == null) value else value.copy(
                    availability = InputMethodAvailability.Unavailable, error = startupError,
                )
            }
        }
        // Inventory IO must not delay publishing a later preedit/candidate revision.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var previousCurrent: String? = null
            var ready = false
            platform.uiState.collect { value ->
                if (closing) return@collect
                if (value.availability == InputMethodAvailability.Ready &&
                    (!ready || value.currentInputMethod?.id != previousCurrent)) {
                    ready = true
                    previousCurrent = value.currentInputMethod?.id
                    refreshMethods()
                }
            }
        }
    }

    fun start() {
        check(!closing) { "Input method host is closing" }
        check(!started) { "Input method host has already been started" }
        started = true
        startup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val child = startFcitxInputMethod(scope)
                engine = child
                if (closing) child.close() else registration = platform.bind(child)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val error = InputMethodError(InputMethodErrorCode.Unavailable,
                    failure.message ?: "Private input method helper could not start")
                startupError = error
                state.value = platform.uiState.value.copy(availability = InputMethodAvailability.Unavailable, error = error)
                engine?.close()
            }
        }
    }

    suspend fun execute(command: InputMethodCommand): InputMethodResult {
        if (closing) return failure("Input method host is closing")
        return platform.execute(command)
    }

    fun requestPanelVisible(visible: Boolean) {
        if (!closing) platform.requestPanelVisible(visible)
    }

    suspend fun refreshMethods(): InputMethodResult {
        val result = execute(InputMethodCommand.Global(GlobalInputMethodOperation.ListInputMethods))
        val value = (result as? InputMethodResult.Success)?.value as? InputMethodValue.Methods
        if (value != null) {
            inventory.value = value
            if (lastNonKeyboard !in value.enabled) lastNonKeyboard = value.enabled.firstOrNull { it != "keyboard-us" }
            if (value.current != "keyboard-us" && value.current in value.enabled) lastNonKeyboard = value.current
        }
        return result
    }

    suspend fun setCurrent(id: String): InputMethodResult = selection.withLock { selectCurrent(id) }

    private suspend fun selectCurrent(id: String): InputMethodResult {
        val result = execute(InputMethodCommand.Global(GlobalInputMethodOperation.SetCurrentInputMethod(id)))
        if (result is InputMethodResult.Success) {
            if (id != "keyboard-us") lastNonKeyboard = id
            refreshMethods()
        }
        return result
    }

    suspend fun setEnabled(ids: List<String>): InputMethodResult = selection.withLock {
        val result = execute(InputMethodCommand.Global(GlobalInputMethodOperation.SetEnabledInputMethods(ids)))
        if (result is InputMethodResult.Success) refreshMethods()
        result
    }

    suspend fun toggle(): InputMethodResult = selection.withLock {
        val refresh = refreshMethods()
        if (refresh is InputMethodResult.Failure) return@withLock refresh
        val methods = inventory.value
        val desired = if (methods.current == "keyboard-us") {
            lastNonKeyboard?.takeIf { it in methods.enabled } ?: "keyboard-us"
        } else "keyboard-us"
        if (desired in methods.enabled) selectCurrent(desired) else InputMethodResult.Success()
    }

    suspend fun next(): InputMethodResult = selection.withLock {
        val refresh = refreshMethods()
        if (refresh is InputMethodResult.Failure) return@withLock refresh
        val methods = inventory.value
        if (methods.enabled.isEmpty()) return@withLock failure("No input methods are enabled")
        val index = methods.enabled.indexOf(methods.current)
        selectCurrent(methods.enabled[(index + 1).mod(methods.enabled.size)])
    }

    override fun close() {
        if (closing) return
        closing = true
        startup?.cancel()
        val bound = registration
        registration = null
        var closeFailure: Throwable? = null
        try {
            // Closing the binding revokes target delivery immediately, then sends the
            // coordinator-owned Shutdown while its sole reply collector is still alive.
            if (bound != null) bound.close() else engine?.close()
        } catch (failure: Throwable) {
            closeFailure = failure
            engine?.close()
        }
        state.value = state.value.copy(target = null, preedit = null, candidates = null,
            availability = InputMethodAvailability.Closed)
        closingScope.launch {
            try {
                startup?.join()
                engine?.awaitClosed()
                closeFailure?.let { throw it }
                stopped.complete(Unit)
            } catch (failure: Throwable) {
                stopped.completeExceptionally(failure)
            } finally {
                scope.cancel()
                closingJob.complete()
            }
        }
    }

    suspend fun awaitClosed() { stopped.await() }

    private fun failure(message: String) = InputMethodResult.Failure(
        InputMethodError(InputMethodErrorCode.Unavailable, message),
    )
}

@Composable
fun rememberInputMethodHost(parentScope: CoroutineScope): InputMethodHost {
    val platform = LocalInputMethodPlatform.current
    return remember(parentScope, platform) { InputMethodHost(parentScope, platform) }
}

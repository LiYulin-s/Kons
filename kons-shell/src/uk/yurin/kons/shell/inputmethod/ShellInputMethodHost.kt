// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.inputmethod

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodHost
import uk.yurin.kons.inputmethod.InputMethodInfo
import uk.yurin.kons.inputmethod.InputMethodPlatform
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodUiState
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputSource
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.LocalInputMethodPlatform
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.ui.ImeActionMenuState
import uk.yurin.kons.inputmethod.ui.ImeGesture
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.scope.InputMethodCatalog
import uk.yurin.kons.scope.InputMethodSessionState
import uk.yurin.kons.scope.InputMethodStatus
import uk.yurin.kons.scope.InputMethodSummary

/** Presentation policy only. Every edit still passes through the one platform coordinator. */
@Stable
internal class ShellInputMethodHost(
    val service: InputMethodHost,
    val platform: InputMethodPlatform,
    private val parentScope: CoroutineScope,
) : ImeUiController, AutoCloseable {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    override val uiState = service.uiState
    override val methods = service.methods
    private val sdkStateFlow = MutableStateFlow(projectSessionState(uiState.value))
    val sdkState: StateFlow<InputMethodSessionState> = sdkStateFlow.asStateFlow()
    private val sdkMethodsFlow = MutableStateFlow(projectCatalog(methods.value))
    val sdkMethods: StateFlow<InputMethodCatalog> = sdkMethodsFlow.asStateFlow()
    val presentation = InputMethodPresentation()
    private var modeValue by mutableStateOf(OskMode.AutoTouch)
    val mode: OskMode get() = modeValue
    var wantsPanel by mutableStateOf(false)
        private set
    override val panelVisible: Boolean get() = wantsPanel && presentation.panelBounds != null
    private var candidatesExpanded by mutableStateOf(false)
    override val expandedCandidates: Boolean get() = candidatesExpanded
    private var activeMenu by mutableStateOf<ImeActionMenuState?>(null)
    override val actionMenu: ImeActionMenuState? get() = activeMenu
    private var selectorVisible by mutableStateOf(false)
    override var selectorOpen: Boolean
        get() = selectorVisible
        set(value) {
            selectorVisible = value
            if (value) activeMenu = null
        }
    override var outsidePressSerial by mutableStateOf(0L)
        private set
    override var interactionError by mutableStateOf<String?>(null)
        private set
    private var manualHidden = false
    private var softwareHidden = false
    private var manualOpen = false
    private var explicitShow = false
    private var touchShow = false
    private var lastTouchActivation = -1L
    private var lastActivation = -1L
    private var lastPanelRequest = 0L
    private var lastSelectorRequest = 0L
    private var lastPhysicalInput = 0L
    private var closed = false
    private var lastTarget: InputTargetToken? = null
    private var requestedCandidateMode = CandidateMode.Paged
    private val regions = LinkedHashMap<Any, Rect>()
    private val pressed = LinkedHashMap<Long, PressedKey>()
    private val hitBinding = platform.bindUiHitTest { x, y -> hitTest(Offset(x, y)) }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            uiState.collect { state ->
                sdkStateFlow.value = projectSessionState(state)
                if (state.target != lastTarget) {
                    lastTarget = state.target
                    candidatesExpanded = false
                    requestedCandidateMode = CandidateMode.Paged
                    interactionError = null
                    activeMenu = null
                    if (state.target == null && !manualOpen) explicitShow = false
                }
                val menu = activeMenu
                if (state.contentType.protected || menu != null && menu.index != null &&
                    (state.candidates?.candidateRevision != menu.revision || state.candidates?.mode != menu.mode)
                ) {
                    activeMenu = null
                }
                if (state.activationSerial != lastActivation) {
                    lastActivation = state.activationSerial
                    softwareHidden = false
                    if (state.target != null && state.contentType.editable &&
                        state.activationSource == InputSource.Touch && state.activationInputSerial > lastTouchActivation
                    ) {
                        lastTouchActivation = state.activationInputSerial
                        manualHidden = false
                        touchShow = true
                    } else touchShow = false
                }
                if (state.panelRequestSerial != lastPanelRequest) {
                    lastPanelRequest = state.panelRequestSerial
                    explicitShow = state.panelRequested
                    softwareHidden = !state.panelRequested
                    if (state.panelRequested) manualHidden = false else touchShow = false
                }
                if (state.selectorRequestSerial != lastSelectorRequest) {
                    lastSelectorRequest = state.selectorRequestSerial
                    selectorOpen = true
                }
                updateVisibility(state)
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            methods.collect { catalog ->
                sdkMethodsFlow.value = projectCatalog(catalog)
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            platform.interaction.collect { input ->
                if (input.source == InputSource.PhysicalKeyboard && input.serial != lastPhysicalInput) {
                    lastPhysicalInput = input.serial
                    if (mode == OskMode.AutoTouch) {
                        manualOpen = false
                        explicitShow = false
                        touchShow = false
                        updateVisibility(uiState.value)
                    }
                }
            }
        }
    }

    fun setMode(value: OskMode) {
        modeValue = value
        updateVisibility(uiState.value)
    }

    fun show() {
        manualHidden = false
        softwareHidden = false
        manualOpen = true
        explicitShow = true
        service.requestPanelVisible(true)
        updateVisibility(uiState.value)
    }

    fun hide() {
        selectorOpen = false
        activeMenu = null
        manualHidden = true
        softwareHidden = true
        manualOpen = false
        explicitShow = false
        touchShow = false
        service.requestPanelVisible(false)
        updateVisibility(uiState.value)
    }

    override fun hidePanel() = hide()

    fun toggle() {
        if (panelVisible) hide() else show()
    }

    override fun openSelector() {
        selectorOpen = true
    }

    override fun dismissSelector() {
        selectorOpen = false
    }

    override fun showActionMenu(menu: ImeActionMenuState?) {
        activeMenu = menu
    }

    fun outsidePointerPressed() {
        selectorOpen = false
        activeMenu = null
        outsidePressSerial = Math.incrementExact(outsidePressSerial)
    }

    private fun updateVisibility(state: InputMethodUiState) {
        val editable = state.target != null && state.contentType.editable
        val requested = !manualHidden && !softwareHidden && when (mode) {
            OskMode.AutoTouch -> explicitShow || touchShow && editable
            OskMode.Always -> explicitShow || editable
            OskMode.Manual -> explicitShow
        }
        if (wantsPanel && !requested) setExpandedCandidates(false)
        if (wantsPanel != requested) activeMenu = null
        wantsPanel = requested
    }

    override fun updateHitRegion(id: Any, bounds: Rect?) {
        if (bounds == null || bounds.width <= 0f || bounds.height <= 0f) regions.remove(id)
        else regions[id] = bounds
    }

    fun hitTest(position: Offset): Boolean = !closed && presentation.outputBounds != null &&
        regions.values.any { it.contains(position) }

    override fun beginGesture(): ImeGesture? {
        if (closed || presentation.outputBounds == null) return null
        val target = uiState.value.target ?: return null
        val sequence = nextSequence.incrementAndGet()
        check(sequence > 0) { "Input gesture identities exhausted" }
        return ImeGesture(target, sequence)
    }

    override fun isCurrent(gesture: ImeGesture): Boolean =
        !closed && presentation.outputBounds != null && uiState.value.target == gesture.target

    override suspend fun execute(command: InputMethodCommand): InputMethodResult = service.execute(command)

    override fun key(gesture: ImeGesture, keysym: Int, states: UInt, down: Boolean): Job? {
        if (down && !isCurrent(gesture)) return null
        if (down) pressed[gesture.sequenceId] = PressedKey(gesture, keysym, states)
        else pressed.remove(gesture.sequenceId)
        return (if (closed) parentScope else scope).launch(start = CoroutineStart.UNDISPATCHED) {
            report(execute(InputMethodCommand.VirtualKey(gesture.target, gesture.sequenceId, keysym, states, down)))
        }
    }

    override fun tap(gesture: ImeGesture, keysym: Int, states: UInt): Job? {
        if (!isCurrent(gesture)) return null
        // Queue the whole pair before another UI/physical event can overtake it.
        // Waiting for down's ACK before enqueueing up would interleave swipe taps.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            report(execute(InputMethodCommand.VirtualKey(gesture.target, gesture.sequenceId, keysym, states, true)))
        }
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            report(execute(InputMethodCommand.VirtualKey(gesture.target, gesture.sequenceId, keysym, states, false)))
        }
    }

    override fun commit(gesture: ImeGesture, text: String): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        if (isCurrent(gesture)) report(execute(InputMethodCommand.CommitLiteral(gesture.target, text)))
    }

    override fun targetCommand(gesture: ImeGesture, operation: TargetInputMethodOperation): Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (isCurrent(gesture)) report(execute(InputMethodCommand.Targeted(gesture.target, operation)))
        }

    fun activateStatus(gesture: ImeGesture, actionId: Int) =
        targetCommand(gesture, TargetInputMethodOperation.ActivateStatusAction(actionId))

    override fun activateNamedStatus(gesture: ImeGesture, icon: String) {
        val action = uiState.value.statusActions.firstOrNull { it.icon == icon && !it.isSeparator }
        if (action == null) interactionError = "This engine action is unavailable for the current target"
        else activateStatus(gesture, action.id)
    }

    override fun setExpandedCandidates(expanded: Boolean) {
        val token = uiState.value.target
        if (token == null || uiState.value.contentType.protected) {
            candidatesExpanded = false
            requestedCandidateMode = CandidateMode.Paged
            return
        }
        val desired = if (expanded) CandidateMode.Bulk else CandidateMode.Paged
        if (requestedCandidateMode == desired) return
        requestedCandidateMode = desired
        if (!expanded) candidatesExpanded = false
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = execute(InputMethodCommand.Targeted(token, TargetInputMethodOperation.SetCandidateMode(desired)))
            if (uiState.value.target == token && requestedCandidateMode == desired) {
                if (result is InputMethodResult.Success) candidatesExpanded = expanded
                else requestedCandidateMode = uiState.value.candidates?.mode ?: CandidateMode.Paged
            }
            report(result)
        }
    }

    override fun selectInputMethod(id: String) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            report(service.setCurrent(id))
            selectorOpen = false
        }
    }

    override fun nextInputMethod() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { report(service.next()) }
    }

    fun toggleInputMethod() = scope.launch(start = CoroutineStart.UNDISPATCHED) { report(service.toggle()) }

    private fun report(result: InputMethodResult) {
        if (result is InputMethodResult.Success) interactionError = null
        if (result is InputMethodResult.Failure && result.error.code != InputMethodErrorCode.StaleContext) {
            interactionError = result.error.message
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        for (key in pressed.values) parentScope.launch {
            service.execute(InputMethodCommand.VirtualKey(key.gesture.target, key.gesture.sequenceId, key.keysym, key.states, false))
        }
        pressed.clear()
        hitBinding.close()
        platform.reportPanelVisible(false)
        regions.clear()
        presentation.close()
        scope.cancel()
    }

    private data class PressedKey(val gesture: ImeGesture, val keysym: Int, val states: UInt)
    private companion object {
        val nextSequence = AtomicLong()

        fun projectSessionState(uiState: InputMethodUiState): InputMethodSessionState = InputMethodSessionState(
            status = when (uiState.availability) {
                InputMethodAvailability.Starting -> InputMethodStatus.Starting
                InputMethodAvailability.Ready -> InputMethodStatus.Ready
                InputMethodAvailability.Unavailable -> InputMethodStatus.Unavailable
                InputMethodAvailability.Closed -> InputMethodStatus.Closed
            },
            currentMethod = uiState.currentInputMethod?.toSummary(),
            panelVisible = uiState.panelVisible,
            errorMessage = uiState.error?.message,
        )

        fun projectCatalog(catalog: InputMethodValue.Methods): InputMethodCatalog = InputMethodCatalog(
            available = catalog.available.map { it.toSummary() },
            enabled = catalog.enabled,
            current = catalog.current,
        )

        fun InputMethodInfo.toSummary(): InputMethodSummary = InputMethodSummary(
            id = id,
            name = name,
            nativeName = nativeName,
            label = label,
            languageCode = languageCode,
        )
    }
}

internal val LocalShellInputMethod = staticCompositionLocalOf<ShellInputMethodHost> {
    error("Shell input UI requires its session input method host")
}

@Composable
internal fun rememberShellInputMethodHost(service: InputMethodHost, scope: CoroutineScope): ShellInputMethodHost {
    val platform = LocalInputMethodPlatform.current
    val host = remember(service, platform, scope) { ShellInputMethodHost(service, platform, scope) }
    DisposableEffect(host) { onDispose { host.close() } }
    return host
}

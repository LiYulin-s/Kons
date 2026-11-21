// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package uk.yurin.kons.inputmethod

import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.PlatformTextInputService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import uk.yurin.kons.window.WindowId

/** All state, callbacks, and queue decisions belong to the compositor owner thread. */
internal class InputMethodCoordinator(
    parentScope: CoroutineScope,
    private val assertOwner: () -> Unit,
    private val pendingChanged: (Boolean) -> Unit,
) : InputMethodPlatform, AutoCloseable {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private val state = MutableStateFlow(InputMethodUiState())
    override val uiState: StateFlow<InputMethodUiState> = state.asStateFlow()
    private val inputInteraction = MutableStateFlow(InputInteraction())
    override val interaction: StateFlow<InputInteraction> = inputInteraction.asStateFlow()
    private var uiHitTest: ((Float, Float) -> Boolean)? = null
    private var actualPanelVisible = false
    override var nativeWindowId: WindowId? = null
        internal set
    private val queue = Channel<Work>(QUEUE_LIMIT)
    private var inputCount = 0
    private val inputOrder = ArrayDeque<Work>()
    private var inputDeadline: Job? = null
    private var nextContext = 0L
    private var nextGeneration = 0L
    private var nextRequest = 0L
    private var session: Session? = null
    private var binding: Binding? = null
    private var closed = false
    private var currentWork: Work? = null
    private val pending = HashMap<Long, Pending>()
    private val virtualHeld = HashMap<Long, VirtualLease>()
    private val virtualReleased = HashSet<Long>()
    private val virtualRepeats = HashMap<Long, Job>()
    private var suppressEventsFor: InputTargetToken? = null

    /** Installed by the keyboard router; never invoked for a different target token. */
    var forwardKey: ((InputTargetToken, InputMethodEvent.ForwardKey) -> Unit)? = null
    var routesInvalidated: (() -> Unit)? = null
    var virtualRepeatPolicy: ((Int) -> KeyRepeatPolicy)? = null

    private val compose = ComposeInputMethodAdapter(scope, ::activate, ::targetChanged, ::requestPanelVisible)
    override val textInputService: PlatformTextInputService get() = compose.textInputService

    private val worker = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        for (work in queue) {
            currentWork = work
            val result = try {
                work.action()
            } catch (cancelled: CancellationException) {
                work.finish(unavailable("Input operation cancelled"))
                throw cancelled
            } catch (_: IllegalArgumentException) {
                InputMethodResult.Failure(InputMethodError(InputMethodErrorCode.InvalidMessage, "Invalid input operation"))
            } catch (_: Throwable) {
                fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input operation failed"))
                unavailable("Input operation failed")
            }
            work.finish(result)
            currentWork = null
        }
    }

    override fun bind(engine: InputMethodEngine): AutoCloseable {
        assertOwner()
        check(!closed) { "Input platform is closed" }
        check(binding == null) { "An input engine is already bound" }
        val owner = Binding(engine)
        binding = owner
        state.value = state.value.copy(availability = InputMethodAvailability.Starting, error = null)
        owner.collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                engine.messages.collect { message ->
                    assertOwner()
                    if (binding === owner && !owner.failed) receive(message)
                }
                if (binding === owner && !owner.stopping && !owner.failed) {
                    fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input helper disconnected"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (binding === owner && !owner.stopping) {
                    fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input helper transport failed"))
                }
            }
        }
        enqueue(Work(false, action = {
            val result = request(InputTargetToken.Global, GlobalInputMethodOperation.Hello)
            val hello = (result as? InputMethodResult.Success)?.value as? InputMethodValue.Hello
            if (hello == null || hello.version != 1 || hello.state != InputMethodAvailability.Ready) {
                fault((result as? InputMethodResult.Failure)?.error ?:
                    InputMethodError(InputMethodErrorCode.Unavailable, "Input helper is not ready"))
            } else {
                owner.ready = true
                state.value = state.value.copy(availability = InputMethodAvailability.Ready, error = null)
                session?.let(::establish)
            }
            result
        }))
        return AutoCloseable {
            assertOwner()
            if (binding === owner && !owner.stopping) {
                owner.stopping = true
                owner.ready = false
                revoke(InputMethodError(InputMethodErrorCode.Unavailable, "Input engine unbound"))
                state.value = state.value.copy(availability = InputMethodAvailability.Closed)
                enqueue(Work(false, action = {
                    try {
                        if (owner.failed) unavailable("Input helper is unavailable")
                        else request(InputTargetToken.Global, GlobalInputMethodOperation.Shutdown)
                    } finally {
                        owner.engine.close()
                        owner.collector?.cancel()
                        if (binding === owner) binding = null
                    }
                }))
            }
        }
    }

    override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing = compose.startInputMethod(request)

    override fun afterLayout() {
        assertOwner()
        if (closed) return
        compose.afterLayout()
        session?.let { if (it.target.refresh()) targetChanged(it.target) }
    }

    internal fun activate(target: TextInputTarget): AutoCloseable {
        assertOwner()
        check(!closed)
        if (target is ComposeTextInputTarget) nativeWindowId = null
        replaceSession(target, activation = true)
        return AutoCloseable {
            assertOwner()
            if (session?.target === target) replaceSession(null)
        }
    }

    private fun replaceSession(target: TextInputTarget?, activation: Boolean = false) {
        val old = session
        session = null
        nextGeneration = Math.incrementExact(nextGeneration)
        clearVirtualKeys()
        routesInvalidated?.invoke()
        old?.target?.clearPreedit()
        state.value = state.value.copy(target = null, preedit = null, candidates = null, caret = null, statusActions = emptyList())
        if (old != null && old.created) {
            enqueueLifecycle(old.token, TargetInputMethodOperation.Reset)
            enqueueLifecycle(old.token, TargetInputMethodOperation.DeactivateContext)
            enqueueLifecycle(old.token, TargetInputMethodOperation.DestroyContext)
        }
        if (target == null || !target.isAlive) return
        nextContext = Math.incrementExact(nextContext)
        val current = Session(target, InputTargetToken(nextContext, nextGeneration))
        session = current
        target.refresh()
        val interaction = inputInteraction.value
        state.value = state.value.copy(
            target = current.token, caret = target.caret, contentType = target.contentType,
            activationSerial = if (activation) Math.incrementExact(state.value.activationSerial) else state.value.activationSerial,
            activationSource = if (activation) interaction.source else state.value.activationSource,
            activationInputSerial = if (activation) interaction.serial else state.value.activationInputSerial,
        )
        if (binding?.ready == true) establish(current)
    }

    /** A grab/focus boundary invalidates gestures before any later engine callback can apply. */
    internal fun invalidateRoutes() {
        assertOwner()
        if (!closed) replaceSession(session?.target)
    }

    private fun establish(current: Session) {
        if (!engineEligible(current.target) || !current.target.isAlive || current.establishQueued) return
        current.establishQueued = true
        enqueue(Work(false, { current.establishQueued = false }, action = {
            if (!isCurrent(current.token)) return@Work stale()
            val created = request(current.token, TargetInputMethodOperation.CreateContext(current.target.appId))
            if (created is InputMethodResult.Failure) return@Work created
            if (!isCurrent(current.token)) {
                request(current.token, TargetInputMethodOperation.DestroyContext)
                return@Work stale()
            }
            current.created = true
            val configured = update(current)
            if (configured is InputMethodResult.Failure) return@Work configured
            if (!isCurrent(current.token)) return@Work stale()
            request(current.token, TargetInputMethodOperation.ActivateContext)
        }))
    }

    internal fun targetChanged(target: TextInputTarget) {
        assertOwner()
        val current = session?.takeIf { it.target === target } ?: return
        state.value = state.value.copy(caret = target.caret, contentType = target.contentType)
        if (!engineEligible(target) && current.created) {
            replaceSession(target)
            return
        }
        if (engineEligible(target) && binding?.ready == true && !current.created) {
            establish(current)
            return
        }
        if (current.created && engineEligible(target)) {
            val snapshot = contextSnapshot(current)
            if (snapshot == current.lastQueuedUpdate) return
            current.lastQueuedUpdate = snapshot
            enqueue(Work(false, action = {
                if (isCurrent(current.token)) update(current, snapshot) else stale()
            }))
        }
    }

    private fun contextSnapshot(current: Session): TargetInputMethodOperation.UpdateContext =
        TargetInputMethodOperation.UpdateContext(
            current.target.surrounding,
            current.target.contentType.purpose,
            current.target.contentType.hints,
            current.target.capabilities,
            current.target.caret,
            actualPanelVisible,
        )

    private suspend fun update(
        current: Session,
        value: TargetInputMethodOperation.UpdateContext = contextSnapshot(current),
    ): InputMethodResult {
        if (!isCurrent(current.token) || !engineEligible(current.target)) return stale()
        if (value == current.lastUpdate) return InputMethodResult.Success()
        val result = request(current.token, value)
        if (result is InputMethodResult.Success) current.lastUpdate = value
        return result
    }

    override fun requestPanelVisible(visible: Boolean) {
        assertOwner()
        if (closed) return
        state.value = state.value.copy(panelRequested = visible,
            panelRequestSerial = Math.incrementExact(state.value.panelRequestSerial))
    }

    override fun reportPanelVisible(visible: Boolean) {
        assertOwner()
        if (closed || actualPanelVisible == visible) return
        actualPanelVisible = visible
        state.value = state.value.copy(panelVisible = visible)
        session?.let { targetChanged(it.target) }
    }

    override fun bindUiHitTest(contains: (Float, Float) -> Boolean): AutoCloseable {
        assertOwner()
        check(uiHitTest == null) { "Input method UI is already bound" }
        uiHitTest = contains
        return AutoCloseable {
            assertOwner()
            if (uiHitTest === contains) uiHitTest = null
        }
    }

    internal fun pointerPosition(x: Float, y: Float) {
        if (!closed) inputInteraction.value = inputInteraction.value.copy(x = x, y = y)
    }

    internal fun pointerActivated(source: InputSource, x: Float, y: Float) {
        assertOwner()
        if (closed) return
        if (uiHitTest?.invoke(x, y) == true) {
            pointerPosition(x, y)
            return
        }
        inputInteraction.value = InputInteraction(source,
            Math.incrementExact(inputInteraction.value.serial), x, y)
    }

    internal fun physicalKeyActivated() {
        assertOwner()
        if (!closed) inputInteraction.value = inputInteraction.value.copy(
            source = InputSource.PhysicalKeyboard, serial = Math.incrementExact(inputInteraction.value.serial),
        )
    }

    /** False means the router must continue its real local/raw route immediately. */
    internal fun offerKey(
        key: TargetInputMethodOperation.Key,
        eligible: () -> Boolean = { true },
        completion: (InputMethodResult) -> Unit,
    ): Boolean {
        assertOwner()
        val current = session ?: return false
        if (closed || binding?.ready != true || !engineEligible(current.target)) return false
        enqueue(Work(true, completion, action = {
            if (!isCurrent(current.token) || !eligible()) stale() else request(current.token, key)
        }))
        return true
    }

    /** Modifier snapshots use the same FIFO as keys; callers capture values, never FFM events. */
    internal fun ordered(action: () -> Unit) {
        assertOwner()
        if (closed) return
        if (inputCount == 0) action() else enqueue(Work(false, action = {
            action()
            InputMethodResult.Success()
        }))
    }

    internal fun fallbackKey(key: TargetInputMethodOperation.Key): Boolean {
        assertOwner()
        return session?.target?.takeIf { it.isAlive }?.fallbackKey(key) ?: false
    }

    override suspend fun execute(command: InputMethodCommand): InputMethodResult {
        assertOwner()
        if (closed) return unavailable("Input platform is closed")
        if (binding?.stopping == true) return unavailable("Input engine is stopping")
        val token = when (command) {
            is InputMethodCommand.Global -> null
            is InputMethodCommand.Targeted -> command.target
            is InputMethodCommand.VirtualKey -> command.target
            is InputMethodCommand.CommitLiteral -> command.target
        }
        if (token != null && !isCurrent(token)) return stale()
        if (command is InputMethodCommand.VirtualKey) {
            if (command.pressed) virtualReleased.remove(command.sequenceId)
            else {
                virtualReleased.add(command.sequenceId)
                virtualRepeats.remove(command.sequenceId)?.cancel()
            }
        }
        val result = CompletableDeferred<InputMethodResult>()
        val isInput = command is InputMethodCommand.VirtualKey || command is InputMethodCommand.CommitLiteral ||
            command is InputMethodCommand.Targeted
        enqueue(Work(isInput, { result.complete(it) }, action = {
            if (token != null && !isCurrent(token)) return@Work stale()
            when (command) {
                is InputMethodCommand.Global -> {
                    if (command.operation is GlobalInputMethodOperation.SetCurrentInputMethod ||
                        command.operation is GlobalInputMethodOperation.SetEnabledInputMethods) {
                        replaceSession(session?.target)
                    }
                    if (command.operation == GlobalInputMethodOperation.Shutdown) binding?.stopping = true
                    request(InputTargetToken.Global, command.operation)
                }
                is InputMethodCommand.Targeted -> {
                    if (session?.target?.let(::engineEligible) != true) {
                        unavailable("Engine operations are unavailable for this input target")
                    } else request(command.target, command.operation)
                }
                is InputMethodCommand.VirtualKey -> virtualKey(command)
                is InputMethodCommand.CommitLiteral -> literal(command)
            }
        }))
        return result.await()
    }

    private suspend fun virtualKey(command: InputMethodCommand.VirtualKey): InputMethodResult {
        val current = session ?: return stale()
        val previous = virtualHeld[command.sequenceId]
        if (!command.pressed && previous == null) return stale()
        val lease = previous ?: VirtualLease(command).also { virtualHeld[command.sequenceId] = it }
        require(lease.press.keysym == command.keysym) { "A virtual gesture cannot change its key" }
        if (previous == null) lease.engineOwned = engineEligible(current.target) && binding?.ready == true
        val repeat = command.pressed && previous != null
        if (repeat && lease.disposition == VirtualDisposition.Native) return InputMethodResult.Success(InputMethodValue.Key(true))
        val symbol = command.keysym.toUInt().toLong()
        val unicode = textScalarForKeysym(symbol)
        val key = TargetInputMethodOperation.Key(
            InputKeySource.Osk, command.sequenceId, 0, 0, symbol, unicode,
            (command.states or KeyState.Virtual.state or (if (repeat) KeyState.Repeat.state else 0u)).toLong(),
            command.pressed, repeat, System.nanoTime() / 1_000_000,
        )
        try {
            val result = if (lease.engineOwned && binding?.ready == true) request(command.target, key)
                else InputMethodResult.Success(InputMethodValue.Key(false))
            if (result is InputMethodResult.Failure) return result
            if (!isCurrent(command.target)) return stale()
            val consumed = ((result as InputMethodResult.Success).value as? InputMethodValue.Key)?.consumed == true
            if (!command.pressed) {
                if (lease.disposition == VirtualDisposition.Local || lease.disposition == VirtualDisposition.Native) {
                    current.target.fallbackKey(key)
                }
                return InputMethodResult.Success(InputMethodValue.Key(true))
            }
            val accepted = if (consumed) true else if (repeat && lease.disposition == VirtualDisposition.Engine) {
                // An engine-owned press has no raw client-held key. Unconsumed
                // repeats therefore form complete taps, never an orphan tail.
                val pressed = current.target.fallbackKey(key.copy(repeat = false))
                if (pressed) current.target.fallbackKey(key.copy(pressed = false, repeat = false))
                pressed
            } else current.target.fallbackKey(key)
            if (!repeat) {
                lease.disposition = when {
                    consumed -> VirtualDisposition.Engine
                    !accepted -> VirtualDisposition.Dropped
                    current.target.ownsLocalKeyRepeat -> VirtualDisposition.Local
                    else -> VirtualDisposition.Native
                }
                if (accepted) startVirtualRepeat(lease)
            }
            return InputMethodResult.Success(InputMethodValue.Key(accepted))
        } finally {
            if (!command.pressed) {
                virtualHeld.remove(command.sequenceId)
                virtualReleased.remove(command.sequenceId)
                virtualRepeats.remove(command.sequenceId)?.cancel()
            }
        }
    }

    private fun startVirtualRepeat(lease: VirtualLease) {
        val press = lease.press
        if (press.keysym != 0xff08 || press.sequenceId in virtualReleased ||
            lease.disposition != VirtualDisposition.Engine && lease.disposition != VirtualDisposition.Local) return
        val policy = virtualRepeatPolicy?.invoke(press.keysym) ?: return
        val repeating = repeatKey(scope, policy,
            active = { isCurrent(press.target) && press.sequenceId !in virtualReleased && virtualHeld[press.sequenceId] === lease },
            tick = {
                enqueue(Work(true, action = {
                    if (isCurrent(press.target) && press.sequenceId !in virtualReleased && virtualHeld[press.sequenceId] === lease)
                        virtualKey(press) else stale()
                }))
            },
        )
        if (repeating != null) virtualRepeats[press.sequenceId] = repeating
    }

    private fun clearVirtualKeys() {
        virtualRepeats.values.forEach { it.cancel() }
        virtualRepeats.clear()
        virtualReleased.clear()
        virtualHeld.clear()
    }

    private suspend fun literal(command: InputMethodCommand.CommitLiteral): InputMethodResult {
        val current = session ?: return stale()
        current.target.commitLiteral(command.text)
        state.value = state.value.copy(preedit = null, candidates = null)
        if (current.created && binding?.ready == true) {
            suppressEventsFor = command.target
            val reset = try { request(command.target, TargetInputMethodOperation.Reset) }
            finally { suppressEventsFor = null }
            if (reset is InputMethodResult.Failure) return reset
            if (isCurrent(command.target)) {
                current.target.refresh()
                return update(current)
            }
        }
        return InputMethodResult.Success()
    }

    private fun enqueueLifecycle(token: InputTargetToken, operation: TargetInputMethodOperation) {
        enqueue(Work(false, action = { request(token, operation) }))
    }

    private fun enqueue(work: Work) {
        if (closed) { work.finish(unavailable("Input platform is closed")); return }
        if (work.input) {
            if (inputCount >= QUEUE_LIMIT) {
                fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input queue overflow"))
                work.finish(unavailable("Input queue overflow"))
                return
            }
            inputCount++
            work.counted = true
            inputOrder.addLast(work)
            if (inputCount == 1) armInputDeadline()
            if (inputCount == 1) pendingChanged(true)
        }
        if (!queue.trySend(work).isSuccess) {
            fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input queue overflow"))
            work.finish(unavailable("Input queue overflow"))
        }
    }

    private fun armInputDeadline() {
        inputDeadline?.cancel()
        val oldest = inputOrder.firstOrNull() ?: return
        if (closed || binding?.ready != true) return
        inputDeadline = scope.launch {
            val remaining = (oldest.enqueuedNanos + 2_000_000_000L - System.nanoTime()) / 1_000_000
            if (remaining > 0) delay(remaining)
            if (inputOrder.firstOrNull() === oldest) {
                fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input delivery timed out"))
            }
        }
    }

    private suspend fun request(token: InputTargetToken, operation: InputMethodOperation): InputMethodResult {
        val owner = binding?.takeUnless { it.failed } ?: return unavailable("Input helper is unavailable")
        nextRequest = Math.incrementExact(nextRequest)
        val id = nextRequest
        val deferred = CompletableDeferred<InputMethodResult>()
        pending[id] = Pending(token, deferred)
        return try {
            withTimeout(when (operation) {
                is TargetInputMethodOperation.Key -> 2_000L
                GlobalInputMethodOperation.Shutdown -> 5_000L
                else -> 30_000L
            }) {
                owner.engine.send(InputMethodRequest(id, token, operation))
                deferred.await()
            }
        } catch (_: TimeoutCancellationException) {
            fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input helper timed out"))
            unavailable("Input helper timed out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            fault(InputMethodError(InputMethodErrorCode.Unavailable, "Input helper transport failed"))
            unavailable("Input helper transport failed")
        } finally {
            pending.remove(id)
        }
    }

    private fun receive(message: InputMethodMessage) {
        when (message) {
            is InputMethodMessage.Reply -> {
                val waiting = pending[message.requestId]
                if (waiting == null || waiting.target != message.target) {
                    fault(InputMethodError(InputMethodErrorCode.InvalidMessage, "Unexpected input helper reply"))
                } else waiting.result.complete(message.result)
            }
            is InputMethodMessage.Event -> {
                val event = message.event
                if (event is InputMethodEvent.Availability && event.state == InputMethodAvailability.Unavailable) {
                    fault(event.error ?: InputMethodError(InputMethodErrorCode.Unavailable, "Input helper is unavailable"))
                    return
                }
                if (message.target.contextId == 0L) {
                    if (event is InputMethodEvent.InputMethodChanged) state.value = state.value.copy(
                        currentInputMethod = InputMethodInfo(event.id, event.name),
                    )
                    return
                }
                if (!isCurrent(message.target) || suppressEventsFor == message.target) return
                val current = session ?: return
                if (!engineEligible(current.target)) return
                when (event) {
                    is InputMethodEvent.Edit -> {
                        if (!current.target.apply(event)) {
                            enqueueLifecycle(current.token, TargetInputMethodOperation.Reset)
                        } else {
                            state.value = state.value.copy(preedit = event.preedit ?: state.value.preedit)
                            targetChanged(current.target)
                        }
                    }
                    is InputMethodEvent.Candidates -> {
                        state.value = state.value.copy(candidates = event.candidates)
                    }
                    is InputMethodEvent.InputMethodChanged -> state.value = state.value.copy(currentInputMethod = InputMethodInfo(event.id, event.name))
                    is InputMethodEvent.StatusActions -> state.value = state.value.copy(statusActions = event.items)
                    is InputMethodEvent.ForwardKey -> forwardKey?.invoke(current.token, event)
                    InputMethodEvent.RequestInputMethodSelector -> state.value = state.value.copy(
                        selectorRequestSerial = Math.incrementExact(state.value.selectorRequestSerial),
                    )
                    is InputMethodEvent.Availability -> Unit
                }
            }
        }
    }

    private fun isCurrent(token: InputTargetToken): Boolean =
        !closed && session?.let { it.token == token && it.target.isAlive } == true

    private fun fault(error: InputMethodError) {
        val owner = binding ?: return
        if (owner.failed) return
        owner.failed = true
        owner.ready = false
        revoke(error)
        state.value = state.value.copy(availability = InputMethodAvailability.Unavailable, error = error)
        owner.collector?.cancel()
        owner.engine.close()
    }

    private fun revoke(error: InputMethodError) {
        nextGeneration = Math.incrementExact(nextGeneration)
        session?.let {
            it.target.clearPreedit()
            it.token = it.token.copy(focusGeneration = nextGeneration)
            it.created = false
            it.lastUpdate = null
            it.lastQueuedUpdate = null
        }
        clearVirtualKeys()
        routesInvalidated?.invoke()
        state.value = state.value.copy(target = session?.token, preedit = null, candidates = null, statusActions = emptyList(), error = error)
        val result = InputMethodResult.Failure(error)
        pending.values.forEach { it.result.complete(result) }
        while (true) (queue.tryReceive().getOrNull() ?: break).finish(result)
    }

    override fun close() {
        assertOwner()
        if (closed) return
        closed = true
        binding?.stopping = true
        revoke(InputMethodError(InputMethodErrorCode.Unavailable, "Input platform closed"))
        currentWork?.finish(unavailable("Input platform closed"))
        compose.close()
        session = null
        queue.close()
        binding?.collector?.cancel()
        binding?.engine?.close()
        worker.cancel()
        scope.cancel()
        state.value = InputMethodUiState(availability = InputMethodAvailability.Closed)
    }

    suspend fun awaitClosed() { job.join() }

    private inner class Work(
        val input: Boolean,
        private val completion: (InputMethodResult) -> Unit = {},
        val action: suspend () -> InputMethodResult,
    ) {
        val enqueuedNanos = System.nanoTime()
        var counted = false
        private var finished = false
        fun finish(result: InputMethodResult) {
            if (finished) return
            finished = true
            if (counted) {
                inputCount--
                inputOrder.remove(this)
                armInputDeadline()
                if (inputCount == 0) pendingChanged(false)
            }
            completion(result)
        }
    }

    private class Session(val target: TextInputTarget, var token: InputTargetToken) {
        var created = false
        var establishQueued = false
        var lastUpdate: TargetInputMethodOperation.UpdateContext? = null
        var lastQueuedUpdate: TargetInputMethodOperation.UpdateContext? = null
    }
    private class Binding(val engine: InputMethodEngine) {
        var collector: Job? = null
        var ready = false
        var failed = false
        var stopping = false
    }
    private data class Pending(val target: InputTargetToken, val result: CompletableDeferred<InputMethodResult>)
    private fun stale() = InputMethodResult.Failure(InputMethodError(InputMethodErrorCode.StaleContext, "Editing target changed"))
    private fun unavailable(message: String) = InputMethodResult.Failure(InputMethodError(InputMethodErrorCode.Unavailable, message))
    private companion object { const val QUEUE_LIMIT = 256 }
}

private fun engineEligible(target: TextInputTarget): Boolean = target.acceptsEngine && !target.contentType.protected

private enum class VirtualDisposition { Pending, Engine, Local, Native, Dropped }
private class VirtualLease(val press: InputMethodCommand.VirtualKey) {
    var disposition = VirtualDisposition.Pending
    var engineOwned = false
}

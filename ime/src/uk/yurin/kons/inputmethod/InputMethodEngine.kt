// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One ordered transport. Only the compositor coordinator consumes [messages]. */
interface InputMethodEngine : AutoCloseable {
    val messages: Flow<InputMethodMessage>
    /** Enqueues transport delivery; completion is not a consumed-key acknowledgement. */
    suspend fun send(request: InputMethodRequest)
    suspend fun awaitClosed()
}

@Serializable
data class InputTargetToken(val contextId: Long, val focusGeneration: Long) {
    init {
        require(contextId >= 0 && focusGeneration >= 0)
    }
    companion object {
        val Global = InputTargetToken(0, 0)
    }
}

@Serializable
data class InputRect(val x: Float, val y: Float, val width: Float, val height: Float)

@Serializable
data class InputSurrounding(
    val text: String,
    val cursorBytes: Int,
    val anchorBytes: Int,
    val revision: Long,
)

@Serializable
enum class CandidateMode { @SerialName("paged") Paged, @SerialName("bulk") Bulk }

@Serializable
enum class InputKeySource { @SerialName("physical") Physical, @SerialName("osk") Osk }

@Serializable
enum class InputPurpose {
    @SerialName("normal") Normal,
    @SerialName("alpha") Alpha,
    @SerialName("digits") Digits,
    @SerialName("number") Number,
    @SerialName("phone") Phone,
    @SerialName("url") Url,
    @SerialName("email") Email,
    @SerialName("name") Name,
    @SerialName("password") Password,
    @SerialName("pin") Pin,
    @SerialName("date") Date,
    @SerialName("time") Time,
    @SerialName("datetime") DateTime,
    @SerialName("terminal") Terminal,
}


/** Transport operations contain no native objects. Context identity lives in the envelope. */
@Serializable
sealed interface InputMethodOperation

interface GlobalInputMethodOperation : InputMethodOperation {
    @Serializable @SerialName("hello") data object Hello : GlobalInputMethodOperation
    @Serializable @SerialName("shutdown") data object Shutdown : GlobalInputMethodOperation
    @Serializable @SerialName("list-input-methods") data object ListInputMethods : GlobalInputMethodOperation
    @Serializable @SerialName("save") data object Save : GlobalInputMethodOperation
    @Serializable @SerialName("set-enabled-input-methods")
    data class SetEnabledInputMethods(val ids: List<String>) : GlobalInputMethodOperation
    @Serializable @SerialName("set-current-input-method")
    data class SetCurrentInputMethod(val id: String) : GlobalInputMethodOperation
}

@Serializable
sealed interface TargetInputMethodOperation : InputMethodOperation {
    @Serializable @SerialName("create-context")
    data class CreateContext(val appId: String) : TargetInputMethodOperation
    @Serializable @SerialName("activate-context") data object ActivateContext : TargetInputMethodOperation
    @Serializable @SerialName("deactivate-context") data object DeactivateContext : TargetInputMethodOperation
    @Serializable @SerialName("destroy-context") data object DestroyContext : TargetInputMethodOperation
    @Serializable @SerialName("update-context")
    data class UpdateContext(
        val surrounding: InputSurrounding?,
        val purpose: InputPurpose,
        val hints: Long,
        val capabilities: Long,
        val cursorRect: InputRect?,
        val oskVisible: Boolean,
    ) : TargetInputMethodOperation
    @Serializable @SerialName("key")
    data class Key(
        val source: InputKeySource,
        val sequenceId: Long,
        val deviceId: Long,
        val evdevCode: Int,
        val keysym: Long,
        val unicode: Int,
        val states: Long,
        val pressed: Boolean,
        val repeat: Boolean,
        val timeMillis: Long,
    ) : TargetInputMethodOperation
    @Serializable @SerialName("reset") data object Reset : TargetInputMethodOperation
    @Serializable @SerialName("move-preedit-cursor")
    data class MovePreeditCursor(val cursor: Int) : TargetInputMethodOperation
    @Serializable @SerialName("candidate-mode")
    data class SetCandidateMode(val mode: CandidateMode) : TargetInputMethodOperation
    @Serializable @SerialName("candidates")
    data class Candidates(val candidateRevision: Long, val mode: CandidateMode, val offset: Int, val limit: Int) : TargetInputMethodOperation
    @Serializable @SerialName("select-candidate")
    data class SelectCandidate(val candidateRevision: Long, val mode: CandidateMode, val index: Int) : TargetInputMethodOperation
    @Serializable @SerialName("page-candidates")
    data class PageCandidates(val candidateRevision: Long, val mode: CandidateMode, val delta: Int) : TargetInputMethodOperation
    @Serializable @SerialName("candidate-actions")
    data class CandidateActions(val candidateRevision: Long, val mode: CandidateMode, val index: Int) : TargetInputMethodOperation
    @Serializable @SerialName("candidate-action")
    data class CandidateAction(val candidateRevision: Long, val mode: CandidateMode, val index: Int, val actionId: Int) : TargetInputMethodOperation
    @Serializable @SerialName("candidate-tab")
    data class CandidateTab(val candidateRevision: Long, val mode: CandidateMode, val tabId: Int) : TargetInputMethodOperation
    @Serializable @SerialName("status-actions") data object StatusActions : TargetInputMethodOperation
    @Serializable @SerialName("activate-status-action")
    data class ActivateStatusAction(val actionId: Int) : TargetInputMethodOperation
}

data class InputMethodRequest(
    val requestId: Long,
    val target: InputTargetToken,
    val operation: InputMethodOperation,
) {
    init {
        require(requestId >= 0)
        require((operation is GlobalInputMethodOperation) == (target.contextId == 0L))
    }
}

/** UI commands never assign transport IDs or silently retarget a gesture. */
sealed interface InputMethodCommand {
    data class Global(val operation: GlobalInputMethodOperation) : InputMethodCommand
    data class Targeted(val target: InputTargetToken, val operation: TargetInputMethodOperation) : InputMethodCommand
    data class VirtualKey(
        val target: InputTargetToken,
        val sequenceId: Long,
        val keysym: Int,
        val states: UInt,
        val pressed: Boolean,
    ) : InputMethodCommand
    data class CommitLiteral(val target: InputTargetToken, val text: String) : InputMethodCommand
}

@Serializable
data class InputCandidate(
    val label: String,
    val text: String,
    val comment: String,
    val spaceBetweenComment: Boolean,
    val index: Int,
)

@Serializable
data class InputCandidateTab(val id: Int, val text: String, val selected: Boolean)

@Serializable
data class InputCandidates(
    val candidateRevision: Long,
    val mode: CandidateMode,
    val items: List<InputCandidate>,
    val cursorIndex: Int,
    val hasPrev: Boolean,
    val hasNext: Boolean,
    val total: Int,
    val layoutHint: String,
    val auxiliary: String,
    val tabs: List<InputCandidateTab>,
)

@Serializable
data class InputAction(
    val id: Int,
    val text: String,
    val isSeparator: Boolean,
    val icon: String,
    val isCheckable: Boolean,
    val isChecked: Boolean,
    val menu: List<InputAction> = emptyList(),
)

@Serializable
data class InputMethodInfo(
    val id: String,
    val name: String,
    val nativeName: String = "",
    val icon: String = "",
    val label: String = "",
    val languageCode: String = "",
    val addon: String = "",
    val configurable: Boolean = false,
)


@Serializable
data class InputMethodError(val code: InputMethodErrorCode, val message: String)

@Serializable
enum class InputMethodErrorCode {
    @SerialName("unsupported-version") UnsupportedVersion,
    @SerialName("invalid-message") InvalidMessage,
    @SerialName("unknown-context") UnknownContext,
    @SerialName("stale-context") StaleContext,
    @SerialName("stale-candidates") StaleCandidates,
    @SerialName("invalid-config") InvalidConfig,
    @SerialName("io-error") IoError,
    @SerialName("unavailable") Unavailable,
}

@Serializable
enum class InputMethodAvailability { Starting, Ready, Unavailable, Closed }

sealed interface InputMethodResult {
    data class Success(val value: InputMethodValue = InputMethodValue.Empty) : InputMethodResult
    data class Failure(val error: InputMethodError) : InputMethodResult
}

interface InputMethodValue {
    data object Empty : InputMethodValue
    @Serializable data class Hello(val version: Int, val pin: String, val state: InputMethodAvailability) : InputMethodValue
    @Serializable data class Key(val consumed: Boolean) : InputMethodValue
    @Serializable data class Methods(val available: List<InputMethodInfo>, val enabled: List<String>, val current: String) : InputMethodValue
    @Serializable data class Actions(val items: List<InputAction>) : InputMethodValue
    data class Candidates(val candidates: InputCandidates) : InputMethodValue
}

@Serializable
data class InputDelete(val offsetCodePoints: Int, val lengthCodePoints: Int)

@Serializable
data class InputCommit(val text: String, val cursorCodePoints: Int? = null)

@Serializable
data class InputPreedit(val text: String, val cursorBeginBytes: Int, val cursorEndBytes: Int)

sealed interface InputMethodEvent {
    /** Null fields mean unchanged; an explicit empty preedit means clear. */
    @Serializable data class Edit(
        val surroundingRevision: Long?,
        val delete: InputDelete? = null,
        val commit: InputCommit? = null,
        val preedit: InputPreedit? = null,
    ) : InputMethodEvent
    data class Candidates(val candidates: InputCandidates) : InputMethodEvent
    @Serializable data class InputMethodChanged(val id: String, val name: String) : InputMethodEvent
    @Serializable data class StatusActions(val items: List<InputAction>) : InputMethodEvent
    @Serializable data class Availability(val state: InputMethodAvailability, val error: InputMethodError? = null) : InputMethodEvent
    data object RequestInputMethodSelector : InputMethodEvent
    @Serializable data class ForwardKey(
        val keysym: Long,
        val states: Long,
        val evdevCode: Int? = null,
        val pressed: Boolean,
        val timeMillis: Long,
    ) : InputMethodEvent
}

sealed interface InputMethodMessage {
    val target: InputTargetToken
    data class Reply(
        val requestId: Long,
        override val target: InputTargetToken,
        val type: String,
        val result: InputMethodResult,
    ) : InputMethodMessage
    data class Event(
        val requestId: Long?,
        override val target: InputTargetToken,
        val event: InputMethodEvent,
    ) : InputMethodMessage
}

data class InputContentType(
    val purpose: InputPurpose = InputPurpose.Normal,
    val hints: Long = 0,
    val protected: Boolean = false,
    val multiline: Boolean = false,
    val actionLabel: String = "Return",
    /** False for a raw native keyboard route without an editable text protocol. */
    val editable: Boolean = true,
)

enum class InputSource { Pointer, Touch, PhysicalKeyboard }

data class InputInteraction(
    val source: InputSource = InputSource.Pointer,
    val serial: Long = 0,
    val x: Float = 0f,
    val y: Float = 0f,
)

data class InputMethodUiState(
    val target: InputTargetToken? = null,
    val preedit: InputPreedit? = null,
    val candidates: InputCandidates? = null,
    val caret: InputRect? = null,
    val contentType: InputContentType = InputContentType(),
    val panelRequested: Boolean = false,
    val panelRequestSerial: Long = 0,
    val panelVisible: Boolean = false,
    val selectorRequestSerial: Long = 0,
    val activationSerial: Long = 0,
    val activationSource: InputSource? = null,
    val activationInputSerial: Long = 0,
    val availability: InputMethodAvailability = InputMethodAvailability.Starting,
    val error: InputMethodError? = null,
    val currentInputMethod: InputMethodInfo? = null,
    val statusActions: List<InputAction> = emptyList(),
)

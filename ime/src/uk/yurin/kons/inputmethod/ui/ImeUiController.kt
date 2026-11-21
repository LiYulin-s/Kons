// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodUiState
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.TargetInputMethodOperation

/** Gesture identity captured at pointer-down so late actions cannot retarget a new editor. */
data class ImeGesture(val target: InputTargetToken, val sequenceId: Long)

/** Anchored candidate or status action menu owned by the session host. */
class ImeActionMenuState(
    val gesture: ImeGesture,
    val revision: Long,
    val mode: CandidateMode,
    val index: Int?,
    val items: List<InputAction>,
    val anchor: Rect,
) {
    var expandedId by mutableIntStateOf(-1)
}

/**
 * Host contract consumed by `:ime` UI components (desktop candidate popup, OSK,
 * expanded candidate panel, action menu, and engine selector). Decouples the
 * reusable IME views from shell/compositor presentation policy.
 */
@Stable
interface ImeUiController {
    val uiState: StateFlow<InputMethodUiState>
    val methods: StateFlow<InputMethodValue.Methods>
    val panelVisible: Boolean
    val expandedCandidates: Boolean
    val selectorOpen: Boolean
    val actionMenu: ImeActionMenuState?
    val outsidePressSerial: Long
    val interactionError: String?

    fun updateHitRegion(id: Any, bounds: Rect?)
    fun beginGesture(): ImeGesture?
    fun isCurrent(gesture: ImeGesture): Boolean

    suspend fun execute(command: InputMethodCommand): InputMethodResult
    fun key(gesture: ImeGesture, keysym: Int, states: UInt = 0u, down: Boolean): Job?
    fun tap(gesture: ImeGesture, keysym: Int, states: UInt = 0u): Job?
    fun commit(gesture: ImeGesture, text: String): Job
    fun targetCommand(gesture: ImeGesture, operation: TargetInputMethodOperation): Job
    fun activateNamedStatus(gesture: ImeGesture, icon: String)

    fun setExpandedCandidates(expanded: Boolean)
    fun openSelector()
    fun dismissSelector()
    fun showActionMenu(menu: ImeActionMenuState?)
    fun selectInputMethod(id: String)
    fun nextInputMethod()
    fun hidePanel()
}

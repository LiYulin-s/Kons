// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION")

package uk.yurin.kons.shell

import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.PlatformTextInputService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import uk.yurin.kons.inputmethod.InputInteraction
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodEngine
import uk.yurin.kons.inputmethod.InputMethodError
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodPlatform
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodUiState
import uk.yurin.kons.window.WindowId

/** Explicit UI-only fixture: it never claims that a real input engine is running. */
internal class TestInputMethodPlatform(
    val state: MutableStateFlow<InputMethodUiState> = MutableStateFlow(InputMethodUiState(availability = InputMethodAvailability.Closed)),
    val input: MutableStateFlow<InputInteraction> = MutableStateFlow(InputInteraction()),
    private val command: suspend (InputMethodCommand) -> InputMethodResult = {
        InputMethodResult.Failure(InputMethodError(InputMethodErrorCode.Unavailable, "No engine configured for this UI fixture"))
    },
) : InputMethodPlatform {
    override val uiState = state.asStateFlow()
    override val interaction = input.asStateFlow()
    override var nativeWindowId: WindowId? = null
    override val textInputService: PlatformTextInputService = PlatformContext.Empty().textInputService
    private var hitTest: ((Float, Float) -> Boolean)? = null

    override fun bind(engine: InputMethodEngine): AutoCloseable = error("The UI fixture does not launch an engine")
    override suspend fun execute(command: InputMethodCommand): InputMethodResult = this.command(command)
    override fun requestPanelVisible(visible: Boolean) {
        state.value = state.value.copy(panelRequested = visible, panelRequestSerial = state.value.panelRequestSerial + 1)
    }
    override fun reportPanelVisible(visible: Boolean) { state.value = state.value.copy(panelVisible = visible) }
    override fun bindUiHitTest(contains: (Float, Float) -> Boolean): AutoCloseable {
        check(hitTest == null)
        hitTest = contains
        return AutoCloseable { if (hitTest === contains) hitTest = null }
    }
    override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing =
        error("Real editing sessions belong to native/offscreen platform adapter tests, not this shell UI fixture")
    override fun afterLayout() = Unit
}

// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package uk.yurin.kons.inputmethod

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.PlatformTextInputService
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.kons.window.WindowId

interface InputMethodPlatform {
    val uiState: StateFlow<InputMethodUiState>
    val interaction: StateFlow<InputInteraction>
    val nativeWindowId: WindowId?
    val textInputService: PlatformTextInputService
    fun bind(engine: InputMethodEngine): AutoCloseable
    suspend fun execute(command: InputMethodCommand): InputMethodResult
    fun requestPanelVisible(visible: Boolean)
    /** Reports actual shell visibility without generating another show/hide request. */
    fun reportPanelVisible(visible: Boolean)
    fun bindUiHitTest(contains: (Float, Float) -> Boolean): AutoCloseable
    suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing
    fun afterLayout()
}

val LocalInputMethodPlatform = staticCompositionLocalOf<InputMethodPlatform> {
    error("Input methods require the compositor's input platform")
}

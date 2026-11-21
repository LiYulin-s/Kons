// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.CoroutineScope
import uk.yurin.kons.inputmethod.InputMethodPlatform
import uk.yurin.kons.inputmethod.LocalInputMethodPlatform
import uk.yurin.kons.inputmethod.rememberInputMethodHost
import uk.yurin.kons.shell.inputmethod.LocalShellInputMethod
import uk.yurin.kons.shell.inputmethod.rememberShellInputMethodHost
import uk.yurin.kons.shell.inputmethod.InputMethodPreferenceState
import uk.yurin.kons.shell.inputmethod.LocalInputMethodPreferences

@Composable
internal fun TestInputMethodEnvironment(
    width: Int,
    height: Int,
    platform: InputMethodPlatform = remember { TestInputMethodPlatform() },
    scope: CoroutineScope = rememberCoroutineScope(),
    preferences: InputMethodPreferenceState? = null,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalInputMethodPlatform provides platform) {
        val service = rememberInputMethodHost(scope)
        val host = rememberShellInputMethodHost(service, scope)
        val state by service.uiState.collectAsState()
        val input by platform.interaction.collectAsState()
        val outputs = remember(width, height) { listOf(Rect(0f, 0f, width.toFloat(), height.toFloat())) }
        val caret = remember(state.caret) { state.caret?.let { Rect(it.x, it.y, it.x + it.width, it.y + it.height) } }
        val density = LocalDensity.current.density
        SideEffect {
            host.presentation.update(outputs, Offset(input.x, input.y), state.target, null, null, caret,
                host.wantsPanel, false, density)
            platform.reportPanelVisible(host.panelVisible)
        }
        DisposableEffect(service) { onDispose { service.close() } }
        if (preferences != null) {
            CompositionLocalProvider(
                LocalShellInputMethod provides host,
                LocalInputMethodPreferences provides preferences,
                content = content,
            )
        } else {
            CompositionLocalProvider(LocalShellInputMethod provides host, content = content)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun testInputMethodScene(width: Int, height: Int, content: @Composable () -> Unit): ImageComposeScene =
    ImageComposeScene(width, height) { TestInputMethodEnvironment(width, height, content = content) }

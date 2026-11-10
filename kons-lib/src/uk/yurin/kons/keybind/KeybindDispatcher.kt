package uk.yurin.kons.keybind

import androidx.compose.ui.input.key.KeyEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import uk.yurin.kons.scope.ShellScope

/** Executes only matched commands with real handlers, in the shell session scope. */
class KeybindDispatcher(
    private val host: KeybindHost,
    private val scope: ShellScope,
    private val handlers: () -> Map<String, KeybindSpec>,
) {
    fun handle(
        event: KeyEvent,
        enabledOwnerIds: Set<String>,
        activeLayoutId: String?,
    ): Boolean {
        val id = host.matchActionId(event, enabledOwnerIds, activeLayoutId) ?: return false
        val command = handlers()[id] ?: return false
        scope.coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            command.perform(scope)
        }
        return true
    }
}

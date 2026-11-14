package uk.yurin.kons.keybind

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import uk.yurin.kons.scope.ShellScope

/** Executes only matched commands with real handlers, in the shell session scope. */
class KeybindDispatcher(
    private val scope: ShellScope,
    private val handlers: () -> Map<String, KeybindSpec>,
) {
    fun dispatchMatched(actionId: String): Boolean {
        val command = handlers()[actionId] ?: return false
        scope.coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            command.perform(scope)
        }
        return true
    }
}

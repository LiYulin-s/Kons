package uk.yurin.kons.portal.globalshortcuts

import androidx.compose.ui.input.key.Key
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeyModifiers

/** Application-supplied identity and text, never a shell command or trusted application name. */
data class GlobalShortcutDefinition(
    val id: String,
    val description: String,
    val preferredTrigger: String? = null,
)

data class GlobalShortcutDraft(
    val id: String,
    val description: String,
    val preferredTrigger: String?,
    val chords: List<KeyChord>,
    val enabled: Boolean = true,
    val needsKeySelection: Boolean = false,
)

data class GlobalShortcutsSnapshot(
    val shortcuts: List<GlobalShortcutDraft>,
    val error: String? = null,
) {
    val canConfirm: Boolean get() = error == null && shortcuts.none {
        it.enabled && (it.needsKeySelection || it.chords.isEmpty())
    }
}

/** Owner-thread approval draft. Empty chords are returned only for explicitly disabled rows. */
class GlobalShortcutsModel(
    initial: List<GlobalShortcutDraft>,
    private val validate: (Map<String, List<KeyChord>>) -> Result<Unit>,
) {
    private val mutableState = MutableStateFlow(GlobalShortcutsSnapshot(initial.toList()))
    val state: StateFlow<GlobalShortcutsSnapshot> = mutableState.asStateFlow()

    init { revalidate() }

    fun setChords(id: String, chords: List<KeyChord>) {
        val normalized = chords.distinct()
        update(id) { it.copy(chords = normalized, enabled = true, needsKeySelection = normalized.isEmpty()) }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        update(id) { it.copy(enabled = enabled) }
    }

    fun revalidate() {
        val current = mutableState.value
        val unresolved = current.shortcuts.any { it.enabled && (it.needsKeySelection || it.chords.isEmpty()) }
        val error = if (unresolved) null else validate(selection(current)).exceptionOrNull()?.let {
            it.message ?: "无法应用这些快捷键。"
        }
        mutableState.value = current.copy(error = error)
    }

    fun approvedChords(): Map<String, List<KeyChord>>? {
        revalidate()
        val current = mutableState.value
        return if (current.canConfirm) selection(current) else null
    }

    private fun update(id: String, change: (GlobalShortcutDraft) -> GlobalShortcutDraft) {
        val current = mutableState.value
        require(current.shortcuts.any { it.id == id }) { "Unknown shortcut $id" }
        mutableState.value = current.copy(shortcuts = current.shortcuts.map { if (it.id == id) change(it) else it })
        revalidate()
    }

    private fun selection(value: GlobalShortcutsSnapshot): Map<String, List<KeyChord>> =
        value.shortcuts.associate { it.id to if (it.enabled) it.chords else emptyList() }
}

/**
 * XDG trigger syntax is parsed only when proposing a draft, never in the key hot path.
 * Key identities come from the current keymap's level zero through [resolveKeysym].
 * NUM and suggestions the current BindingKey vocabulary cannot express remain editable.
 */
fun resolvePortalShortcutTrigger(trigger: String, resolveKeysym: (String) -> Key?): KeyChord? {
    val parts = trigger.takeWhile { it.isLetterOrDigit() || it == '_' || it == '+' }.split('+')
    if (parts.isEmpty() || parts.any { it.isEmpty() }) return null
    var modifiers = 0
    for (part in parts.dropLast(1)) {
        val bit = when (part) {
            "CTRL" -> KeyModifiers.Ctrl
            "ALT" -> KeyModifiers.Alt
            "SHIFT" -> KeyModifiers.Shift
            "LOGO" -> KeyModifiers.Super
            else -> return null
        }
        if (modifiers and bit != 0) return null
        modifiers = modifiers or bit
    }
    val key = resolveKeysym(parts.last()) ?: return null
    val binding = BindingKey.entries.firstOrNull { it.key == key } ?: return null
    return KeyChord(binding, modifiers)
}

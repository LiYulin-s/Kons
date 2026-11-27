package uk.yurin.kons.keybind

import androidx.compose.runtime.Immutable
import androidx.compose.ui.input.key.Key
import uk.yurin.kons.scope.ShellScope

/**
 * Stable physical key identities. Member names are persisted tokens and mirror
 * the non-modifier keys supported by the compositor's keyboard adapter.
 */
enum class BindingKey(val key: Key) {
    A(Key.A), B(Key.B), C(Key.C), D(Key.D), E(Key.E), F(Key.F), G(Key.G), H(Key.H),
    I(Key.I), J(Key.J), K(Key.K), L(Key.L), M(Key.M), N(Key.N), O(Key.O), P(Key.P),
    Q(Key.Q), R(Key.R), S(Key.S), T(Key.T), U(Key.U), V(Key.V), W(Key.W), X(Key.X),
    Y(Key.Y), Z(Key.Z),

    Zero(Key.Zero), One(Key.One), Two(Key.Two), Three(Key.Three), Four(Key.Four),
    Five(Key.Five), Six(Key.Six), Seven(Key.Seven), Eight(Key.Eight), Nine(Key.Nine),

    F1(Key.F1), F2(Key.F2), F3(Key.F3), F4(Key.F4), F5(Key.F5), F6(Key.F6),
    F7(Key.F7), F8(Key.F8), F9(Key.F9), F10(Key.F10), F11(Key.F11), F12(Key.F12),

    NumPad0(Key.NumPad0), NumPad1(Key.NumPad1), NumPad2(Key.NumPad2), NumPad3(Key.NumPad3),
    NumPad4(Key.NumPad4), NumPad5(Key.NumPad5), NumPad6(Key.NumPad6), NumPad7(Key.NumPad7),
    NumPad8(Key.NumPad8), NumPad9(Key.NumPad9), NumPadEnter(Key.NumPadEnter),
    NumPadEquals(Key.NumPadEquals), NumPadMultiply(Key.NumPadMultiply), NumPadAdd(Key.NumPadAdd),
    NumPadComma(Key.NumPadComma), NumPadSubtract(Key.NumPadSubtract), NumPadDot(Key.NumPadDot),
    NumPadDivide(Key.NumPadDivide),

    Backspace(Key.Backspace), Tab(Key.Tab), Enter(Key.Enter), Escape(Key.Escape),
    Spacebar(Key.Spacebar), Delete(Key.Delete), Insert(Key.Insert), MoveHome(Key.MoveHome),
    MoveEnd(Key.MoveEnd), PageUp(Key.PageUp), PageDown(Key.PageDown),
    DirectionLeft(Key.DirectionLeft), DirectionRight(Key.DirectionRight),
    DirectionUp(Key.DirectionUp), DirectionDown(Key.DirectionDown),
    Menu(Key.Menu), PrintScreen(Key.PrintScreen), Break(Key.Break), ScrollLock(Key.ScrollLock),
    NumLock(Key.NumLock), CapsLock(Key.CapsLock), Help(Key.Help),

    Apostrophe(Key.Apostrophe), Comma(Key.Comma), Minus(Key.Minus), Period(Key.Period),
    Slash(Key.Slash), Plus(Key.Plus), Multiply(Key.Multiply), Semicolon(Key.Semicolon),
    Equals(Key.Equals), LeftBracket(Key.LeftBracket), Backslash(Key.Backslash),
    RightBracket(Key.RightBracket), Grave(Key.Grave),

    Back(Key.Back), Forward(Key.Forward), Refresh(Key.Refresh),
    BrightnessDown(Key.BrightnessDown), BrightnessUp(Key.BrightnessUp),
    VolumeUp(Key.VolumeUp), VolumeDown(Key.VolumeDown), VolumeMute(Key.VolumeMute),
    MediaPlay(Key.MediaPlay), MediaStop(Key.MediaStop),
    MediaPrevious(Key.MediaPrevious), MediaNext(Key.MediaNext),
    ScreenSaver(Key.Sleep),
}

/** Exact modifier bits; a chord matches only when all four are equal. */
object KeyModifiers {
    const val Ctrl = 1
    const val Alt = 2
    const val Super = 4
    const val Shift = 8

    internal const val All = Ctrl or Alt or Super or Shift
}

@Immutable
data class KeyChord(val key: BindingKey, val modifiers: Int = 0) {
    init {
        require(modifiers and KeyModifiers.All == modifiers) {
            "Key chord modifiers must use the KeyModifiers bits, got $modifiers"
        }
    }
}

/** `Mod` means Super, Alt, or both, represented as three exact chords. */
fun modChords(key: BindingKey, shift: Boolean = false): List<KeyChord> {
    val shiftBits = if (shift) KeyModifiers.Shift else 0
    return listOf(
        KeyChord(key, KeyModifiers.Super or shiftBits),
        KeyChord(key, KeyModifiers.Alt or shiftBits),
        KeyChord(key, KeyModifiers.Super or KeyModifiers.Alt or shiftBits),
    )
}

enum class KeybindActivation {
    /** Active whenever the owning component is enabled. */
    GlobalWhenEnabled,

    /** Active only while the owning layout is selected on the active workspace. */
    ActiveLayout,
}

@Immutable
data class KeybindSpec internal constructor(
    val id: String,
    val label: String,
    val group: String,
    val defaultChords: List<KeyChord>,
    val activation: KeybindActivation,
    val perform: suspend ShellScope.() -> Unit,
)

class KeybindsBuilder internal constructor(
    private val namespacePrefix: String,
    private val defaultGroup: String,
    private val defaultActivation: KeybindActivation,
    private val specs: MutableList<KeybindSpec> = mutableListOf(),
) {
    fun action(
        id: String,
        label: String,
        defaultChords: List<KeyChord>,
        group: String = defaultGroup,
        activation: KeybindActivation = defaultActivation,
        perform: suspend ShellScope.() -> Unit,
    ) {
        require(id.isNotBlank()) { "Keybind action id must not be blank" }
        val qualifiedId = if (namespacePrefix.isNotBlank() && !id.startsWith("$namespacePrefix.")) {
            "$namespacePrefix.$id"
        } else {
            id
        }
        require(specs.none { it.id == qualifiedId }) { "Duplicate keybind action id: $qualifiedId" }
        specs += KeybindSpec(qualifiedId, label, group, defaultChords.distinct(), activation, perform)
    }

    internal fun build(): List<KeybindSpec> = specs.toList()
}

fun keybinds(
    namespace: String = "",
    group: String,
    activation: KeybindActivation = KeybindActivation.GlobalWhenEnabled,
    block: KeybindsBuilder.() -> Unit,
): List<KeybindSpec> = KeybindsBuilder(namespace, group, activation).apply(block).build()

/** Defers component declarations until the host supplies the live state handle. */
internal class KeybindBindings<T>(
    private val namespace: String,
    private val activation: KeybindActivation,
) {
    private val sections = mutableListOf<Pair<String, KeybindsBuilder.(T) -> Unit>>()

    fun add(group: String, block: KeybindsBuilder.(T) -> Unit) {
        sections += group to block
    }

    fun build(): (T) -> List<KeybindSpec> {
        val declarations = sections.toList()
        if (declarations.isEmpty()) return { emptyList() }
        return { handle ->
            val specs = mutableListOf<KeybindSpec>()
            for ((group, block) in declarations) {
                KeybindsBuilder(namespace, group, activation, specs).block(handle)
            }
            specs.toList()
        }
    }
}

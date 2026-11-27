package uk.yurin.kons.keybind

import androidx.compose.runtime.Immutable

/**
 * Strongly-typed visual and semantic identity for non-literal keyboard keys so UI components
 * can render dedicated vector icons or symbols instead of parsing ASCII tokens.
 */
enum class SpecialKey(
    val shortLabel: String,
    val spokenLabel: String,
) {
    Mod("Mod", "Mod"),
    Ctrl("Ctrl", "Ctrl"),
    Alt("Alt", "Alt"),
    Super("Super", "Super"),
    Shift("Shift", "Shift"),
    ArrowLeft("←", "Left arrow"),
    ArrowRight("→", "Right arrow"),
    ArrowUp("↑", "Up arrow"),
    ArrowDown("↓", "Down arrow"),
    Space("Space", "Space"),
    Enter("Enter", "Enter"),
    Backspace("Backspace", "Backspace"),
    Tab("Tab", "Tab"),
    Escape("Esc", "Escape"),
    Delete("Del", "Delete"),
    Insert("Ins", "Insert"),
    Home("Home", "Home"),
    End("End", "End"),
    PageUp("PgUp", "Page Up"),
    PageDown("PgDn", "Page Down"),
    Menu("Menu", "Menu"),
    PrintScreen("PrintScreen", "Print Screen"),
    CapsLock("Caps", "Caps Lock"),
    NumLock("NumLock", "Num Lock"),
    ScrollLock("ScrLk", "Scroll Lock"),
    Break("Break", "Break"),
    Help("Help", "Help"),
    BrightnessUp("BrightnessUp", "Brightness up"),
    BrightnessDown("BrightnessDown", "Brightness down"),
    VolumeUp("VolumeUp", "Volume up"),
    VolumeDown("VolumeDown", "Volume down"),
    VolumeMute("VolumeMute", "Volume mute"),
    MediaPlay("MediaPlay", "Play"),
    MediaStop("MediaStop", "Stop"),
    MediaPrevious("MediaPrevious", "Previous track"),
    MediaNext("MediaNext", "Next track"),
    Back("Back", "Back"),
    Forward("Forward", "Forward"),
    Refresh("Refresh", "Refresh"),
}

/** Single rendered keycap element inside a [KeycapChord]. */
@Immutable
sealed interface Keycap {
    val shortLabel: String
    val spokenLabel: String

    @Immutable
    data class Special(val key: SpecialKey) : Keycap {
        override val shortLabel: String get() = key.shortLabel
        override val spokenLabel: String get() = key.spokenLabel
    }

    @Immutable
    data class Literal(
        val text: String,
        override val spokenLabel: String = text,
    ) : Keycap {
        override val shortLabel: String get() = text
    }
}

/** Ordered keycap sequence representing a shortcut chord, e.g. `[Super, Shift, ArrowLeft]`. */
@Immutable
data class KeycapChord(val keys: List<Keycap>) {
    fun shortLabel(): String = keys.joinToString("+") { it.shortLabel }
    fun spokenLabel(): String = keys.joinToString(" + ") { it.spokenLabel }
}

/** Maps a physical [BindingKey] to its typed [Keycap] representation. */
fun BindingKey.toKeycap(): Keycap = when (this) {
    BindingKey.DirectionLeft -> Keycap.Special(SpecialKey.ArrowLeft)
    BindingKey.DirectionRight -> Keycap.Special(SpecialKey.ArrowRight)
    BindingKey.DirectionUp -> Keycap.Special(SpecialKey.ArrowUp)
    BindingKey.DirectionDown -> Keycap.Special(SpecialKey.ArrowDown)
    BindingKey.Spacebar -> Keycap.Special(SpecialKey.Space)
    BindingKey.Enter -> Keycap.Special(SpecialKey.Enter)
    BindingKey.Backspace -> Keycap.Special(SpecialKey.Backspace)
    BindingKey.Tab -> Keycap.Special(SpecialKey.Tab)
    BindingKey.Escape -> Keycap.Special(SpecialKey.Escape)
    BindingKey.Delete -> Keycap.Special(SpecialKey.Delete)
    BindingKey.Insert -> Keycap.Special(SpecialKey.Insert)
    BindingKey.MoveHome -> Keycap.Special(SpecialKey.Home)
    BindingKey.MoveEnd -> Keycap.Special(SpecialKey.End)
    BindingKey.PageUp -> Keycap.Special(SpecialKey.PageUp)
    BindingKey.PageDown -> Keycap.Special(SpecialKey.PageDown)
    BindingKey.Menu -> Keycap.Special(SpecialKey.Menu)
    BindingKey.PrintScreen -> Keycap.Special(SpecialKey.PrintScreen)
    BindingKey.CapsLock -> Keycap.Special(SpecialKey.CapsLock)
    BindingKey.NumLock -> Keycap.Special(SpecialKey.NumLock)
    BindingKey.ScrollLock -> Keycap.Special(SpecialKey.ScrollLock)
    BindingKey.Break -> Keycap.Special(SpecialKey.Break)
    BindingKey.Help -> Keycap.Special(SpecialKey.Help)
    BindingKey.BrightnessUp -> Keycap.Special(SpecialKey.BrightnessUp)
    BindingKey.BrightnessDown -> Keycap.Special(SpecialKey.BrightnessDown)
    BindingKey.VolumeUp -> Keycap.Special(SpecialKey.VolumeUp)
    BindingKey.VolumeDown -> Keycap.Special(SpecialKey.VolumeDown)
    BindingKey.VolumeMute -> Keycap.Special(SpecialKey.VolumeMute)
    BindingKey.MediaPlay -> Keycap.Special(SpecialKey.MediaPlay)
    BindingKey.MediaStop -> Keycap.Special(SpecialKey.MediaStop)
    BindingKey.MediaPrevious -> Keycap.Special(SpecialKey.MediaPrevious)
    BindingKey.MediaNext -> Keycap.Special(SpecialKey.MediaNext)
    BindingKey.Back -> Keycap.Special(SpecialKey.Back)
    BindingKey.Forward -> Keycap.Special(SpecialKey.Forward)
    BindingKey.Refresh -> Keycap.Special(SpecialKey.Refresh)
    BindingKey.Comma -> Keycap.Literal(",", "Comma")
    BindingKey.Period -> Keycap.Literal(".", "Period")
    BindingKey.Slash -> Keycap.Literal("/", "Slash")
    BindingKey.Minus -> Keycap.Literal("-", "Minus")
    BindingKey.Equals -> Keycap.Literal("=", "Equals")
    BindingKey.Plus -> Keycap.Literal("+", "Plus")
    BindingKey.Multiply -> Keycap.Literal("*", "Multiply")
    BindingKey.Semicolon -> Keycap.Literal(";", "Semicolon")
    BindingKey.Apostrophe -> Keycap.Literal("'", "Apostrophe")
    BindingKey.Grave -> Keycap.Literal("`", "Grave")
    BindingKey.LeftBracket -> Keycap.Literal("[", "Left bracket")
    BindingKey.RightBracket -> Keycap.Literal("]", "Right bracket")
    BindingKey.Backslash -> Keycap.Literal("\\", "Backslash")
    BindingKey.Zero -> Keycap.Literal("0")
    BindingKey.One -> Keycap.Literal("1")
    BindingKey.Two -> Keycap.Literal("2")
    BindingKey.Three -> Keycap.Literal("3")
    BindingKey.Four -> Keycap.Literal("4")
    BindingKey.Five -> Keycap.Literal("5")
    BindingKey.Six -> Keycap.Literal("6")
    BindingKey.Seven -> Keycap.Literal("7")
    BindingKey.Eight -> Keycap.Literal("8")
    BindingKey.Nine -> Keycap.Literal("9")
    BindingKey.NumPadEnter -> Keycap.Literal("NumEnter", "NumPad Enter")
    BindingKey.ScreenSaver -> Keycap.Literal("Lock", "Screen Lock")
    else -> Keycap.Literal(name)
}

/** Converts a [KeyChord] into a strongly-typed [KeycapChord] in canonical modifier order. */
fun KeyChord.toKeycapChord(): KeycapChord = KeycapChord(
    buildList {
        if (modifiers and KeyModifiers.Ctrl != 0) add(Keycap.Special(SpecialKey.Ctrl))
        if (modifiers and KeyModifiers.Super != 0) add(Keycap.Special(SpecialKey.Super))
        if (modifiers and KeyModifiers.Alt != 0) add(Keycap.Special(SpecialKey.Alt))
        if (modifiers and KeyModifiers.Shift != 0) add(Keycap.Special(SpecialKey.Shift))
        add(key.toKeycap())
    },
)

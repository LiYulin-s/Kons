package uk.yurin.kons.keybind

/** Stable display form; persisted values are never parsed from this label. */
fun KeyChord.label(): String = buildList {
    if (modifiers and KeyModifiers.Ctrl != 0) add("Ctrl")
    if (modifiers and KeyModifiers.Super != 0) add("Super")
    if (modifiers and KeyModifiers.Alt != 0) add("Alt")
    if (modifiers and KeyModifiers.Shift != 0) add("Shift")
    add(key.name)
}.joinToString("+")

fun BindingKey.shortLabel(): String = when (this) {
    BindingKey.DirectionLeft -> "←"
    BindingKey.DirectionRight -> "→"
    BindingKey.DirectionUp -> "↑"
    BindingKey.DirectionDown -> "↓"
    BindingKey.Spacebar -> "Space"
    BindingKey.Escape -> "Esc"
    BindingKey.Comma -> ","
    BindingKey.Period -> "."
    BindingKey.Slash -> "/"
    BindingKey.Minus -> "-"
    BindingKey.Equals -> "="
    BindingKey.LeftBracket -> "["
    BindingKey.RightBracket -> "]"
    BindingKey.Backslash -> "\\"
    BindingKey.Zero -> "0"
    BindingKey.One -> "1"
    BindingKey.Two -> "2"
    BindingKey.Three -> "3"
    BindingKey.Four -> "4"
    BindingKey.Five -> "5"
    BindingKey.Six -> "6"
    BindingKey.Seven -> "7"
    BindingKey.Eight -> "8"
    BindingKey.Nine -> "9"
    else -> name
}

fun KeyChord.shortLabel(): String = buildList {
    if (modifiers and KeyModifiers.Ctrl != 0) add("Ctrl")
    if (modifiers and KeyModifiers.Super != 0) add("Super")
    if (modifiers and KeyModifiers.Alt != 0) add("Alt")
    if (modifiers and KeyModifiers.Shift != 0) add("Shift")
    add(key.shortLabel())
}.joinToString("+")

/** Collapse default Super/Alt pairs to `Mod`; disabled commands have no hint. */
fun KeybindHost.primaryHint(actionId: String): String? = formatPrimaryHint(chords(actionId))

private fun formatPrimaryHint(list: List<KeyChord>): String? {
    if (list.isEmpty()) return null
    val first = list.first()
    val sameKeyAndShift = list.filter {
        it.key == first.key &&
            (it.modifiers and KeyModifiers.Shift) == (first.modifiers and KeyModifiers.Shift) &&
            (it.modifiers and KeyModifiers.Ctrl) == 0
    }
    val hasSuper = sameKeyAndShift.any {
        (it.modifiers and (KeyModifiers.Super or KeyModifiers.Alt)) == KeyModifiers.Super
    }
    val hasAlt = sameKeyAndShift.any {
        (it.modifiers and (KeyModifiers.Super or KeyModifiers.Alt)) == KeyModifiers.Alt
    }
    if (hasSuper && hasAlt) {
        return buildList {
            add("Mod")
            if (first.modifiers and KeyModifiers.Shift != 0) add("Shift")
            add(first.key.shortLabel())
        }.joinToString("+")
    }
    return first.shortLabel()
}

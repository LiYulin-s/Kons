package uk.yurin.kons.keybind

/** Stable display form; persisted values are never parsed from this label. */
fun KeyChord.label(): String = buildList {
    if (modifiers and KeyModifiers.Ctrl != 0) add("Ctrl")
    if (modifiers and KeyModifiers.Super != 0) add("Super")
    if (modifiers and KeyModifiers.Alt != 0) add("Alt")
    if (modifiers and KeyModifiers.Shift != 0) add("Shift")
    add(key.name)
}.joinToString("+")

fun BindingKey.shortLabel(): String = toKeycap().shortLabel

fun KeyChord.shortLabel(): String = toKeycapChord().shortLabel()

/** Collapse default Super/Alt pairs to [SpecialKey.Mod]; disabled commands have no chord. */
fun KeybindHost.primaryHintChord(actionId: String): KeycapChord? = formatPrimaryHintChord(chords(actionId))

/** Collapse default Super/Alt pairs to `Mod`; disabled commands have no hint. */
fun KeybindHost.primaryHint(actionId: String): String? = primaryHintChord(actionId)?.shortLabel()

private fun formatPrimaryHintChord(list: List<KeyChord>): KeycapChord? {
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
        return KeycapChord(
            buildList {
                add(Keycap.Special(SpecialKey.Mod))
                if (first.modifiers and KeyModifiers.Shift != 0) add(Keycap.Special(SpecialKey.Shift))
                add(first.key.toKeycap())
            },
        )
    }
    return first.toKeycapChord()
}

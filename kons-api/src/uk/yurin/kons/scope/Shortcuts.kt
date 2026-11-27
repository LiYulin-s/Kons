package uk.yurin.kons.scope

import uk.yurin.kons.keybind.KeycapChord

interface Shortcuts {
    fun chord(actionId: String): KeycapChord? = null
    fun hint(actionId: String): String? = chord(actionId)?.shortLabel()
}

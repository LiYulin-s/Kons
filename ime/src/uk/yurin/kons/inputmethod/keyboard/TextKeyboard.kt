/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 *
 * Source: fcitx5-android/fcitx5-android@eb5b50216e70484a009933d9519db76005f1faf3
 * app/src/main/java/org/fcitx/fcitx5/android/input/keyboard/TextKeyboard.kt
 * Kons modification (2026-11-14): retain the layout, caps state machine,
 * punctuation and popup transformations as a pure model, without views,
 * themes, Android preferences or service callbacks.
 */
package uk.yurin.kons.inputmethod.keyboard

import uk.yurin.kons.inputmethod.KeyState
import uk.yurin.kons.inputmethod.KeyStates

class TextKeyboard(
    var keepLettersUppercase: Boolean = false,
    var showLanguageSwitchKey: Boolean = true
) {
    enum class CapsState { None, Once, Lock }

    companion object {
        const val Name = "Text"

        val Layout: List<List<KeyDef>> = listOf(
            listOf(
                AlphabetKey("Q", "1"),
                AlphabetKey("W", "2"),
                AlphabetKey("E", "3"),
                AlphabetKey("R", "4"),
                AlphabetKey("T", "5"),
                AlphabetKey("Y", "6"),
                AlphabetKey("U", "7"),
                AlphabetKey("I", "8"),
                AlphabetKey("O", "9"),
                AlphabetKey("P", "0")
            ),
            listOf(
                AlphabetKey("A", "@"),
                AlphabetKey("S", "*"),
                AlphabetKey("D", "+"),
                AlphabetKey("F", "-"),
                AlphabetKey("G", "="),
                AlphabetKey("H", "/"),
                AlphabetKey("J", "#"),
                AlphabetKey("K", "("),
                AlphabetKey("L", ")")
            ),
            listOf(
                CapsKey(),
                AlphabetKey("Z", "'"),
                AlphabetKey("X", ":"),
                AlphabetKey("C", "\""),
                AlphabetKey("V", "?"),
                AlphabetKey("B", "!"),
                AlphabetKey("N", "~"),
                AlphabetKey("M", "\\"),
                BackspaceKey()
            ),
            listOf(
                LayoutSwitchKey("?123", ""),
                CommaKey(0.1f, KeyDef.Appearance.Variant.Alternative),
                LanguageKey(),
                SpaceKey(),
                SymbolKey(".", 0.1f, KeyDef.Appearance.Variant.Alternative),
                ReturnKey()
            )
        )
    }

    val layout: List<List<KeyDef>> get() = Layout

    val popupsEnabled: Boolean get() = true

    var capsState: CapsState = CapsState.None
        private set

    var inputMethodLabel: String = " "
        private set

    private var punctuationMapping: Map<String, String> = emptyMap()

    val capsIcon: KeyDef.Icon
        get() = when (capsState) {
            CapsState.None -> KeyDef.Icon.CapsNone
            CapsState.Once -> KeyDef.Icon.CapsOnce
            CapsState.Lock -> KeyDef.Icon.CapsLock
        }

    fun isKeyVisible(key: KeyDef): Boolean = showLanguageSwitchKey || key !is LanguageKey

    /** Apply the upstream caps transformation before dispatching the returned action. */
    fun onAction(action: KeyAction, source: KeyActionSource = KeyActionSource.Keyboard): KeyAction {
        var transformed = action
        when (action) {
            is KeyAction.FcitxKeyAction -> when (source) {
                KeyActionSource.Keyboard -> {
                    when (capsState) {
                        CapsState.None -> transformed = action.copy(act = action.act.lowercase())
                        CapsState.Once -> {
                            transformed = action.copy(
                                act = action.act.uppercase(),
                                states = KeyStates(KeyState.Virtual, KeyState.Shift)
                            )
                            switchCapsState()
                        }
                        CapsState.Lock -> transformed = action.copy(
                            act = action.act.uppercase(),
                            states = KeyStates(KeyState.Virtual, KeyState.CapsLock)
                        )
                    }
                }
                KeyActionSource.Popup -> {
                    if (capsState == CapsState.Once) switchCapsState()
                }
            }
            is KeyAction.CapsAction -> switchCapsState(action.lock)
            else -> {}
        }
        return transformed
    }

    fun onAttach() {
        capsState = CapsState.None
    }

    fun onPunctuationUpdate(mapping: Map<String, String>) {
        punctuationMapping = mapping
    }

    fun onInputMethodUpdate(
        displayName: String,
        subModeLabel: String = "",
        subModeName: String = ""
    ) {
        inputMethodLabel = buildString {
            append(displayName)
            subModeLabel.ifEmpty { subModeName }.takeIf { it.isNotEmpty() }?.let {
                append(" ($it)")
            }
        }
        capsState = CapsState.None
    }

    /** Display-only transformations never alter the key's original action text. */
    fun displayText(appearance: KeyDef.Appearance.Text): String {
        if (appearance.role == KeyDef.Role.Space) return inputMethodLabel
        val text = appearance.displayText
        if (appearance is KeyDef.Appearance.AltText) {
            return if (text.length == 1 && text[0].isLetter()) {
                if (keepLettersUppercase) text.uppercase() else transformAlphabet(text)
            } else text
        }
        return if (text.isNotEmpty() && !text[0].isLetter() && !text[0].isWhitespace()) {
            transformPunctuation(text)
        } else text
    }

    fun alternateText(appearance: KeyDef.Appearance.AltText): String =
        transformPunctuation(appearance.altText)

    fun transformPopup(popup: KeyDef.Popup): KeyDef.Popup = when (popup) {
        is KeyDef.Popup.AltPreview -> KeyDef.Popup.AltPreview(
            transformPopupPreview(popup.content),
            transformPopupPreview(popup.alternative)
        )
        is KeyDef.Popup.Preview -> KeyDef.Popup.Preview(transformPopupPreview(popup.content))
        is KeyDef.Popup.Keyboard.Preset -> {
            val label = popup.label
            if (label.length == 1 && label[0].isLetter()) {
                popup.copy(label = transformAlphabet(label))
            } else popup
        }
        is KeyDef.Popup.Keyboard.Explicit, is KeyDef.Popup.Menu -> popup
    }

    /** Popup labels may be localized punctuation; their action values stay verbatim. */
    fun popupDisplayText(popup: KeyDef.Popup.Keyboard, value: String): String =
        if (popup is KeyDef.Popup.Keyboard.Preset && popup.transformPunctuation) {
            transformPunctuation(value)
        } else value

    private fun transformAlphabet(text: String): String = when (capsState) {
        CapsState.None -> text.lowercase()
        else -> text.uppercase()
    }

    private fun transformPunctuation(text: String): String = punctuationMapping.getOrDefault(text, text)

    private fun transformPopupPreview(text: String): String {
        if (text.length != 1) return text
        return if (text[0].isLetter()) transformAlphabet(text) else transformPunctuation(text)
    }

    private fun switchCapsState(lock: Boolean = false) {
        capsState = if (lock) {
            when (capsState) {
                CapsState.Lock -> CapsState.None
                else -> CapsState.Lock
            }
        } else {
            when (capsState) {
                CapsState.None -> CapsState.Once
                else -> CapsState.None
            }
        }
    }
}

/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 *
 * Source: fcitx5-android/fcitx5-android@eb5b50216e70484a009933d9519db76005f1faf3
 * app/src/main/java/org/fcitx/fcitx5/android/input/keyboard/KeyDefPreset.kt
 * Kons modification (2026-11-14): use semantic icons, roles, text styles and
 * feedback; retain actions, widths and popup contents without Android resources.
 */
package uk.yurin.kons.inputmethod.keyboard

import uk.yurin.kons.inputmethod.KeyState
import uk.yurin.kons.inputmethod.KeyStates
import uk.yurin.kons.inputmethod.KeySym
import uk.yurin.kons.inputmethod.keyboard.KeyDef.Appearance.Border
import uk.yurin.kons.inputmethod.keyboard.KeyDef.Appearance.Variant

val NumLockState = KeyStates(KeyState.NumLock, KeyState.Virtual)

class SymbolKey(
    val symbol: String,
    percentWidth: Float = 0.1f,
    variant: Variant = Variant.Normal,
    popup: Array<Popup>? = null
) : KeyDef(
    Appearance.Text(
        displayText = symbol,
        textSize = 23f,
        percentWidth = percentWidth,
        variant = variant
    ),
    setOf(
        Behavior.Press(KeyAction.FcitxKeyAction(symbol))
    ),
    popup ?: arrayOf(
        Popup.Preview(symbol),
        Popup.Keyboard.Preset(symbol)
    )
)

class AlphabetKey(
    val character: String,
    val punctuation: String,
    variant: Variant = Variant.Normal,
    popup: Array<Popup>? = null
) : KeyDef(
    Appearance.AltText(
        displayText = character,
        altText = punctuation,
        textSize = 23f,
        variant = variant
    ),
    setOf(
        Behavior.Press(KeyAction.FcitxKeyAction(character)),
        Behavior.Swipe(KeyAction.FcitxKeyAction(punctuation))
    ),
    popup ?: arrayOf(
        Popup.AltPreview(character, punctuation),
        Popup.Keyboard.Preset(character)
    )
)

class AlphabetDigitKey(
    val character: String,
    altText: String,
    val sym: Int,
    popup: Array<Popup>? = null
) : KeyDef(
    Appearance.AltText(
        displayText = character,
        altText = altText,
        textSize = 23f
    ),
    setOf(
        Behavior.Press(KeyAction.FcitxKeyAction(character)),
        Behavior.Swipe(KeyAction.SymAction(KeySym(sym), NumLockState))
    ),
    popup ?: arrayOf(
        Popup.AltPreview(character, altText),
        Popup.Keyboard.Preset(character)
    )
) {
    constructor(
        char: String,
        digit: Int,
        popup: Array<Popup>? = null
    ) : this(
        char,
        digit.toString(),
        0xffb0 + digit,
        popup
    )
}

class CapsKey : KeyDef(
    Appearance.Image(
        icon = KeyDef.Icon.CapsNone,
        role = KeyDef.Role.Caps,
        percentWidth = 0.15f,
        variant = Variant.Alternative
    ),
    setOf(
        Behavior.Press(KeyAction.CapsAction(false)),
        Behavior.LongPress(KeyAction.CapsAction(true)),
        Behavior.DoubleTap(KeyAction.CapsAction(true))
    )
)

class LayoutSwitchKey(
    displayText: String,
    val to: String = "",
    percentWidth: Float = 0.15f,
    variant: Variant = Variant.Alternative
) : KeyDef(
    Appearance.Text(
        displayText,
        textSize = 16f,
        textStyle = KeyDef.TextStyle.Bold,
        percentWidth = percentWidth,
        variant = variant
    ),
    setOf(
        Behavior.Press(KeyAction.LayoutSwitchAction(to))
    )
)

class BackspaceKey(
    percentWidth: Float = 0.15f,
    variant: Variant = Variant.Alternative
) : KeyDef(
    Appearance.Image(
        icon = KeyDef.Icon.Backspace,
        percentWidth = percentWidth,
        variant = variant,
        role = KeyDef.Role.Backspace,
        feedback = KeyDef.Feedback.Delete
    ),
    setOf(
        Behavior.Press(KeyAction.SymAction(KeySym(0xff08))),
        Behavior.Repeat(KeyAction.SymAction(KeySym(0xff08)))
    )
)

class QuickPhraseKey : KeyDef(
    Appearance.Image(
        icon = KeyDef.Icon.QuickPhrase,
        variant = Variant.Alternative,
        role = KeyDef.Role.QuickPhrase
    ),
    setOf(
        Behavior.Press(KeyAction.QuickPhraseAction),
        Behavior.LongPress(KeyAction.UnicodeAction)
    )
)

class CommaKey(
    percentWidth: Float,
    variant: Variant,
) : KeyDef(
    Appearance.ImageText(
        displayText = ",",
        textSize = 23f,
        percentWidth = percentWidth,
        variant = variant,
        icon = KeyDef.Icon.Emoji
    ),
    setOf(
        Behavior.Press(KeyAction.FcitxKeyAction(","))
    ),
    arrayOf(
        Popup.Preview(","),
        Popup.Menu(
            arrayOf(
                Popup.Menu.Item(
                    "Emoji",
                    KeyDef.Icon.Emoji,
                    KeyAction.PickerSwitchAction()
                ),
                Popup.Menu.Item(
                    "QuickPhrase",
                    KeyDef.Icon.QuickPhrase,
                    KeyAction.QuickPhraseAction
                ),
                Popup.Menu.Item(
                    "Unicode",
                    KeyDef.Icon.Unicode,
                    KeyAction.UnicodeAction
                )
            )
        )
    )
)

class LanguageKey : KeyDef(
    Appearance.Image(
        icon = KeyDef.Icon.Language,
        variant = Variant.AltForeground,
        role = KeyDef.Role.Language
    ),
    setOf(
        Behavior.Press(KeyAction.LangSwitchAction),
        Behavior.LongPress(KeyAction.ShowInputMethodPickerAction)
    )
)

class SpaceKey : KeyDef(
    Appearance.Text(
        displayText = " ",
        textSize = 13f,
        percentWidth = 0f,
        border = Border.Special,
        role = KeyDef.Role.Space,
        feedback = KeyDef.Feedback.SpaceBar
    ),
    setOf(
        Behavior.Press(KeyAction.SymAction(KeySym(0x0020))),
        Behavior.LongPress(KeyAction.SpaceLongPressAction)
    )
)

class ReturnKey(percentWidth: Float = 0.15f) : KeyDef(
    Appearance.Image(
        icon = KeyDef.Icon.Return,
        percentWidth = percentWidth,
        variant = Variant.Accent,
        border = Border.Special,
        role = KeyDef.Role.Return,
        feedback = KeyDef.Feedback.Return
    ),
    setOf(
        Behavior.Press(KeyAction.SymAction(KeySym(0xff0d)))
    ),
    arrayOf(
        Popup.Menu(
            arrayOf(
                Popup.Menu.Item(
                    "Emoji", KeyDef.Icon.Emoji, KeyAction.PickerSwitchAction()
                )
            )
        )
    ),
)

class ImageLayoutSwitchKey(
    icon: KeyDef.Icon,
    to: String,
    percentWidth: Float = 0.1f,
    variant: Variant = Variant.AltForeground,
    role: KeyDef.Role? = null
) : KeyDef(
    Appearance.Image(
        icon = icon,
        percentWidth = percentWidth,
        variant = variant,
        role = role
    ),
    setOf(
        Behavior.Press(KeyAction.LayoutSwitchAction(to))
    )
)

class ImagePickerSwitchKey(
    icon: KeyDef.Icon,
    to: PickerData.Kind,
    percentWidth: Float = 0.1f,
    variant: Variant = Variant.AltForeground,
    role: KeyDef.Role? = null
) : KeyDef(
    Appearance.Image(
        icon = icon,
        percentWidth = percentWidth,
        variant = variant,
        role = role
    ),
    setOf(
        Behavior.Press(KeyAction.PickerSwitchAction(to))
    )
)

class TextPickerSwitchKey(
    text: String,
    to: PickerData.Kind,
    percentWidth: Float = 0.1f,
    variant: Variant = Variant.AltForeground,
    role: KeyDef.Role? = null
) : KeyDef(
    Appearance.Text(
        displayText = text,
        textSize = 16f,
        percentWidth = percentWidth,
        variant = variant,
        role = role,
        textStyle = KeyDef.TextStyle.Bold
    ),
    setOf(
        Behavior.Press(KeyAction.PickerSwitchAction(to))
    )
)

class MiniSpaceKey : KeyDef(
    Appearance.Image(
        icon = KeyDef.Icon.Space,
        percentWidth = 0.15f,
        variant = Variant.Alternative,
        role = KeyDef.Role.MiniSpace,
        feedback = KeyDef.Feedback.SpaceBar
    ),
    setOf(
        Behavior.Press(KeyAction.SymAction(KeySym(0x0020)))
    )
)

class NumPadKey(
    displayText: String,
    val sym: Int,
    textSize: Float = 16f,
    percentWidth: Float = 0.1f,
    variant: Variant = Variant.Normal
) : KeyDef(
    Appearance.Text(
        displayText,
        textSize = textSize,
        percentWidth = percentWidth,
        variant = variant
    ),
    setOf(
        Behavior.Press(KeyAction.SymAction(KeySym(sym), NumLockState))
    )
)

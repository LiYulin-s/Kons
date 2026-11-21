/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 *
 * Source: fcitx5-android/fcitx5-android@eb5b50216e70484a009933d9519db76005f1faf3
 * app/src/main/java/org/fcitx/fcitx5/android/input/keyboard/KeyDef.kt
 * Kons modification (2026-11-14): replace Android typeface, drawable, view and
 * feedback objects with platform-independent presentation and action data.
 */
package uk.yurin.kons.inputmethod.keyboard

open class KeyDef(
    val appearance: Appearance,
    val behaviors: Set<Behavior>,
    val popup: Array<Popup>? = null
) {
    enum class Icon {
        CapsNone, CapsOnce, CapsLock, Backspace, QuickPhrase, Emoji, Unicode,
        Language, Return, Space, Text, Number, Symbol, Emoticon
    }

    enum class Role {
        Caps, Backspace, QuickPhrase, Language, Space, Return, MiniSpace
    }

    enum class Feedback {
        Standard, Delete, SpaceBar, Return
    }

    enum class TextStyle {
        Normal, Bold, Italic, BoldItalic
    }

    sealed class Appearance(
        /**
         * Fraction of the entire row, not a weight relative to the other keys.
         * Zero-width keys share the row's remaining space equally. Rows whose
         * fixed widths sum to less than one and have no zero-width key are centered.
         */
        val percentWidth: Float,
        val variant: Variant,
        val border: Border,
        val margin: Boolean,
        val role: Role?,
        val feedback: Feedback
    ) {
        enum class Variant {
            Normal, AltForeground, Alternative, Accent
        }

        enum class Border {
            Default, On, Off, Special
        }

        open class Text(
            val displayText: String,
            val textSize: Float,
            val textStyle: TextStyle = TextStyle.Normal,
            percentWidth: Float = 0.1f,
            variant: Variant = Variant.Normal,
            border: Border = Border.Default,
            margin: Boolean = true,
            role: Role? = null,
            feedback: Feedback = Feedback.Standard
        ) : Appearance(percentWidth, variant, border, margin, role, feedback)

        class AltText(
            displayText: String,
            val altText: String,
            textSize: Float,
            textStyle: TextStyle = TextStyle.Normal,
            percentWidth: Float = 0.1f,
            variant: Variant = Variant.Normal,
            border: Border = Border.Default,
            margin: Boolean = true,
            role: Role? = null,
        ) : Text(displayText, textSize, textStyle, percentWidth, variant, border, margin, role)

        class Image(
            val icon: Icon,
            percentWidth: Float = 0.1f,
            variant: Variant = Variant.Normal,
            border: Border = Border.Default,
            margin: Boolean = true,
            role: Role? = null,
            feedback: Feedback = Feedback.Standard
        ) : Appearance(percentWidth, variant, border, margin, role, feedback)

        class ImageText(
            displayText: String,
            textSize: Float,
            textStyle: TextStyle = TextStyle.Normal,
            val icon: Icon,
            percentWidth: Float = 0.1f,
            variant: Variant = Variant.Normal,
            border: Border = Border.Default,
            margin: Boolean = true,
            role: Role? = null
        ) : Text(displayText, textSize, textStyle, percentWidth, variant, border, margin, role)
    }

    sealed class Behavior {
        class Press(val action: KeyAction) : Behavior()

        class LongPress(val action: KeyAction) : Behavior()

        class Repeat(val action: KeyAction) : Behavior()

        class Swipe(val action: KeyAction) : Behavior()

        class DoubleTap(val action: KeyAction) : Behavior()
    }

    sealed class Popup {
        open class Preview(val content: String) : Popup()

        class AltPreview(content: String, val alternative: String) : Preview(content)

        sealed class Keyboard : Popup() {
            data class Preset(val label: String, val transformPunctuation: Boolean = true) : Keyboard()

            class Explicit(val items: Array<String>) : Keyboard()

            /** A missing preset means that this key has no long-press keyboard. */
            fun resolveItems(): Array<String>? = when (this) {
                is Preset -> PopupPreset[label]
                is Explicit -> items
            }
        }

        class Menu(val items: Array<Item>) : Popup() {
            class Item(val label: String, val icon: Icon, val action: KeyAction)
        }
    }
}

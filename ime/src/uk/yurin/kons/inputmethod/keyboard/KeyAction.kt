/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 * SPDX-FileCopyrightText: Copyright 2024 Fcitx5 for Android Contributors
 *
 * Source: fcitx5-android/fcitx5-android@eb5b50216e70484a009933d9519db76005f1faf3
 * app/src/main/java/org/fcitx/fcitx5/android/input/keyboard/KeyAction.kt
 * Action source enum: input/keyboard/KeyActionListener.kt (same Java package root).
 * QWERTY mapping: codegen/src/main/java/org/fcitx/fcitx5/android/codegen/GenScancodeMapping.kt
 * Kons modification (2026-11-14): remove Android-generated mappings and picker
 * window dependency; retain unshifted Linux evdev codes as pure action data.
 */
package uk.yurin.kons.inputmethod.keyboard

import uk.yurin.kons.inputmethod.KeyStates
import uk.yurin.kons.inputmethod.KeySym

sealed class KeyAction {

    data class FcitxKeyAction(
        val act: String,
        /** Linux evdev code; the Fcitx/XKB +8 offset is not applied here. */
        val code: Int = characterToEvdevCode(act),
        val states: KeyStates = KeyStates.Virtual
    ) : KeyAction()

    data class SymAction(val sym: KeySym, val states: KeyStates = KeyStates.Virtual) : KeyAction()

    data class CommitAction(val text: String) : KeyAction()

    data class CapsAction(val lock: Boolean) : KeyAction()

    data object QuickPhraseAction : KeyAction()

    data object UnicodeAction : KeyAction()

    data object LangSwitchAction : KeyAction()

    data object ShowInputMethodPickerAction : KeyAction()

    data class LayoutSwitchAction(val act: String = "") : KeyAction()

    data class MoveSelectionAction(val start: Int = 0, val end: Int = 0) : KeyAction()

    data class DeleteSelectionAction(val totalCnt: Int = 0) : KeyAction()

    data class PickerSwitchAction(val key: PickerData.Kind? = null) : KeyAction()

    data object SpaceLongPressAction : KeyAction()
}

/** Origin of an action, extracted from the upstream KeyActionListener. */
enum class KeyActionSource {
    Keyboard, Popup
}

/**
 * The upstream generated QWERTY character mapping, without its Android key-code
 * table or code generator. Unmapped and multi-scalar strings keep their entire
 * text and have no physical key association (evdev KEY_RESERVED = 0).
 */
private fun characterToEvdevCode(text: String): Int {
    if (text.length != 1) return 0
    return when (text[0]) {
        '`' -> 41
        '1' -> 2
        '2' -> 3
        '3' -> 4
        '4' -> 5
        '5' -> 6
        '6' -> 7
        '7' -> 8
        '8' -> 9
        '9' -> 10
        '0' -> 11
        '-' -> 12
        '=' -> 13
        'Q' -> 16
        'W' -> 17
        'E' -> 18
        'R' -> 19
        'T' -> 20
        'Y' -> 21
        'U' -> 22
        'I' -> 23
        'O' -> 24
        'P' -> 25
        '[' -> 26
        ']' -> 27
        '\\' -> 43
        'A' -> 30
        'S' -> 31
        'D' -> 32
        'F' -> 33
        'G' -> 34
        'H' -> 35
        'J' -> 36
        'K' -> 37
        'L' -> 38
        ';' -> 39
        '\'' -> 40
        'Z' -> 44
        'X' -> 45
        'C' -> 46
        'V' -> 47
        'B' -> 48
        'N' -> 49
        'M' -> 50
        ',' -> 51
        '.' -> 52
        '/' -> 53
        else -> 0
    }
}

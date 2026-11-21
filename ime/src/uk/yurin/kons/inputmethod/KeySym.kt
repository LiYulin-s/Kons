/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 *
 * Kons modification (2026-11-14): retained core/KeySym.kt's keysym value wrapper;
 * removed Android KeyEvent and key-code mapping.
 */
package uk.yurin.kons.inputmethod

/** An XKB/Fcitx keysym, not an evdev key code or a Unicode scalar value. */
@JvmInline
value class KeySym(val sym: Int) {
    override fun toString() = "0x" + sym.toString(16).padStart(4, '0')
}

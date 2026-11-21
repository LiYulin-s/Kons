// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

/** Direct Unicode/Latin-1 and XKB keypad text; callers still validate printable scalars. */
internal fun textScalarForKeysym(keysym: Long): Int = when {
    keysym in 0x20L..0xffL -> keysym.toInt()
    keysym in 0xffb0L..0xffb9L -> '0'.code + (keysym - 0xffb0L).toInt()
    keysym in 0xffaaL..0xffafL -> '*'.code + (keysym - 0xffaaL).toInt()
    keysym == 0xff80L -> ' '.code
    keysym == 0xffbdL -> '='.code
    keysym and 0xff000000L == 0x01000000L -> (keysym and 0xffffff).toInt()
    else -> 0
}

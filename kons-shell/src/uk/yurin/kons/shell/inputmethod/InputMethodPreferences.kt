// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.inputmethod

import kotlinx.serialization.Serializable

@Serializable
internal enum class OskMode { AutoTouch, Always, Manual }

@Serializable
internal data class InputMethodPreferences(val oskMode: OskMode = OskMode.AutoTouch)

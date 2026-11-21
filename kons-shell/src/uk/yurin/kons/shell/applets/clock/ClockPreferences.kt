// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.clock

import kotlinx.serialization.Serializable

@Serializable
internal data class ClockPreferences(
    val use24Hour: Boolean = true,
    val showSeconds: Boolean = false,
    val showDateInTopbar: Boolean = false,
)

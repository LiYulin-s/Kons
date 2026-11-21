// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.scope

import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.StateFlow

/** Availability of the session's input method engine. */
enum class InputMethodStatus { Starting, Ready, Unavailable, Closed }

/** Read-only summary of one installed input method engine for SDK consumers. */
data class InputMethodSummary(
    val id: String,
    val name: String,
    val nativeName: String = "",
    val label: String = "",
    val languageCode: String = "",
)

/** Current engine catalog and enabled order visible to SDK applets. */
data class InputMethodCatalog(
    val available: List<InputMethodSummary> = emptyList(),
    val enabled: List<String> = emptyList(),
    val current: String = "",
)

/** Session-scoped input method status visible to SDK components. */
data class InputMethodSessionState(
    val status: InputMethodStatus = InputMethodStatus.Starting,
    val currentMethod: InputMethodSummary? = null,
    val panelVisible: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * Session input method controls exposed through [ShellScope].
 *
 * Operations return `null` on success (or a harmless stale-context no-op) and
 * an error message when the session engine rejects or cannot execute the call.
 */
@Stable
interface InputMethods {
    val state: StateFlow<InputMethodSessionState>
    val methods: StateFlow<InputMethodCatalog>
    suspend fun select(id: String): String?
    suspend fun next(): String?
    suspend fun toggle(): String?
    fun togglePanel()
}

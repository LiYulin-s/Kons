// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uk.yurin.kons.scope.InputMethodCatalog
import uk.yurin.kons.scope.InputMethodSessionState
import uk.yurin.kons.scope.InputMethodStatus
import uk.yurin.kons.scope.InputMethods

/**
 * Explicit UI-only fixture mirroring [TestInputMethodPlatform]: it never claims
 * a real input engine is running, and operations record their last call instead
 * of pretending to succeed.
 */
internal class TestInputMethodControls(
    val sessionState: MutableStateFlow<InputMethodSessionState> = MutableStateFlow(
        InputMethodSessionState(status = InputMethodStatus.Closed),
    ),
    val inventory: MutableStateFlow<InputMethodCatalog> = MutableStateFlow(
        InputMethodCatalog(),
    ),
) : InputMethods {
    override val state: StateFlow<InputMethodSessionState> = sessionState.asStateFlow()
    override val methods: StateFlow<InputMethodCatalog> = inventory.asStateFlow()

    var lastSelected: String? = null
        private set
    var nextCalls = 0
        private set
    var toggleCalls = 0
        private set
    var panelToggleCalls = 0
        private set

    override suspend fun select(id: String): String {
        lastSelected = id
        return "No engine configured for this UI fixture"
    }

    override suspend fun next(): String {
        nextCalls++
        return "No engine configured for this UI fixture"
    }

    override suspend fun toggle(): String {
        toggleCalls++
        return "No engine configured for this UI fixture"
    }

    override fun togglePanel() {
        panelToggleCalls++
    }
}

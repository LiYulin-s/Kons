// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.inputmethod

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import uk.yurin.kons.inputmethod.candidate.CandidateActionMenu
import uk.yurin.kons.inputmethod.candidate.DesktopCandidatePopup
import uk.yurin.kons.inputmethod.osk.OnScreenKeyboard
import uk.yurin.kons.inputmethod.ui.InputMethodSelector
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.shell.runtime.ShellSession

/** The full-root container has no hit node; only its real surfaces receive input. */
@Composable
internal fun InputMethodLayer(
    host: ShellInputMethodHost,
    session: ShellSession,
    modifier: Modifier = Modifier,
) {
    val backend = LocalWlroots.current
    val state by host.uiState.collectAsState()
    val interaction by host.platform.interaction.collectAsState()
    val density = LocalDensity.current.density
    // Output inventories/configuration change independently of keypresses. Keep
    // this projection outside the per-key composition path.
    val outputs by produceState<List<Rect>>(emptyList(), backend) {
        backend.outputs.collectLatest { outputs ->
            if (outputs.isEmpty()) value = emptyList()
            else combine(combine(outputs.map { it.state }) { it.toList() }, backend.state) { snapshots, backendState ->
                val desktop = backendState.desktopBounds
                snapshots.filter { it.isAlive && it.enabled && it.bounds.width > 0 && it.bounds.height > 0 }.map {
                    Rect(
                        (it.bounds.left - desktop.left).toFloat(),
                        (it.bounds.top - desktop.top).toFloat(),
                        (it.bounds.right - desktop.left).toFloat(),
                        (it.bounds.bottom - desktop.top).toFloat(),
                    )
                }
            }.collect { value = it }
        }
    }
    val caret = remember(state.caret) { state.caret?.let { Rect(it.x, it.y, it.x + it.width, it.y + it.height) } }
    val nativeOwner = host.platform.nativeWindowId?.let(session.wm::slotId)
    val dragging = session.drag.isActive
    val requested = host.wantsPanel
    val pointer = Offset(interaction.x, interaction.y)
    val availableOutputs = outputs
    SideEffect {
        host.presentation.update(
            availableOutputs, pointer, state.target, nativeOwner,
            null, caret, requested, dragging, density,
        )
        host.platform.reportPanelVisible(host.panelVisible)
    }
    Box(modifier.fillMaxSize()) {
        if (host.panelVisible) {
            OnScreenKeyboard(
                controller = host,
                panelBounds = host.presentation.panelBounds,
                outputBounds = host.presentation.outputBounds,
            )
        } else if (!state.contentType.protected && state.target != null &&
            (state.preedit?.text?.isNotEmpty() == true || state.candidates?.items?.isNotEmpty() == true ||
                state.candidates?.auxiliary?.isNotEmpty() == true)
        ) {
            InputPopup(host, selector = false) { DesktopCandidatePopup(host) }
        }
        if (host.selectorOpen) InputPopup(host, selector = true) { InputMethodSelector(host) }
        val menu = host.actionMenu
        if (!host.selectorOpen && menu != null) {
            InputPopup(host, selector = false, anchor = menu.anchor) { CandidateActionMenu(host, menu) }
        }
    }
}

@Composable
private fun InputPopup(
    host: ShellInputMethodHost,
    selector: Boolean,
    anchor: Rect? = null,
    content: @Composable () -> Unit,
) {
    val output = host.presentation.outputBounds ?: return
    val density = LocalDensity.current
    val inset = with(density) { 8.dp.toPx() }
    val maximumWidth = with(density) {
        when {
            selector -> 320.dp.roundToPx()
            anchor != null -> 320.dp.roundToPx()
            else -> 720.dp.roundToPx()
        }
    }
    val interaction by host.platform.interaction.collectAsState()
    val selectorAnchor = remember { Offset(interaction.x, interaction.y) }
    Layout(content = content, modifier = Modifier.fillMaxSize()) { children, constraints ->
        val availableWidth = (output.width - 2 * inset).toInt().coerceAtLeast(0)
        val availableHeight = (output.height - 2 * inset).toInt().coerceAtLeast(0)
        if (availableWidth == 0 || availableHeight == 0) {
            layout(constraints.maxWidth, constraints.maxHeight) {}
        } else {
            val child = children.single().measure(
                Constraints(maxWidth = minOf(maximumWidth, availableWidth), maxHeight = availableHeight),
            )
            val bounds = if (anchor != null) host.presentation.popupBounds(anchor, IntSize(child.width, child.height))
            else if (!selector) host.presentation.candidateBounds(IntSize(child.width, child.height)) else {
                val left = selectorAnchor.x.coerceIn(output.left + inset, output.right - inset - child.width)
                val top = (host.presentation.panelBounds?.top?.minus(child.height + inset) ?: (selectorAnchor.y + inset))
                    .coerceIn(output.top + inset, output.bottom - inset - child.height)
                Rect(left, top, left + child.width, top + child.height)
            }
            layout(constraints.maxWidth, constraints.maxHeight) {
                bounds?.let { child.place(it.left.roundToInt(), it.top.roundToInt()) }
            }
        }
    }
}

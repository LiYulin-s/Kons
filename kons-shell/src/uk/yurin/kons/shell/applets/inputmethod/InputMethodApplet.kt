// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.inputmethod

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.InputMethodChoice
import uk.yurin.kons.inputmethod.ui.imeNoFocus
import uk.yurin.kons.inputmethod.ui.inputMethodDetail
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_keyboard
import uk.yurin.kons.resources.ic_keyboard_hide
import uk.yurin.kons.resources.ic_language
import uk.yurin.kons.scope.InputMethodStatus
import uk.yurin.kons.scope.InputMethodSummary
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon

internal val InputMethodApplet: AppletSpec<Unit> = applet(
    label = "Input method",
    id = "uk.yurin.kons.shell.InputMethod",
) {
    preservesEditorFocus()
    popoverSize(width = 300.dp, height = 340.dp, wrapHeight = true)

    compact { _, modifier ->
        val state by inputMethod.state.collectAsState()
        ShellIcon(
            Res.drawable.ic_language,
            null,
            modifier,
            tint = if (state.status == InputMethodStatus.Unavailable) MaterialTheme.colorScheme.error
            else LocalContentColor.current,
        )
    }

    compactLabel { _ ->
        val state by inputMethod.state.collectAsState()
        val methods by inputMethod.methods.collectAsState()
        inputMethodShortLabel(
            state.status,
            methods.current,
            state.currentMethod ?: methods.available.firstOrNull { it.id == methods.current },
            methods.enabled.isEmpty(),
        )
    }

    grid { _ ->
        item(key = "engine", span = AppletTileSpan.Half, expandable = true) { modifier ->
            val state by inputMethod.state.collectAsState()
            val methods by inputMethod.methods.collectAsState()
            var operationError by remember { mutableStateOf<String?>(null) }
            val unavailable = state.status == InputMethodStatus.Unavailable ||
                state.status == InputMethodStatus.Closed
            val engine = state.currentMethod ?: methods.available.firstOrNull { it.id == methods.current }
            val engineName = inputMethodName(state.status, methods.current, engine, methods.enabled.isEmpty())
            val detail = operationError ?: if (unavailable) state.errorMessage else null
            QuickControlTile(
                label = "Input method",
                subtitle = detail ?: engineName,
                icon = { ShellIcon(Res.drawable.ic_language, null) },
                onClick = { coroutineScope.launch { operationError = inputMethod.next() } },
                modifier = modifier.imeNoFocus(),
                enabled = !unavailable && methods.enabled.isNotEmpty(),
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Choose input method",
            )
        }
        item(key = "osk", span = AppletTileSpan.Half, expandable = false) { modifier ->
            val state by inputMethod.state.collectAsState()
            QuickControlTile(
                label = "On-screen keyboard",
                subtitle = if (state.panelVisible) "Visible" else "Hidden",
                icon = {
                    ShellIcon(
                        if (state.panelVisible) Res.drawable.ic_keyboard_hide else Res.drawable.ic_keyboard,
                        null,
                    )
                },
                onClick = { inputMethod.togglePanel() },
                modifier = modifier.imeNoFocus(),
                checked = state.panelVisible,
                expanded = false,
            )
        }
    }

    full { _, modifier ->
        val state by inputMethod.state.collectAsState()
        val methods by inputMethod.methods.collectAsState()
        var operationError by remember { mutableStateOf<String?>(null) }
        val unavailable = state.status == InputMethodStatus.Unavailable ||
            state.status == InputMethodStatus.Closed
        Column(
            modifier
                .fillMaxWidth()
                .testTag(ImeTags.Panel)
                .imeNoFocus()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            InputMethodErrorText(
                unavailable,
                state.errorMessage,
                operationError,
                Modifier.padding(bottom = 2.dp),
            )
            if (methods.enabled.isEmpty()) {
                Text(
                    "No engines enabled",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            val byId = methods.available.associateBy(InputMethodSummary::id)
            for (id in methods.enabled) {
                val info = byId[id]
                InputMethodChoice(
                    id = id,
                    name = info?.name ?: id,
                    detail = inputMethodDetail(info?.name, info?.nativeName, info?.label),
                    current = methods.current == id || state.currentMethod?.id == id,
                    enabled = state.status == InputMethodStatus.Ready,
                    onSelect = { coroutineScope.launch { operationError = inputMethod.select(id) } },
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            SettingSwitch(
                label = "On-screen keyboard",
                checked = state.panelVisible,
                modifier = Modifier.testTag(ImeTags.OskToggle).imeNoFocus(),
            ) { inputMethod.togglePanel() }
        }
    }
}

/** Concise top-bar indicator label so input method chips don't crowd the top bar. */
internal fun inputMethodShortLabel(
    status: InputMethodStatus,
    current: String,
    method: InputMethodSummary?,
    noEnabled: Boolean,
): String = when {
    status == InputMethodStatus.Starting -> "…"
    status == InputMethodStatus.Unavailable || status == InputMethodStatus.Closed -> "!"
    noEnabled -> ""
    method != null -> method.label.takeIf { it.isNotBlank() && it.length <= 6 }
        ?: method.languageCode.takeIf { it.isNotBlank() }?.substringBefore("_")?.uppercase()
        ?: method.name.take(6)
    else -> current.removePrefix("keyboard-").uppercase().take(4)
}

/** Full engine name used in Control Center tiles and accessibility descriptions. */
internal fun inputMethodName(
    status: InputMethodStatus,
    current: String,
    method: InputMethodSummary?,
    noEnabled: Boolean,
): String = when {
    status == InputMethodStatus.Starting -> "Starting…"
    status == InputMethodStatus.Unavailable -> "Unavailable"
    status == InputMethodStatus.Closed -> "Closed"
    noEnabled -> "None"
    method != null -> method.name
    else -> current.ifEmpty { "Unknown" }
}

@Composable
private fun InputMethodErrorText(
    unavailable: Boolean,
    stateError: String?,
    operationError: String?,
    modifier: Modifier = Modifier,
) {
    val detail = when {
        unavailable -> stateError ?: "Input method unavailable"
        else -> operationError ?: return
    }
    Text(
        detail,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier,
    )
}

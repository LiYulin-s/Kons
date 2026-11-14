package uk.yurin.kons.shell.portal.access

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface
import uk.yurin.kons.shell.portal.dialog.PortalIcon

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalAccess(
    prompt: PortalPrompt.Access,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: (Map<String, String>) -> Unit,
    modifier: Modifier,
) {
    val selected = remember(prompt.choices) {
        mutableStateMapOf<String, String>().apply {
            prompt.choices.forEach { choice ->
                this[choice.id] = if (choice.options.isEmpty() && choice.selected.isEmpty()) "false" else choice.selected
            }
        }
    }
    val valid = prompt.choices.all { choice ->
        val value = selected[choice.id]
        if (choice.options.isEmpty()) value == "true" || value == "false"
        else choice.options.any { it.id == value }
    }
    val choiceControlCount = remember(prompt.choices) { prompt.choices.sumOf { maxOf(1, it.options.size) } }
    val choiceControlStarts = remember(prompt.choices) {
        IntArray(prompt.choices.size).apply {
            var next = 0
            prompt.choices.forEachIndexed { index, choice ->
                this[index] = next
                next += maxOf(1, choice.options.size)
            }
        }
    }
    val denyIndex = choiceControlCount
    val grantIndex = denyIndex + 1
    val focus = remember(choiceControlCount) { List(choiceControlCount + 2) { FocusRequester() } }
    var focusedIndex by remember { mutableIntStateOf(denyIndex) }

    fun control(index: Int): Modifier = Modifier
        .focusRequester(focus[index])
        .onFocusChanged { if (it.isFocused) focusedIndex = index }

    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = prompt.modal,
        outputBounds = outputBounds,
        paneTitle = "$appName · 访问授权",
        focusRequester = focus[focusedIndex.takeUnless { it == grantIndex && !valid } ?: denyIndex],
        onCancel = onCancel,
        onTab = { backwards ->
            val last = if (valid) grantIndex else denyIndex
            val next = if (backwards) (focusedIndex - 1).let { if (it < 0) last else it.coerceAtMost(last) }
            else (focusedIndex + 1).let { if (it > last) 0 else it }
            focusedIndex = next
            focus[next].requestFocus()
        },
        header = {
            PortalApplicationHeader(appName, appIcon, iconLoader, "访问授权")
        },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onCancel, modifier = control(denyIndex).testTag("portal-deny")) {
                    Text(prompt.denyLabel.ifBlank { "Deny" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = { if (valid) onConfirm(selected.toMap()) },
                    enabled = valid,
                    modifier = control(grantIndex).testTag("portal-grant"),
                ) {
                    Text(prompt.grantLabel.ifBlank { "Allow" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        modifier = modifier,
    ) {
        Text(prompt.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("portal-request-title"))
        if (prompt.subtitle.isNotEmpty()) {
            Text(prompt.subtitle, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (prompt.icon != null) {
            PortalIcon(prompt.icon, iconLoader, null, Modifier.testTag("portal-request-icon"))
        }
        if (prompt.body.isNotEmpty()) Text(prompt.body, style = MaterialTheme.typography.bodyMedium)
        for ((choiceIndex, choice) in prompt.choices.withIndex()) {
            if (choice.options.isEmpty()) {
                val index = choiceControlStarts[choiceIndex]
                val checked = selected[choice.id] == "true"
                Row(
                    control(index)
                        .fillMaxWidth()
                        .testTag("portal-choice-${choice.id}")
                        .toggleable(checked, role = Role.Checkbox, onValueChange = { selected[choice.id] = it.toString() })
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Text(choice.label, modifier = Modifier.weight(1f))
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(choice.label, style = MaterialTheme.typography.titleSmall)
                    for ((optionIndex, option) in choice.options.withIndex()) {
                        val index = choiceControlStarts[choiceIndex] + optionIndex
                        val chosen = selected[choice.id] == option.id
                        Row(
                            control(index)
                                .fillMaxWidth()
                                .testTag("portal-choice-${choice.id}-${option.id}")
                                .selectable(chosen, role = Role.RadioButton, onClick = { selected[choice.id] = option.id })
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = chosen, onClick = null)
                            Text(option.label, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}


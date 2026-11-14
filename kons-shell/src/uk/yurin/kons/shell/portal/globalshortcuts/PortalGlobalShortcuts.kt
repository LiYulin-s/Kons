package uk.yurin.kons.shell.portal.globalshortcuts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface
import uk.yurin.kons.shell.keybind.ChordEditor

/** Uses the shell's real chord chips and key picker, never a free-form fake trigger field. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalGlobalShortcuts(
    prompt: PortalPrompt.GlobalShortcuts,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: (Map<String, List<KeyChord>>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val model = prompt.model
    val snapshot by model.state.collectAsState()
    val cancelFocus = remember(prompt.identity.handle) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val title = if (prompt.configuring) "配置全局快捷键" else "批准全局快捷键"
    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = true,
        outputBounds = outputBounds,
        paneTitle = "$appName · $title",
        focusRequester = cancelFocus,
        onCancel = onCancel,
        onTab = { backwards ->
            if (!focusManager.moveFocus(if (backwards) FocusDirection.Previous else FocusDirection.Next)) cancelFocus.requestFocus()
        },
        header = { PortalApplicationHeader(appName, appIcon, iconLoader, title) },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.focusRequester(cancelFocus).testTag("portal-shortcuts-cancel"),
                ) { Text("取消") }
                Button(
                    onClick = { model.approvedChords()?.let(onConfirm) },
                    enabled = snapshot.canConfirm,
                    modifier = Modifier.testTag("portal-shortcuts-confirm"),
                ) { Text(if (prompt.configuring) "保存" else "批准") }
            }
        },
        modifier = modifier,
    ) {
        Text("这些快捷键在其他应用获得焦点时也能触发。仅在本次会话中启用，并可逐项禁用。", style = MaterialTheme.typography.bodyMedium)
        snapshot.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("portal-shortcuts-conflict"))
        }
        if (snapshot.shortcuts.isEmpty()) Text("应用没有请求快捷键", modifier = Modifier.testTag("portal-shortcuts-empty"))
        for (shortcut in snapshot.shortcuts) key(shortcut.id) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().testTag("portal-shortcut-${shortcut.id}"),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = shortcut.enabled,
                            onCheckedChange = { model.setEnabled(shortcut.id, it) },
                            modifier = Modifier.testTag("portal-shortcut-enabled-${shortcut.id}"),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(shortcut.description, style = MaterialTheme.typography.titleSmall)
                            Text(shortcut.id, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    shortcut.preferredTrigger?.let { Text("应用建议：$it", style = MaterialTheme.typography.bodySmall) }
                    if (shortcut.enabled && shortcut.needsKeySelection) {
                        Text("需选择按键", color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("portal-shortcut-needs-key-${shortcut.id}"))
                    }
                    ChordEditor(
                        draft = shortcut.chords,
                        enabled = shortcut.enabled,
                        onDraftChange = { model.setChords(shortcut.id, it) },
                        emptyMessage = if (shortcut.enabled) "请选择按键或明确禁用此快捷键。" else "已禁用此快捷键。",
                        inlineKeyPicker = true,
                    )
                }
            }
        }
    }
}

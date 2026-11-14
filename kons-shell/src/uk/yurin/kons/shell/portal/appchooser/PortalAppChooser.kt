package uk.yurin.kons.shell.portal.appchooser

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.portal.appchooser.PortalApplicationChoice
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_search
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface
import uk.yurin.kons.shell.portal.dialog.PortalIcon
import uk.yurin.kons.shell.ui.ShellIcon

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalAppChooser(
    prompt: PortalPrompt.AppChooser,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: (PortalApplicationChoice) -> Unit,
    modifier: Modifier = Modifier,
) {
    val model = prompt.model
    val snapshot by model.state.collectAsState()
    var query by remember(prompt.identity.handle) { mutableStateOf("") }
    val visible = remember(snapshot.candidates, query) {
        val search = query.trim()
        snapshot.candidates.filter {
            search.isEmpty() || it.id.contains(search, ignoreCase = true) ||
                it.application?.name?.contains(search, ignoreCase = true) == true
        }
    }
    val enabledIds = remember(visible, snapshot.loading) {
        if (snapshot.loading) emptyList() else visible.filter { it.available }.map { it.id }
    }
    val canConfirm = snapshot.canConfirm && snapshot.selectedId in enabledIds
    val cancelFocus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val candidateIds = remember(snapshot.candidates) { snapshot.candidates.map { it.id } }
    val rowFocus = remember(candidateIds) { candidateIds.associate { "row:$it" to FocusRequester() } }
    val rowBringIntoView = remember(candidateIds) { candidateIds.associateWith { BringIntoViewRequester() } }
    val focusRequesters = remember(rowFocus) {
        rowFocus + mapOf("cancel" to cancelFocus, "search" to searchFocus, "confirm" to confirmFocus)
    }
    val controls = remember(enabledIds, canConfirm) {
        listOf("search") + enabledIds.map { "row:$it" } + listOf("cancel") +
            if (canConfirm) listOf("confirm") else emptyList()
    }
    var focusedControl by remember(prompt.identity.handle) { mutableStateOf("cancel") }
    val effectiveFocus = focusedControl.takeIf { it in controls } ?: "cancel"

    LaunchedEffect(controls, focusedControl) {
        if (focusedControl !in controls) {
            focusedControl = "cancel"
            if (state.ownsKeyboardFocus) cancelFocus.requestFocus()
        }
    }

    LaunchedEffect(snapshot.selectedId, enabledIds) {
        val selected = snapshot.selectedId ?: return@LaunchedEffect
        if (selected in enabledIds) {
            withFrameNanos { }
            rowBringIntoView.getValue(selected).bringIntoView()
        }
    }

    fun control(id: String): Modifier = Modifier
        .focusRequester(focusRequesters.getValue(id))
        .onFocusChanged { if (it.isFocused) focusedControl = id }

    fun confirmSelection(expectedId: String? = null) {
        val selected = model.selectedChoice() ?: return
        if (selected.id !in enabledIds || expectedId != null && selected.id != expectedId) return
        onConfirm(selected)
    }

    fun moveSelection(delta: Int, fromRow: String? = null): Boolean {
        if (enabledIds.isEmpty()) return false
        val current = enabledIds.indexOf(fromRow ?: model.selectedChoice()?.id)
        val next = if (current < 0) {
            if (delta > 0) 0 else enabledIds.lastIndex
        } else {
            (current + delta).coerceIn(0, enabledIds.lastIndex)
        }
        model.select(enabledIds[next])
        if (fromRow != null) {
            val target = "row:${enabledIds[next]}"
            focusedControl = target
            focusRequesters.getValue(target).requestFocus()
        }
        return true
    }

    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = prompt.modal,
        outputBounds = outputBounds,
        paneTitle = "$appName · 选择应用",
        focusRequester = focusRequesters.getValue(effectiveFocus),
        onCancel = onCancel,
        onTab = { backwards ->
            val current = controls.indexOf(effectiveFocus)
            val next = (current + if (backwards) controls.size - 1 else 1) % controls.size
            focusedControl = controls[next]
            focusRequesters.getValue(controls[next]).requestFocus()
        },
        header = { PortalApplicationHeader(appName, appIcon, iconLoader, "选择应用") },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onCancel, modifier = control("cancel").testTag("portal-app-cancel")) {
                    Text("取消")
                }
                Button(
                    onClick = { confirmSelection() },
                    enabled = canConfirm,
                    modifier = control("confirm").testTag("portal-app-confirm"),
                ) { Text("打开") }
            }
        },
        modifier = modifier,
    ) {
        Text("选择用于打开内容的应用", style = MaterialTheme.typography.titleMedium)
        val subject = prompt.parameters.filename ?: prompt.parameters.uri ?: prompt.parameters.contentType
        if (!subject.isNullOrBlank()) {
            Text(subject, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("portal-app-subject"))
        }
        TextField(
            value = query,
            onValueChange = { query = it.filter { character -> character != '\n' && character != '\r' && character != '\t' } },
            singleLine = true,
            placeholder = { Text("搜索应用") },
            leadingIcon = { ShellIcon(Res.drawable.ic_search, null) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { confirmSelection() }),
            modifier = control("search").fillMaxWidth().testTag("portal-app-search")
                .onPreviewKeyEvent { event ->
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter -> {
                            if (event.type == KeyEventType.KeyDown) confirmSelection()
                            true
                        }
                        Key.DirectionDown -> if (event.type == KeyEventType.KeyDown) moveSelection(1) else true
                        Key.DirectionUp -> if (event.type == KeyEventType.KeyDown) moveSelection(-1) else true
                        else -> false
                    }
                },
        )
        if (snapshot.loading) {
            Text("正在读取应用信息…", modifier = Modifier.testTag("portal-app-loading"))
        } else if (snapshot.candidates.none { it.available }) {
            Text("没有可用应用", modifier = Modifier.testTag("portal-app-empty"))
        } else if (visible.isEmpty()) {
            Text("没有匹配的应用", modifier = Modifier.testTag("portal-app-no-matches"))
        }
        snapshot.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("portal-app-error"))
        }
        // The shared surface already supplies a bounded scroll container; do not nest a lazy viewport.
        for (candidate in visible) {
            key(candidate.id) {
                val application = candidate.application
                val enabled = !snapshot.loading && application != null
                val selected = snapshot.selectedId == candidate.id && enabled
                Row(
                    control("row:${candidate.id}")
                        .fillMaxWidth()
                        .bringIntoViewRequester(rowBringIntoView.getValue(candidate.id))
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer)
                        .testTag("portal-app-choice-${candidate.id}")
                        .onPreviewKeyEvent { event ->
                            when (event.key) {
                                Key.Enter, Key.NumPadEnter -> {
                                    if (event.type == KeyEventType.KeyDown && enabled) {
                                        model.select(candidate.id)
                                        confirmSelection(candidate.id)
                                    }
                                    true
                                }
                                Key.DirectionDown -> if (event.type == KeyEventType.KeyDown) moveSelection(1, candidate.id) else true
                                Key.DirectionUp -> if (event.type == KeyEventType.KeyDown) moveSelection(-1, candidate.id) else true
                                else -> false
                            }
                        }
                        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = { model.select(candidate.id) })
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PortalIcon(application?.icon, iconLoader, application?.name ?: candidate.id)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            application?.name ?: candidate.id,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            if (application == null) "不可用" else candidate.id,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    RadioButton(selected = selected, onClick = null, enabled = enabled)
                }
            }
        }
    }
}

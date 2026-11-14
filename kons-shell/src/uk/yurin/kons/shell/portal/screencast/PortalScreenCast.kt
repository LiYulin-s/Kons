package uk.yurin.kons.shell.portal.screencast

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.screencast.ScreenCastSharingSession
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface

/** Explicit consent inside the same bounded, owner-focused surface as the other portal pages. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalScreenCast(
    prompt: PortalPrompt.ScreenCast,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: (List<CaptureSource>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val model = prompt.model
    val snapshot by model.state.collectAsState()
    val name = appName.ifBlank { prompt.identity.appId.ifBlank { "未标识的应用" } }
    val cancelFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val sources = remember(snapshot.choices) { snapshot.choices.mapNotNull { it.snapshot.source } }
    val rowFocus = remember(sources) { sources.associate { sourceControl(it) to FocusRequester() } }
    val bringIntoView = remember(sources) { sources.associate { sourceControl(it) to BringIntoViewRequester() } }
    val focus = remember(rowFocus) { rowFocus + mapOf("cancel" to cancelFocus, "confirm" to confirmFocus) }
    val controls = remember(sources, snapshot.canConfirm) {
        listOf("cancel") + sources.map(::sourceControl) + if (snapshot.canConfirm) listOf("confirm") else emptyList()
    }
    var focusedControl by remember(prompt.identity.handle) { mutableStateOf("cancel") }
    val effectiveFocus = focusedControl.takeIf { it in controls } ?: "cancel"

    LaunchedEffect(controls, focusedControl) {
        if (focusedControl !in controls) {
            focusedControl = "cancel"
            if (state.ownsKeyboardFocus) cancelFocus.requestFocus()
        }
    }
    LaunchedEffect(effectiveFocus, bringIntoView) {
        val requester = bringIntoView[effectiveFocus] ?: return@LaunchedEffect
        withFrameNanos { }
        requester.bringIntoView()
    }

    fun control(id: String): Modifier = Modifier
        .focusRequester(focus.getValue(id))
        .onFocusChanged { if (it.isFocused) focusedControl = id }

    fun moveRow(source: CaptureSource, delta: Int): Boolean {
        val index = sources.indexOf(source)
        if (index < 0) return false
        val next = sourceControl(sources[(index + delta).coerceIn(0, sources.lastIndex)])
        focusedControl = next
        focus.getValue(next).requestFocus()
        return true
    }

    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = prompt.modal,
        outputBounds = outputBounds,
        paneTitle = "$name · 屏幕共享",
        focusRequester = focus.getValue(effectiveFocus),
        onCancel = onCancel,
        onTab = { backwards ->
            val current = controls.indexOf(effectiveFocus)
            val next = (current + if (backwards) controls.size - 1 else 1) % controls.size
            focusedControl = controls[next]
            focus.getValue(controls[next]).requestFocus()
        },
        header = { PortalApplicationHeader(name, appIcon, iconLoader, "屏幕共享") },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onCancel, modifier = control("cancel").testTag("portal-screencast-cancel")) {
                    Text("取消")
                }
                Button(
                    onClick = {
                        val selected = model.selection()
                        if (selected.isNotEmpty() && (model.multiple || selected.size == 1)) onConfirm(selected)
                    },
                    enabled = snapshot.canConfirm,
                    modifier = control("confirm").testTag("portal-screencast-confirm"),
                ) { Text("开始共享") }
            }
        },
        modifier = modifier,
    ) {
        Text("选择要共享的内容", style = MaterialTheme.typography.titleMedium)
        Text(
            if (model.multiple) "请选择一个或多个来源。只有点击“开始共享”后，应用才能读取这些画面。"
            else "请选择一个来源。只有点击“开始共享”后，应用才能读取这个画面。",
            style = MaterialTheme.typography.bodyMedium,
        )
        snapshot.error?.let { error ->
            Text(
                error,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("portal-screencast-error").semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (snapshot.choices.isEmpty()) {
            Text("没有可用来源", modifier = Modifier.testTag("portal-screencast-empty"))
        }
        // The shared dialog bounds and scrolls this list, including on narrow outputs.
        for (choice in snapshot.choices) {
            val source = choice.snapshot.source ?: continue
            key(source, choice.snapshot.sourceGeneration) {
                val selected = source in snapshot.selected
                val id = sourceControl(source)
                val title = sourceTitle(choice.snapshot)
                val kind = if (source is CaptureSource.Monitor) "显示器" else "窗口"
                val selection = if (model.multiple) {
                    Modifier.toggleable(selected, role = Role.Checkbox, onValueChange = { model.toggle(source) })
                } else {
                    Modifier.selectable(selected, role = Role.RadioButton, onClick = { model.toggle(source) })
                }
                Column(
                    control(id).fillMaxWidth()
                        .bringIntoViewRequester(bringIntoView.getValue(id))
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer)
                        .testTag("portal-screencast-choice-$id")
                        .onPreviewKeyEvent { event ->
                            when (event.key) {
                                Key.Enter, Key.NumPadEnter -> {
                                    if (event.type == KeyEventType.KeyDown) model.toggle(source)
                                    true
                                }
                                Key.DirectionDown -> if (event.type == KeyEventType.KeyDown) moveRow(source, 1) else true
                                Key.DirectionUp -> if (event.type == KeyEventType.KeyDown) moveRow(source, -1) else true
                                else -> false
                            }
                        }
                        .then(selection).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOfNotNull(kind, choice.snapshot.appId?.takeIf { it.isNotBlank() }).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (model.multiple) Checkbox(selected, onCheckedChange = null)
                        else RadioButton(selected, onClick = null)
                    }
                    val preview = choice.preview
                    if (preview != null) {
                        Image(
                            preview,
                            contentDescription = "$kind · $title 的预览",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp).testTag("portal-screencast-preview-$id"),
                            contentScale = ContentScale.Fit,
                        )
                    } else {
                        Text("正在读取预览…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("portal-screencast-loading-$id"))
                    }
                }
            }
        }
    }
}

/** Parent places this fixed bar above fullscreen content; every session has its own stop action. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalSharingIndicator(
    sharing: List<ScreenCastSharingSession>,
    onStop: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (sharing.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        tonalElevation = 6.dp,
        shadowElevation = 6.dp,
        modifier = modifier.fillMaxWidth().heightIn(max = 200.dp)
            .testTag("portal-sharing-indicator")
            .semantics { paneTitle = "屏幕共享"; isTraversalGroup = true; liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("正在共享屏幕", style = MaterialTheme.typography.titleSmall)
            for ((index, session) in sharing.withIndex()) {
                key(session.sessionHandle) {
                    val app = session.appId.ifBlank { "未标识的应用" }
                    val sourceNames = session.sources.joinToString("、").ifBlank { "屏幕内容" }
                    FlowRow(
                        Modifier.fillMaxWidth().testTag("portal-sharing-session-${session.sessionHandle}"),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(Modifier.weight(1f).align(Alignment.CenterVertically), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(app, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(sourceNames, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                        Button(
                            onClick = { onStop(session.sessionHandle) },
                            modifier = Modifier.testTag("portal-sharing-stop-${session.sessionHandle}")
                                .semantics { contentDescription = "停止 $app 的屏幕共享：$sourceNames" },
                        ) { Text("停止共享") }
                    }
                    if (index != sharing.lastIndex) HorizontalDivider()
                }
            }
        }
    }
}

private fun sourceControl(source: CaptureSource): String = when (source) {
    is CaptureSource.Monitor -> "monitor-${source.output.value}"
    is CaptureSource.Window -> "window-${source.window.value}"
}

private fun sourceTitle(snapshot: CaptureSourceSnapshot): String = snapshot.title.ifBlank {
    when (val source = snapshot.source) {
        is CaptureSource.Monitor -> "显示器 ${source.output.value}"
        is CaptureSource.Window -> snapshot.appId?.takeIf { it.isNotBlank() } ?: "窗口 ${source.window.value}"
        null -> "屏幕内容"
    }
}

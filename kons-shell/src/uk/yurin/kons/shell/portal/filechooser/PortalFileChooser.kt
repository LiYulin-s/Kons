package uk.yurin.kons.shell.portal.filechooser

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.portal.filechooser.FileChooserMode
import uk.yurin.kons.portal.filechooser.FileChooserModel
import uk.yurin.kons.portal.filechooser.FileChooserSelection
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.filechooser.fileChooserFilters
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface
import uk.yurin.kons.shell.portal.dialog.PortalIcon

@Composable
internal fun PortalFileChooser(
    prompt: PortalPrompt.FileChooser,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: (FileChooserSelection) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val model = remember(prompt.identity.handle, prompt.parameters) { FileChooserModel(scope, prompt.parameters) }
    DisposableEffect(model) { onDispose { model.close() } }
    PortalFileChooserPage(prompt, model, state, outputBounds, appName, appIcon, iconLoader, onCancel, onConfirm, modifier)
}

/** Separate presentation entry point lets scene tests drive the real controller with deterministic IO gates. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalFileChooserPage(
    prompt: PortalPrompt.FileChooser,
    model: FileChooserModel,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: (FileChooserSelection) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot by model.snapshot.collectAsState()
    val parameters = prompt.parameters
    val cancelFocus = remember { FocusRequester() }
    val refuseFocus = remember { FocusRequester() }
    val listFocus = remember { FocusRequester() }
    val pathFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val listState = rememberLazyListState()
    var pathText by remember(snapshot.directory) { mutableStateOf(snapshot.directory?.toString().orEmpty()) }
    var filterMenu by remember { mutableStateOf(false) }
    var highlighted by remember(snapshot.directory) { mutableStateOf<Path?>(null) }
    val highlightedIndex = remember(snapshot.entries, highlighted) { snapshot.entries.indexOfFirst { it.path == highlighted } }
    val overwrite = snapshot.overwriteConflicts.isNotEmpty()
    val requestType = when (parameters.mode) {
        FileChooserMode.OpenFile -> if (parameters.directory) "选择文件夹" else "打开文件"
        FileChooserMode.SaveFile -> "保存文件"
        FileChooserMode.SaveFiles -> "保存多个文件"
    }
    val acceptLabel = parameters.acceptLabel ?: when (parameters.mode) {
        FileChooserMode.OpenFile -> if (parameters.directory) "选择文件夹" else "打开"
        FileChooserMode.SaveFile, FileChooserMode.SaveFiles -> "保存"
    }
    LaunchedEffect(highlightedIndex) {
        if (highlightedIndex >= 0) listState.animateScrollToItem(highlightedIndex)
    }
    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = prompt.modal,
        outputBounds = outputBounds,
        paneTitle = "$appName · $requestType",
        focusRequester = if (overwrite) refuseFocus else cancelFocus,
        onCancel = onCancel,
        onTab = { backwards ->
            if (!focusManager.moveFocus(if (backwards) FocusDirection.Previous else FocusDirection.Next)) {
                val target = when {
                    backwards && (overwrite && !snapshot.validating || !overwrite && snapshot.canConfirm) -> confirmFocus
                    overwrite -> refuseFocus
                    backwards -> cancelFocus
                    else -> pathFocus
                }
                target.requestFocus()
            }
        },
        header = {
            Column {
                PortalApplicationHeader(appName, appIcon, iconLoader, requestType)
                snapshot.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp).testTag("portal-file-error"))
                }
            }
        },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (overwrite) {
                    OutlinedButton(
                        onClick = model::rejectOverwrite,
                        modifier = Modifier.focusRequester(refuseFocus).testTag("portal-file-overwrite-refuse"),
                    ) { Text("返回选择") }
                    Button(
                        onClick = { model.confirmOverwrite(onConfirm) },
                        enabled = !snapshot.validating,
                        modifier = Modifier.focusRequester(confirmFocus).testTag("portal-file-overwrite-confirm"),
                    ) { Text("替换全部") }
                } else {
                    OutlinedButton(onClick = onCancel, modifier = Modifier.focusRequester(cancelFocus).testTag("portal-file-cancel")) { Text("取消") }
                    Button(
                        onClick = { model.confirm(onConfirm) },
                        enabled = snapshot.canConfirm,
                        modifier = Modifier.focusRequester(confirmFocus).testTag("portal-file-confirm"),
                    ) { Text(if (snapshot.validating) "正在检查…" else acceptLabel) }
                }
            }
        },
        preferredHeight = 720.dp,
        modifier = modifier,
    ) {
        if (parameters.title.isNotEmpty()) Text(parameters.title, style = MaterialTheme.typography.titleLarge)
        if (overwrite) {
            Text("这些文件已存在。是否全部替换？", style = MaterialTheme.typography.titleMedium)
            Text("选择器不会创建或更改文件；应用将在获得授权后保存。")
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 240.dp).testTag("portal-file-overwrite-list")) {
                itemsIndexed(snapshot.overwriteConflicts, key = { _, path -> path }) { _, path ->
                    Text(path.toString(), modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                }
            }
        } else {
            TextField(
                value = pathText,
                onValueChange = { pathText = it },
                label = { Text("路径") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { model.navigateText(pathText) }),
                modifier = Modifier.fillMaxWidth().focusRequester(pathFocus).testTag("portal-file-path").onPreviewKeyEvent { event ->
                    if (event.key == Key.Enter) {
                        if (event.type == KeyEventType.KeyDown) model.navigateText(pathText)
                        true
                    } else false
                },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = model::parent, enabled = snapshot.directory?.parent != null, modifier = Modifier.testTag("portal-file-parent")) { Text("上一级") }
                OutlinedButton(onClick = model::home, modifier = Modifier.testTag("portal-file-home")) { Text("主目录") }
                OutlinedButton(onClick = { model.navigateText(pathText) }, modifier = Modifier.testTag("portal-file-go")) { Text("前往") }
                if (parameters.mode == FileChooserMode.OpenFile && parameters.directory) {
                    OutlinedButton(
                        onClick = model::selectCurrentDirectory,
                        enabled = snapshot.directory != null && !snapshot.loading,
                        modifier = Modifier.testTag("portal-file-current-directory"),
                    ) { Text(if (snapshot.directory in snapshot.selectedPaths) "取消选择当前文件夹" else "选择当前文件夹") }
                }
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(snapshot.showHidden, role = Role.Checkbox, onValueChange = model::showHidden)
                    .testTag("portal-file-hidden"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(snapshot.showHidden, onCheckedChange = null)
                Text("显示隐藏文件")
            }
            if (snapshot.loading) Text("正在读取目录…", modifier = Modifier.testTag("portal-file-loading"))
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 260.dp)
                    .testTag("portal-file-list")
                    .focusRequester(listFocus)
                    .onKeyEvent { event ->
                        when (event.key) {
                            Key.DirectionDown, Key.DirectionUp -> {
                                if (event.type == KeyEventType.KeyDown && snapshot.entries.isNotEmpty()) {
                                    val next = if (event.key == Key.DirectionDown) (highlightedIndex + 1).coerceAtMost(snapshot.entries.lastIndex)
                                        else if (highlightedIndex < 0) snapshot.entries.lastIndex else (highlightedIndex - 1).coerceAtLeast(0)
                                    highlighted = snapshot.entries[next].path
                                    listFocus.requestFocus()
                                }
                                true
                            }
                            Key.Enter -> {
                                if (event.type == KeyEventType.KeyDown && highlightedIndex >= 0) model.select(snapshot.entries[highlightedIndex].path)
                                true
                            }
                            Key.DirectionRight -> {
                                if (event.type == KeyEventType.KeyDown && highlightedIndex >= 0 && snapshot.entries[highlightedIndex].directory) {
                                    model.navigate(snapshot.entries[highlightedIndex].path)
                                }
                                true
                            }
                            else -> false
                        }
                    }.focusable(),
            ) {
                itemsIndexed(snapshot.entries, key = { _, entry -> entry.path }) { index, entry ->
                    val selected = entry.path in snapshot.selectedPaths
                    val selectable = !snapshot.loading && (entry.directory || parameters.mode != FileChooserMode.SaveFiles && !parameters.directory)
                    Surface(color = if (selected || entry.path == highlighted) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(
                            Modifier.fillMaxWidth()
                                .selectable(selected, enabled = selectable, role = if (parameters.multiple) Role.Checkbox else Role.RadioButton,
                                    onClick = { highlighted = entry.path; listFocus.requestFocus(); model.select(entry.path) })
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                                .testTag("portal-file-row-$index")
                                .semantics { contentDescription = entry.path.toString() },
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PortalIcon(if (entry.directory) "folder" else "text-x-generic", iconLoader, if (entry.directory) "目录" else entry.name)
                            Text(entry.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (selected) Text("已选", style = MaterialTheme.typography.labelMedium)
                            if (entry.directory) {
                                TextButton(onClick = { model.navigate(entry.path) }, enabled = !snapshot.loading,
                                    modifier = Modifier.testTag("portal-file-open-directory-$index")) { Text("进入") }
                            }
                        }
                    }
                }
            }
            if (!snapshot.loading && snapshot.directory != null && snapshot.entries.isEmpty()) Text("此文件夹中没有符合条件的项目")
            if (parameters.mode == FileChooserMode.SaveFile) {
                TextField(
                    value = snapshot.fileName,
                    onValueChange = model::setFileName,
                    label = { Text("文件名") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { model.confirm(onConfirm) }),
                    modifier = Modifier.fillMaxWidth().testTag("portal-file-name"),
                )
            } else if (parameters.mode == FileChooserMode.SaveFiles) {
                Text("将按此顺序保存：", style = MaterialTheme.typography.labelLarge)
                parameters.files.forEach { Text(it.toString()) }
            }
            val availableFilters = remember(parameters) { fileChooserFilters(parameters) }
            if (availableFilters.isNotEmpty()) {
                Column {
                    OutlinedButton(onClick = { filterMenu = !filterMenu }, modifier = Modifier.testTag("portal-file-filter")) {
                        Text(snapshot.filter?.name ?: "所有文件")
                    }
                    if (filterMenu) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(snapshot.filter == null, role = Role.RadioButton,
                                onClick = { model.selectFilter(null); filterMenu = false }).testTag("portal-file-filter-all"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(snapshot.filter == null, onClick = null)
                            Text("所有文件")
                        }
                        availableFilters.forEachIndexed { index, filter ->
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(snapshot.filter == filter, role = Role.RadioButton,
                                    onClick = { model.selectFilter(filter); filterMenu = false }).testTag("portal-file-filter-$index"),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(snapshot.filter == filter, onClick = null)
                                Text(filter.name)
                            }
                        }
                    }
                }
            }
            for (choice in parameters.choices) {
                if (choice.options.isEmpty()) {
                    val checked = snapshot.choices[choice.id] == "true"
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox,
                            onValueChange = { model.setChoice(choice.id, it.toString()) }).testTag("portal-file-choice-${choice.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, onCheckedChange = null)
                        Text(choice.label)
                    }
                } else {
                    Text(choice.label, style = MaterialTheme.typography.labelLarge)
                    for (option in choice.options) {
                        val selected = snapshot.choices[choice.id] == option.id
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton,
                                onClick = { model.setChoice(choice.id, option.id) }).testTag("portal-file-choice-${choice.id}-${option.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected, onClick = null)
                            Text(option.label)
                        }
                    }
                }
            }
            if (parameters.mode == FileChooserMode.OpenFile) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(snapshot.writable, role = Role.Checkbox, onValueChange = model::setWritable)
                        .testTag("portal-file-writable"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(snapshot.writable, onCheckedChange = null)
                    Text("允许写入")
                }
            }
        }
    }
}

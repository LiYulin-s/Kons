// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.inputmethod

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.yurin.kons.inputmethod.fcitx.FcitxConfigOperation
import uk.yurin.kons.inputmethod.fcitx.FcitxConfigValue
import uk.yurin.kons.inputmethod.fcitx.InputAddonInfo
import uk.yurin.kons.inputmethod.fcitx.InputConfigAddress
import uk.yurin.kons.inputmethod.fcitx.InputConfigScope
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodInfo
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_arrow_back
import uk.yurin.kons.resources.ic_arrow_downward
import uk.yurin.kons.resources.ic_arrow_upward
import uk.yurin.kons.resources.ic_check
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_tune
import uk.yurin.kons.shell.settings.SettingsCardGroup
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable

/**
 * Settings → Input methods & keyboard. Reads the required session locals only
 * inside this route, so generic SettingsPanel fixtures need no provider.
 */
@Composable
internal fun InputMethodSettings(modifier: Modifier = Modifier) {
    val host = LocalShellInputMethod.current
    val preferences = LocalInputMethodPreferences.current
    val uiState by host.uiState.collectAsState()
    val methods by host.methods.collectAsState()
    val scope = rememberCoroutineScope()

    var addons by remember { mutableStateOf<List<InputAddonInfo>?>(null) }
    var inventoryError by remember { mutableStateOf<String?>(null) }
    var configTarget by remember { mutableStateOf<InputConfigAddress?>(null) }

    LaunchedEffect(host) {
        val refresh = host.service.refreshMethods()
        if (refresh is InputMethodResult.Failure) {
            inventoryError = refresh.error.message
        }
        when (val reply = host.service.execute(InputMethodCommand.Global(FcitxConfigOperation.ListAddons))) {
            is InputMethodResult.Success -> {
                val items = (reply.value as? FcitxConfigValue.Addons)?.items
                if (items == null) {
                    inventoryError = "The engine returned an unexpected addon inventory"
                } else {
                    addons = items
                    if (refresh !is InputMethodResult.Failure) inventoryError = null
                }
            }
            is InputMethodResult.Failure -> inventoryError = reply.error.message
        }
    }

    val target = configTarget
    if (target != null) {
        key(target) {
            InputMethodConfigScreen(
                host = host,
                methods = methods.available,
                addons = addons,
                address = target,
                modifier = modifier,
                onBack = { configTarget = null },
                onOpenExternal = { configTarget = it },
            )
        }
        return
    }

    val scrollState = rememberScrollState()
    Column(
        modifier
            .fillMaxSize()
            .testTag("input-method-settings")
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        val showStatusCard = uiState.availability != InputMethodAvailability.Ready ||
            inventoryError != null ||
            host.interactionError != null
        if (showStatusCard) {
            SectionTitle("Input method status")
            SettingsCardGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (uiState.availability) {
                        InputMethodAvailability.Ready -> Unit
                        InputMethodAvailability.Starting -> Text(
                            "The input method engine is starting",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        InputMethodAvailability.Unavailable -> ConfigErrorText(
                            uiState.error?.message ?: "The input method engine is unavailable",
                        )
                        InputMethodAvailability.Closed -> Text(
                            "The input method engine is closed",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    inventoryError?.let { ConfigErrorText(it) }
                    host.interactionError?.let { ConfigErrorText(it) }
                }
            }
        }

        SectionTitle("Enabled engines")
        SettingsCardGroup {
            Column(Modifier.padding(vertical = 6.dp)) {
                val enabled = methods.enabled
                enabled.forEachIndexed { index, id ->
                    val info = methods.available.firstOrNull { it.id == id }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .testTag("ime-engine-$id")
                            .selectable(
                                selected = id == methods.current,
                                role = Role.RadioButton,
                                onClick = {
                                    scope.launch {
                                        val reply = host.service.setCurrent(id)
                                        if (reply is InputMethodResult.Failure) inventoryError = reply.error.message
                                    }
                                },
                            )
                            .padding(start = 16.dp, end = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = id == methods.current, onClick = null)
                        Column(Modifier.weight(1f)) {
                            Text(
                                info?.displayName() ?: id,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (info?.configurable == true) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_tune,
                                label = "Configure ${info.displayName()}",
                                onClick = {
                                    configTarget = InputConfigAddress(InputConfigScope.InputMethod, name = id)
                                },
                                iconSize = 20.dp,
                                modifier = Modifier.testTag("ime-config-engine-$id"),
                            )
                        }
                        TooltipIconButton(
                            icon = Res.drawable.ic_arrow_upward,
                            label = "Move ${info?.displayName() ?: id} earlier",
                            onClick = {
                                val next = validatedEnabledMethods(enabled.moved(index, -1))
                                if (next == null) inventoryError = "At least one engine must stay enabled"
                                else scope.launch {
                                    val reply = host.service.setEnabled(next)
                                    if (reply is InputMethodResult.Failure) inventoryError = reply.error.message
                                }
                            },
                            enabled = index > 0,
                            iconSize = 20.dp,
                            modifier = Modifier.testTag("ime-engine-up-$id"),
                        )
                        TooltipIconButton(
                            icon = Res.drawable.ic_arrow_downward,
                            label = "Move ${info?.displayName() ?: id} later",
                            onClick = {
                                val next = validatedEnabledMethods(enabled.moved(index, 1))
                                if (next == null) inventoryError = "At least one engine must stay enabled"
                                else scope.launch {
                                    val reply = host.service.setEnabled(next)
                                    if (reply is InputMethodResult.Failure) inventoryError = reply.error.message
                                }
                            },
                            enabled = index < enabled.lastIndex,
                            iconSize = 20.dp,
                            modifier = Modifier.testTag("ime-engine-down-$id"),
                        )
                        TooltipIconButton(
                            icon = Res.drawable.ic_close,
                            label = "Disable ${info?.displayName() ?: id}",
                            onClick = {
                                val next = validatedEnabledMethods(enabled - id)
                                if (next == null) {
                                    inventoryError = "At least one engine must stay enabled"
                                } else {
                                    scope.launch {
                                        val reply = host.service.setEnabled(next)
                                        if (reply is InputMethodResult.Failure) inventoryError = reply.error.message
                                    }
                                }
                            },
                            enabled = enabled.size > 1,
                            iconSize = 20.dp,
                            modifier = Modifier.testTag("ime-engine-remove-$id"),
                        )
                    }
                }
                val disabled = methods.available.filter { it.id !in methods.enabled }
                if (disabled.isNotEmpty()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                    Text(
                        "Available engines",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    disabled.forEach { info ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .padding(start = 16.dp, end = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    info.displayName(),
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(info.id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (info.configurable) {
                                TooltipIconButton(
                                    icon = Res.drawable.ic_tune,
                                    label = "Configure ${info.displayName()}",
                                    onClick = {
                                        configTarget = InputConfigAddress(InputConfigScope.InputMethod, name = info.id)
                                    },
                                    iconSize = 20.dp,
                                    modifier = Modifier.testTag("ime-config-engine-${info.id}"),
                                )
                            }
                            TooltipIconButton(
                                icon = Res.drawable.ic_add,
                                label = "Enable ${info.displayName()}",
                                onClick = {
                                    scope.launch {
                                        val reply = host.service.setEnabled(methods.enabled + info.id)
                                        if (reply is InputMethodResult.Failure) inventoryError = reply.error.message
                                    }
                                },
                                iconSize = 20.dp,
                                modifier = Modifier.testTag("ime-engine-add-${info.id}"),
                            )
                        }
                    }
                }
            }
        }

        SectionTitle("On-screen keyboard")
        SettingsCardGroup {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (preferences.loading) {
                    Text(
                        "Loading keyboard preferences…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                preferences.error?.let { ConfigErrorText(it) }
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OskMode.entries.forEach { mode ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .testTag("ime-mode-${mode.name}")
                                .selectable(
                                    selected = preferences.value.oskMode == mode,
                                    role = Role.RadioButton,
                                    enabled = !preferences.saving,
                                    onClick = { scope.launch { preferences.setMode(mode) } },
                                )
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = preferences.value.oskMode == mode, onClick = null, enabled = !preferences.saving)
                            Text(mode.label(), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }

        SectionTitle("Engine & addon configuration")
        SettingsCardGroup {
            Column(Modifier.padding(vertical = 6.dp)) {
                ConfigNavRow(
                    title = "Global configuration",
                    subtitle = "Applies to every input method",
                    modifier = Modifier.testTag("ime-config-global"),
                ) {
                    configTarget = InputConfigAddress(InputConfigScope.Global)
                }
                val addonList = addons.orEmpty()
                val configurableAddons = addonList.filter { it.configurable && it.available }
                val systemAddons = addonList.filter { !it.configurable || !it.available }
                var showSystemAddons by remember { mutableStateOf(false) }
                if (configurableAddons.isNotEmpty()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                    configurableAddons.forEach { addon ->
                        ConfigNavRow(
                            title = addon.name.ifBlank { addon.id },
                            subtitle = addon.category.ifBlank { "addon" },
                            enabled = true,
                            modifier = Modifier.testTag("ime-config-addon-${addon.id}"),
                        ) {
                            configTarget = InputConfigAddress(InputConfigScope.Addon, name = addon.id)
                        }
                    }
                }
                if (systemAddons.isNotEmpty()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                    ConfigNavRow(
                        title = if (showSystemAddons) {
                            "Hide ${systemAddons.size} system addons"
                        } else {
                            "Show ${systemAddons.size} system addons"
                        },
                        subtitle = "Unconfigurable or inactive Fcitx5 modules",
                        enabled = true,
                        modifier = Modifier.testTag("ime-toggle-system-addons"),
                    ) {
                        showSystemAddons = !showSystemAddons
                    }
                    if (showSystemAddons) {
                        systemAddons.forEach { addon ->
                            ConfigNavRow(
                                title = addon.name.ifBlank { addon.id },
                                subtitle = buildList {
                                    add("addon")
                                    if (addon.category.isNotBlank()) add(addon.category)
                                    if (!addon.configurable) add("not configurable")
                                    if (!addon.available) add("not loaded")
                                }.joinToString(" · "),
                                enabled = false,
                                modifier = Modifier.testTag("ime-config-addon-${addon.id}"),
                            ) {}
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfigNavRow(title: String, subtitle: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (enabled) {
            ShellIcon(Res.drawable.ic_chevron_right, null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun InputMethodInfo.displayName(): String = name.ifBlank { nativeName.ifBlank { id } }

private fun OskMode.label(): String = when (this) {
    OskMode.AutoTouch -> "Show automatically for touch input"
    OskMode.Always -> "Always show for editable targets"
    OskMode.Manual -> "Only show when requested"
}

@Composable
private fun ConfigErrorText(message: String) {
    Text(
        message,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
}

/**
 * One native cfg form. The target is verified against the real inventory
 * before editing; only the cfg subtree is sent on Apply, and a failure keeps
 * the user's draft instead of rebasing on the engine's values.
 */
@Composable
private fun InputMethodConfigScreen(
    host: ShellInputMethodHost,
    methods: List<InputMethodInfo>,
    addons: List<InputAddonInfo>?,
    address: InputConfigAddress,
    modifier: Modifier,
    onBack: () -> Unit,
    onOpenExternal: (InputConfigAddress) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val screenFocusRequester = remember { FocusRequester() }
    LaunchedEffect(address) {
        withFrameNanos { }
        runCatching { screenFocusRequester.requestFocus() }
    }
    var phase by remember { mutableStateOf<FormPhase>(FormPhase.Loading) }
    var draftPair by remember { mutableStateOf<Pair<FcitxConfigValue.Configuration, Int>?>(null) }
    var applyError by remember { mutableStateOf<String?>(null) }
    var applyBusy by remember { mutableStateOf(false) }

    val targetName: String? = when (address.scope) {
        InputConfigScope.Global -> "Global configuration"
        InputConfigScope.InputMethod ->
            methods.firstOrNull { it.id == address.name }?.displayName()
        InputConfigScope.Addon ->
            addons?.firstOrNull { it.id == address.name }?.name?.ifBlank { address.name }
        InputConfigScope.Subconfig ->
            "${address.name} · ${address.path}"
    }
    val targetAllowed = when (address.scope) {
        InputConfigScope.Global -> true
        InputConfigScope.InputMethod -> methods.any { it.id == address.name && it.configurable }
        InputConfigScope.Addon, InputConfigScope.Subconfig ->
            addons?.any { it.id == address.name && it.available && it.configurable } == true
    }

    LaunchedEffect(address, targetAllowed) {
        if (!targetAllowed) {
            phase = FormPhase.Unavailable("This configuration target does not exist or is not configurable")
            return@LaunchedEffect
        }
        phase = FormPhase.Loading
        val reply = host.service.execute(
            InputMethodCommand.Global(
                FcitxConfigOperation.GetConfig(address.scope, address.name, address.path),
            ),
        )
        phase = when (reply) {
            is InputMethodResult.Failure -> FormPhase.Unavailable(reply.error.message)
            is InputMethodResult.Success -> {
                val cfg = reply.value as? FcitxConfigValue.Configuration
                if (cfg == null) {
                    FormPhase.Unavailable("The engine returned an unexpected configuration reply")
                } else {
                    draftPair = cfg to (draftPair?.second?.plus(1) ?: 0)
                    applyError = null
                    FormPhase.Ready
                }
            }
        }
    }

    val configScroll = rememberScrollState()
    Column(
        modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onBack()
                    true
                } else {
                    false
                }
            }
            .focusRequester(screenFocusRequester)
            .focusable()
            .testTag("ime-config-screen")
            .keyboardScrollable(configScroll, scope)
            .verticalScroll(configScroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TooltipIconButton(
                icon = Res.drawable.ic_arrow_back,
                label = "Back to input methods",
                onClick = onBack,
                modifier = Modifier.testTag("ime-config-back"),
            )
            Text(
                targetName ?: "Configuration",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        when (val current = phase) {
            FormPhase.Loading -> Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("Loading native configuration…", style = MaterialTheme.typography.bodySmall)
            }
            is FormPhase.Unavailable -> ConfigErrorText(current.message)
            FormPhase.Ready -> {
                val pair = draftPair ?: return@Column
                key(pair.second) {
                    InputMethodConfigForm(
                        host = host,
                        address = address,
                        configuration = pair.first,
                        allowed = targetAllowed,
                        applyError = applyError,
                        onApplyError = { applyError = it },
                        busy = applyBusy,
                        onBusy = { applyBusy = it },
                        onSaved = { canonical -> draftPair = canonical to pair.second + 1 },
                        onOpenExternal = onOpenExternal,
                    )
                }
            }
        }
    }
}

private sealed interface FormPhase {
    data object Loading : FormPhase
    data class Unavailable(val message: String) : FormPhase
    data object Ready : FormPhase
}

@Composable
private fun InputMethodConfigForm(
    host: ShellInputMethodHost,
    address: InputConfigAddress,
    configuration: FcitxConfigValue.Configuration,
    allowed: Boolean,
    applyError: String?,
    onApplyError: (String?) -> Unit,
    busy: Boolean,
    onBusy: (Boolean) -> Unit,
    onSaved: (FcitxConfigValue.Configuration) -> Unit,
    onOpenExternal: (InputConfigAddress) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var draft by remember(configuration) {
        mutableStateOf(InputMethodConfigDraft.of(configuration.cfg, configuration.desc))
    }
    draft.onFailure { error ->
        ConfigErrorText("Cannot render this configuration: ${error.message ?: "invalid descriptor"}")
        return
    }
    val form = draft.getOrThrow()
    val invalid = form.firstInvalid()

    SettingsCardGroup {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp))
                Text("Saving native configuration…")
            } else form.fields.forEach { field ->
                Box(Modifier.fillMaxWidth().testTag("ime-config-field-${field.name}")) {
                    ConfigFieldEditor(field, onOpenExternal)
                }
            }
        }
    }

    invalid?.validate()?.let { ConfigErrorText(it) }
    applyError?.let { ConfigErrorText(it) }

    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FilledTonalButton(
            onClick = {
                if (busy || !allowed) return@FilledTonalButton
                val failure = form.firstInvalid()?.validate()
                if (failure != null) {
                    onApplyError(failure)
                    return@FilledTonalButton
                }
                val submitted = form.apply()
                onBusy(true)
                scope.launch {
                    val reply = host.service.execute(
                        InputMethodCommand.Global(
                            FcitxConfigOperation.SetConfig(
                                address.scope, address.name, address.path, submitted,
                            ),
                        ),
                    )
                    onBusy(false)
                    when (reply) {
                        is InputMethodResult.Failure -> {
                            draft = InputMethodConfigDraft.of(submitted, configuration.desc)
                            onApplyError(reply.error.message)
                        }
                        is InputMethodResult.Success -> {
                            val canonical = reply.value as? FcitxConfigValue.Configuration
                            if (canonical == null) {
                                draft = InputMethodConfigDraft.of(submitted, configuration.desc)
                                onApplyError("The engine acknowledged the save without a canonical configuration")
                            } else {
                                onApplyError(null)
                                onSaved(canonical)
                            }
                        }
                    }
                }
            },
            enabled = allowed && !busy && invalid == null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("ime-config-apply"),
        ) {
            Text(if (busy) "Saving…" else "Apply")
        }
    }
}

@Composable
private fun ConfigFieldEditor(
    field: ConfigFieldDraft,
    onOpenExternal: ((InputConfigAddress) -> Unit)?,
) {
    when (field) {
        is BoolDraft -> SettingSwitch(field.title, field.value) { field.value = it }
        is IntDraft -> {
            Column {
                OutlinedTextField(
                    value = field.text,
                    onValueChange = { field.text = it },
                    label = { Text(field.title) },
                    supportingText = {
                        val bound = listOfNotNull(
                            field.descriptor.intMin?.let { "min $it" },
                            field.descriptor.intMax?.let { "max $it" },
                        ).joinToString(" · ")
                        Text(listOfNotNull(field.tooltip, bound.ifEmpty { null }).joinToString(" · "))
                    },
                    isError = field.validate() != null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        is StringDraft -> OutlinedTextField(
            value = field.text,
            onValueChange = { field.text = it },
            label = { Text(field.title) },
            supportingText = { field.tooltip?.let { tip -> Text(tip) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        is KeyDraft -> OutlinedTextField(
            value = field.text,
            onValueChange = { field.text = it },
            label = { Text(field.title) },
            supportingText = {
                Text(
                    listOfNotNull(
                        field.tooltip,
                        "Format: Modifier+Key, e.g. Control+space",
                    ).joinToString(" · "),
                )
            },
            isError = field.validate() != null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        is EnumDraft -> EnumFieldEditor(field)
        is CustomDraft -> {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(field.title, style = MaterialTheme.typography.titleSmall)
                field.tooltip?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        field.fields.forEach { ConfigFieldEditor(it, onOpenExternal) }
                    }
                }
            }
        }
        is ExternalDraft -> {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(field.title, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Managed by the input engine",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val target = field.uri?.let { externalConfigTarget(it) }
                if (target != null && onOpenExternal != null) {
                    FilledTonalButton(onClick = { onOpenExternal(target) }) { Text("Configure") }
                }
            }
        }
        is ListDraft -> ListFieldEditor(field)
        is EnumListDraft -> EnumListFieldEditor(field)
        is RawDraft -> {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(field.title, style = MaterialTheme.typography.titleSmall)
                RawTreeEditor(field.tree)
            }
        }
    }
}

@Composable
private fun EnumFieldEditor(field: EnumDraft) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(field.title, style = MaterialTheme.typography.bodyMedium)
        field.tooltip?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
                Text(field.currentLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                field.descriptor.entries.forEach { entry ->
                    DropdownMenuItem(
                        text = { Text(field.label(entry)) },
                        onClick = {
                            field.value = entry
                            open = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ListFieldEditor(field: ListDraft) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(field.title, style = MaterialTheme.typography.titleSmall)
        field.tooltip?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        field.elements.forEachIndexed { index, element ->
            key(index) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        ListElementEditor(element)
                    }
                    TooltipIconButton(
                        icon = Res.drawable.ic_arrow_upward,
                        label = "Move item ${index + 1} earlier",
                        onClick = { field.move(index, -1) },
                        enabled = index > 0,
                        iconSize = 18.dp,
                    )
                    TooltipIconButton(
                        icon = Res.drawable.ic_arrow_downward,
                        label = "Move item ${index + 1} later",
                        onClick = { field.move(index, 1) },
                        enabled = index < field.elements.lastIndex,
                        iconSize = 18.dp,
                    )
                    TooltipIconButton(
                        icon = Res.drawable.ic_close,
                        label = "Remove item ${index + 1}",
                        onClick = { field.remove(index) },
                        iconSize = 18.dp,
                    )
                }
            }
        }
        FilledTonalButton(onClick = { field.add() }) {
            Text("Add item")
        }
    }
}

@Composable
private fun ListElementEditor(element: ListElementDraft) {
    when (element) {
        is ListElementDraft.TextElement -> OutlinedTextField(
            value = element.text,
            onValueChange = { element.text = it },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        is ListElementDraft.BoolElement -> Switch(
            checked = element.value,
            onCheckedChange = { element.value = it },
        )
        is ListElementDraft.IntElement -> OutlinedTextField(
            value = element.text,
            onValueChange = { element.text = it },
            isError = element.validate() != null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        is ListElementDraft.KeyElement -> OutlinedTextField(
            value = element.text,
            onValueChange = { element.text = it },
            isError = element.validate() != null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        is ListElementDraft.CustomElement -> Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                element.fields.forEach { ConfigFieldEditor(it, null) }
            }
        }
        is ListElementDraft.RawElement -> RawTreeEditor(element.tree)
        is ListElementDraft.NestedListElement -> ConfigFieldEditor(element.field, onOpenExternal = null)
    }
}

@Composable
private fun EnumListFieldEditor(field: EnumListDraft) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(field.title, style = MaterialTheme.typography.titleSmall)
        field.tooltip?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        field.elements.forEachIndexed { index, entry ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    field.label(entry.value),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_arrow_upward,
                    label = "Move ${field.label(entry.value)} earlier",
                    onClick = { field.move(index, -1) },
                    enabled = index > 0,
                    iconSize = 18.dp,
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_arrow_downward,
                    label = "Move ${field.label(entry.value)} later",
                    onClick = { field.move(index, 1) },
                    enabled = index < field.elements.lastIndex,
                    iconSize = 18.dp,
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_close,
                    label = "Remove ${field.label(entry.value)}",
                    onClick = { field.remove(index) },
                    iconSize = 18.dp,
                )
            }
        }
        val remaining = field.descriptor.entries.filter { value -> field.elements.none { it.value == value } }
        if (remaining.isNotEmpty()) {
            var open by remember { mutableStateOf(false) }
            Box {
                FilledTonalButton(onClick = { open = true }) {
                    Text("Add value")
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    remaining.forEach { entry ->
                        DropdownMenuItem(
                            text = { Text(field.label(entry)) },
                            onClick = {
                                field.add(entry)
                                open = false
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Native fallback retains comments and supports editing the complete value tree. */
@Composable
private fun RawTreeEditor(tree: RawTreeDraft, nested: Boolean = false) {
    Column(
        Modifier.padding(start = if (nested) 10.dp else 0.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (nested) OutlinedTextField(
            value = tree.name,
            onValueChange = { tree.name = it },
            label = { Text("Native field name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = tree.value,
            onValueChange = { tree.value = it },
            label = { Text(tree.name.ifBlank { "Value" }) },
            modifier = Modifier.fillMaxWidth(),
        )
        tree.children.forEach { child ->
            key(child) {
                Row(verticalAlignment = Alignment.Top) {
                    Box(Modifier.weight(1f)) { RawTreeEditor(child, nested = true) }
                    TooltipIconButton(
                        icon = Res.drawable.ic_close,
                        label = "Remove native field",
                        onClick = { tree.children.remove(child) },
                    )
                }
            }
        }
        FilledTonalButton(onClick = { tree.addChild() }) { Text("Add native child") }
    }
}

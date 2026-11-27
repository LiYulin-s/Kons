package uk.yurin.kons.shell.plugins

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import kotlinx.coroutines.launch
import uk.yurin.kons.plugin.JarSignatureVerifier
import uk.yurin.kons.plugin.PluginHost
import uk.yurin.kons.plugin.PluginLoadState
import uk.yurin.kons.plugin.PluginRecord
import uk.yurin.kons.plugin.SignatureStatus
import uk.yurin.kons.plugin.TrustDecision
import uk.yurin.kons.plugin.TrustSource
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_check
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.resources.ic_lock
import uk.yurin.kons.resources.ic_refresh
import uk.yurin.kons.shell.settings.SettingsCardGroup
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable

@Composable
internal fun SettingsPluginsScreen(
    plugins: PluginHost,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val trustConfig = plugins.trustConfig
    var expandedPath by remember { mutableStateOf<String?>(null) }
    var certPathInput by remember { mutableStateOf("") }

    Column(
        modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SettingsCardGroup {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Plugin directory", style = MaterialTheme.typography.titleSmall)
                        Text(
                            plugins.userPluginsDir.toString(),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = { scope.launch { plugins.rescan() } },
                        enabled = !plugins.scanning,
                        modifier = Modifier.testTag("plugins-rescan-button"),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ShellIcon(Res.drawable.ic_refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Text(if (plugins.scanning) "Scanning..." else "Rescan")
                        }
                    }
                }
                if (plugins.searchDirs.size > 1) {
                    Text(
                        "Also scanning: ${plugins.searchDirs.drop(1).joinToString(", ")}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                plugins.message?.let { statusMessage ->
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }

        SectionTitle("Trust & Signature Policy")
        SettingsCardGroup {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SettingSwitch(
                    label = "Allow unsigned plugins (pin by SHA-256)",
                    checked = trustConfig.allowUnsignedByHash,
                    onChange = { allowed -> scope.launch { plugins.setAllowUnsignedByHash(allowed) } },
                )
                Text(
                    if (trustConfig.allowUnsignedByHash) {
                        "Unsigned JARs can be individually trusted by their SHA-256 digest. Any file modification immediately revokes trust."
                    } else {
                        "Strict mode active: only JARs with a valid X.509 signature from a trusted signer can load."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                Text("Trusted signers", style = MaterialTheme.typography.titleSmall)
                if (trustConfig.trustedSigners.isEmpty() && plugins.directoryTrustedSigners.isEmpty()) {
                    Text(
                        "No trusted certificates yet. Trust a signer on a discovered signed JAR or import a PEM/DER certificate below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    trustConfig.trustedSigners.forEach { signer ->
                        key("user-${signer.sha256Fingerprint}") {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ShellIcon(
                                    Res.drawable.ic_check,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        signer.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        JarSignatureVerifier.formatFingerprint(signer.sha256Fingerprint).take(35) + "...",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TooltipIconButton(
                                    icon = Res.drawable.ic_close,
                                    label = "Revoke ${signer.label}",
                                    onClick = { scope.launch { plugins.revokeSigner(signer.sha256Fingerprint) } },
                                    iconSize = 16.dp,
                                )
                            }
                        }
                    }
                    plugins.directoryTrustedSigners.values.forEach { signer ->
                        if (trustConfig.trustedSigners.none { it.sha256Fingerprint == signer.sha256Fingerprint }) {
                            key("dir-${signer.sha256Fingerprint}") {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ShellIcon(
                                        Res.drawable.ic_lock,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.secondary,
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "${signer.displayName} (cert dir)",
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            signer.shortFingerprint + "...",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = certPathInput,
                        onValueChange = { certPathInput = it },
                        singleLine = true,
                        label = { Text("Import PEM/DER cert path") },
                        modifier = Modifier.weight(1f).testTag("plugins-cert-path-input"),
                    )
                    FilledTonalButton(
                        onClick = {
                            val trimmed = certPathInput.trim()
                            if (trimmed.isNotEmpty()) {
                                scope.launch {
                                    val result = plugins.importTrustedCertificate(Path.of(trimmed))
                                    if (result.isSuccess) certPathInput = ""
                                }
                            }
                        },
                        enabled = certPathInput.isNotBlank(),
                        modifier = Modifier.testTag("plugins-import-cert-button"),
                    ) {
                        Text("Import")
                    }
                }

                if (trustConfig.trustedUnsignedJars.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    Text("Pinned unsigned JARs", style = MaterialTheme.typography.titleSmall)
                    trustConfig.trustedUnsignedJars.values.forEach { pinned ->
                        key("jar-${pinned.sha256}") {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        pinned.fileName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        pinned.sha256.take(24) + "...",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TooltipIconButton(
                                    icon = Res.drawable.ic_close,
                                    label = "Revoke ${pinned.fileName}",
                                    onClick = { scope.launch { plugins.revokeUnsignedJar(pinned.sha256) } },
                                    iconSize = 16.dp,
                                )
                            }
                        }
                    }
                }
            }
        }

        SectionTitle("Discovered Plugins (${plugins.records.size})")
        if (plugins.records.isEmpty()) {
            SettingsCardGroup {
                Text(
                    "No plugin JARs found. Place signed plugin JARs into ${plugins.userPluginsDir} and click Rescan.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                plugins.records.forEach { record ->
                    val recordKey = record.jarPath.toString()
                    key(recordKey) {
                        val expanded = expandedPath == recordKey
                        PluginRecordCard(
                            record = record,
                            allowUnsignedByHash = trustConfig.allowUnsignedByHash,
                            expanded = expanded,
                            onToggleExpanded = { expandedPath = if (expanded) null else recordKey },
                            onToggleEnabled = { enabled ->
                                scope.launch { plugins.setPluginEnabled(record.pluginId, enabled) }
                            },
                            onTrustSigner = { signer ->
                                scope.launch { plugins.trustSigner(signer) }
                            },
                            onTrustUnsignedJar = {
                                scope.launch { plugins.trustUnsignedJar(record) }
                            },
                            onRevokeUnsignedJar = { sha256 ->
                                scope.launch { plugins.revokeUnsignedJar(sha256) }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PluginRecordCard(
    record: PluginRecord,
    allowUnsignedByHash: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onTrustSigner: (uk.yurin.kons.plugin.SignerCertificateInfo) -> Unit,
    onTrustUnsignedJar: () -> Unit,
    onRevokeUnsignedJar: (String) -> Unit,
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "pluginCardChevron",
    )
    val headerColor by animateColorAsState(
        targetValue = if (expanded) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "pluginCardHeaderColor",
    )
    val badge = trustStatusBadge(record.trustDecision, record.state)

    SettingsCardGroup {
        Column(Modifier.fillMaxWidth()) {
            Surface(
                color = headerColor,
                contentColor = if (expanded) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("plugin-card-${record.pluginId}")
                    .clickable(role = Role.Button, onClick = onToggleExpanded),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "${record.displayName} ${record.version}",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            badge.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = badge.color,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = record.enabled && record.state is PluginLoadState.Loaded,
                        enabled = record.trustDecision.isTrusted,
                        onCheckedChange = onToggleEnabled,
                        modifier = Modifier.semantics {
                            contentDescription = "${record.displayName} enabled"
                        },
                    )
                    Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                        ShellIcon(
                            Res.drawable.ic_expand_more,
                            contentDescription = null,
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer { rotationZ = chevronRotation },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (record.description.isNotBlank()) {
                        Text(record.description, style = MaterialTheme.typography.bodySmall)
                    }
                    MetadataRow("ID", record.pluginId)
                    if (record.author.isNotBlank()) MetadataRow("Author", record.author)
                    MetadataRow("File", record.inspection.fileName)
                    MetadataRow("SHA-256", record.inspection.jarSha256.take(32) + "...", mono = true)

                    when (val sig = record.inspection.signature) {
                        is SignatureStatus.Valid -> {
                            val primary = sig.signers.first()
                            MetadataRow("Signer", primary.displayName)
                            MetadataRow("Cert SHA-256", primary.shortFingerprint + "...", mono = true)
                        }
                        is SignatureStatus.Expired -> {
                            val primary = sig.signers.first()
                            MetadataRow("Signer (expired)", primary.displayName)
                            MetadataRow("Cert SHA-256", primary.shortFingerprint + "...", mono = true)
                        }
                        SignatureStatus.Unsigned -> MetadataRow("Signature", "Unsigned JAR")
                        is SignatureStatus.Invalid -> MetadataRow("Signature error", sig.reason)
                    }

                    if (record.state is PluginLoadState.Loaded && record.summary.totalCount > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        val parts = buildList {
                            if (record.summary.appletLabels.isNotEmpty()) add("Applets: ${record.summary.appletLabels.joinToString()}")
                            if (record.summary.layoutLabels.isNotEmpty()) add("Layouts: ${record.summary.layoutLabels.joinToString()}")
                            if (record.summary.launcherLabels.isNotEmpty()) add("Launchers: ${record.summary.launcherLabels.joinToString()}")
                            if (record.summary.wallpaperLabels.isNotEmpty()) add("Wallpapers: ${record.summary.wallpaperLabels.joinToString()}")
                            if (record.summary.keybindLabels.isNotEmpty()) add("Keybinds: ${record.summary.keybindLabels.joinToString()}")
                        }
                        Text(
                            parts.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    val failedState = record.state as? PluginLoadState.Failed
                    if (failedState != null) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                failedState.reason,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }

                    when (val decision = record.trustDecision) {
                        is TrustDecision.UntrustedSigner -> {
                            val signer = decision.signers.first()
                            Button(
                                onClick = { onTrustSigner(signer) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 42.dp)
                                    .testTag("plugin-trust-signer-${record.pluginId}"),
                            ) {
                                Text("Trust signer (${signer.displayName})")
                            }
                        }
                        is TrustDecision.UntrustedHash -> {
                            if (allowUnsignedByHash) {
                                FilledTonalButton(
                                    onClick = onTrustUnsignedJar,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 42.dp)
                                        .testTag("plugin-trust-hash-${record.pluginId}"),
                                ) {
                                    Text("Trust this unsigned JAR (SHA-256)")
                                }
                            }
                        }
                        TrustDecision.UnsignedDisallowed -> {
                            Text(
                                "Blocked by strict signature policy. Sign the JAR or enable unsigned SHA-256 pinning above.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        is TrustDecision.TrustedByHash -> {
                            OutlinedButton(
                                onClick = { onRevokeUnsignedJar(decision.sha256) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Revoke SHA-256 trust")
                            }
                        }
                        is TrustDecision.TrustedBySigner -> {
                            val sourceText = if (decision.source == TrustSource.CertDirectory) "trusted-certs directory" else "user trust store"
                            Text(
                                "Verified by ${decision.signer.displayName} ($sourceText).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        is TrustDecision.ExpiredSignature -> {
                            Text(
                                "Signing certificate is expired and cannot be loaded.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        is TrustDecision.InvalidSignature -> {
                            Text(
                                "Signature verification failed: ${decision.reason}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetadataRow(label: String, value: String, mono: Boolean = false) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            "$label:",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

private data class StatusBadge(val label: String, val color: Color)

@Composable
private fun trustStatusBadge(decision: TrustDecision, state: PluginLoadState): StatusBadge {
    val scheme = MaterialTheme.colorScheme
    return when (state) {
        is PluginLoadState.Failed -> StatusBadge("Load error", scheme.error)
        PluginLoadState.Disabled -> StatusBadge("Trusted · Disabled", scheme.onSurfaceVariant)
        PluginLoadState.Loaded -> when (decision) {
            is TrustDecision.TrustedBySigner -> StatusBadge("Signed & Active", scheme.primary)
            is TrustDecision.TrustedByHash -> StatusBadge("Pinned SHA-256 · Active", scheme.secondary)
            else -> StatusBadge("Active", scheme.primary)
        }
        PluginLoadState.BlockedByTrust -> when (decision) {
            is TrustDecision.UntrustedSigner -> StatusBadge("Untrusted signer", scheme.tertiary)
            is TrustDecision.UntrustedHash -> StatusBadge("Unsigned · Untrusted", scheme.tertiary)
            TrustDecision.UnsignedDisallowed -> StatusBadge("Unsigned · Blocked", scheme.error)
            is TrustDecision.ExpiredSignature -> StatusBadge("Expired signature", scheme.error)
            is TrustDecision.InvalidSignature -> StatusBadge("Invalid signature", scheme.error)
            else -> StatusBadge("Blocked", scheme.error)
        }
    }
}

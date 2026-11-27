package uk.yurin.kons.extra.appindicator

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.applet
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.plugin.KONS_PLUGIN_API_VERSION
import uk.yurin.kons.plugin.KonsPlugin
import uk.yurin.kons.plugin.PluginContext
import uk.yurin.kons.plugin.PluginContributionsBuilder
import uk.yurin.kons.plugin.PluginMetadata

class AppIndicatorPlugin : KonsPlugin {
    override val metadata: PluginMetadata = PluginMetadata(
        id = "uk.yurin.kons.extra.appindicator",
        name = "AppIndicator System Tray",
        version = "1.0.0",
        description = "StatusNotifierItem / AppIndicator tray watcher and DBusMenu applet.",
        author = "Kons Extra",
        apiVersion = KONS_PLUGIN_API_VERSION,
    )

    override fun PluginContributionsBuilder.register(context: PluginContext) {
        val service = StatusNotifierService(context.coroutineScope)
        service.start()
        onClose(service)
        applet(createAppIndicatorApplet(service))
    }
}

fun createAppIndicatorApplet(service: StatusNotifierService): AppletSpec<AppIndicatorPreferences> = applet(
    label = "Tray",
    serializer = AppIndicatorPreferences.serializer(),
    defaultPreferences = { AppIndicatorPreferences() },
    id = "extra.appindicator",
) {
    defaultPlacement(inTopbar = true, inDrawer = false)
    popoverSize(width = 320.dp, height = 420.dp, wrapHeight = true)
    flexibleCompactWidth(true)
    normalize { it.normalized() }

    compact { prefs, modifier ->
        val state by service.state.collectAsState()
        val visibleItems = remember(state.items, prefs.value.showPassiveItems) {
            filterVisibleItems(state.items, prefs.value.showPassiveItems)
        }
        val maxIcons = prefs.value.maxTopbarIcons
        BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
            if (maxWidth <= 24.dp || visibleItems.isEmpty()) {
                val first = visibleItems.firstOrNull()
                if (first != null) {
                    TrayIconGraphic(first, applications.iconLoader, size = 16.dp)
                } else {
                    TrayPlaceholderGlyph(size = 16.dp)
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    visibleItems.take(maxIcons).forEach { item ->
                        TrayIconGraphic(item, applications.iconLoader, size = 16.dp)
                    }
                    val overflow = visibleItems.size - maxIcons
                    if (overflow > 0) {
                        Text(
                            "+$overflow",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    compactLabel { prefs ->
        val state by service.state.collectAsState()
        val visibleItems = filterVisibleItems(state.items, prefs.value.showPassiveItems)
        when {
            visibleItems.isEmpty() -> "Tray"
            prefs.value.hideLabelWhenIconsShown -> ""
            else -> "${visibleItems.size}"
        }
    }

    full { prefs, modifier ->
        val state by service.state.collectAsState()
        val visibleItems = remember(state.items, prefs.value.showPassiveItems) {
            filterVisibleItems(state.items, prefs.value.showPassiveItems)
        }
        AppIndicatorPanel(
            state = state,
            items = visibleItems,
            iconLoader = applications.iconLoader,
            onActivate = { item -> service.activate(item) },
            onLoadMenu = { item -> service.loadMenu(item) },
            onTriggerMenu = { item, id -> service.triggerMenuItem(item, id) },
            modifier = modifier,
        )
    }

    configurator { prefs, modifier ->
        val current = prefs.value
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Show passive items", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = current.showPassiveItems,
                    onCheckedChange = { show -> prefs.update { it.copy(showPassiveItems = show) } },
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Icons only in top bar", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = current.hideLabelWhenIconsShown,
                    onCheckedChange = { hide -> prefs.update { it.copy(hideLabelWhenIconsShown = hide) } },
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Max top-bar icons", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${current.maxTopbarIcons}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Slider(
                value = current.maxTopbarIcons.toFloat(),
                onValueChange = { value -> prefs.update { it.copy(maxTopbarIcons = value.roundToInt()) } },
                valueRange = 1f..10f,
            )
        }
    }
}

internal fun filterVisibleItems(items: List<TrayItem>, showPassive: Boolean): List<TrayItem> =
    if (showPassive) items else items.filter { it.status != TrayStatus.Passive }

@Composable
private fun AppIndicatorPanel(
    state: AppIndicatorState,
    items: List<TrayItem>,
    iconLoader: AppIconLoader?,
    onActivate: suspend (TrayItem) -> Unit,
    onLoadMenu: suspend (TrayItem) -> List<TrayMenuNode>,
    onTriggerMenu: suspend (TrayItem, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var selectedItemKey by remember { mutableStateOf<String?>(null) }
    var menuNodes by remember { mutableStateOf<List<TrayMenuNode>>(emptyList()) }
    var menuLoading by remember { mutableStateOf(false) }
    val submenuStack = remember { mutableStateListOf<TrayMenuNode>() }

    val selectedItem = remember(items, selectedItemKey) {
        items.firstOrNull { it.key == selectedItemKey }
    }
    LaunchedEffect(selectedItem?.key) {
        submenuStack.clear()
        val item = selectedItem
        if (item == null) {
            menuNodes = emptyList()
            menuLoading = false
        } else {
            menuLoading = true
            menuNodes = onLoadMenu(item)
            menuLoading = false
        }
    }

    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                selectedItem?.displayTitle ?: "System Tray",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (selectedItem != null) {
                TextButton(
                    onClick = {
                        if (submenuStack.isNotEmpty()) {
                            submenuStack.removeAt(submenuStack.lastIndex)
                        } else {
                            selectedItemKey = null
                        }
                    },
                ) {
                    Text(if (submenuStack.isNotEmpty()) "Back" else "All apps")
                }
            }
        }

        state.error?.let { error ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
            }
        }

        if (selectedItem != null) {
            val activeNodes = submenuStack.lastOrNull()?.children ?: menuNodes
            if (!selectedItem.itemIsMenu) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { scope.launch { onActivate(selectedItem) } },
                ) {
                    Text(
                        "Activate ${selectedItem.displayTitle}",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }
            when {
                menuLoading -> Text(
                    "Loading menu...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp),
                )
                activeNodes.isEmpty() -> Text(
                    "No menu entries available.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp),
                )
                else -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    activeNodes.forEach { node ->
                        if (node.isSeparator) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                            )
                        } else {
                            val hasSubmenu = node.children.isNotEmpty()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = node.enabled) {
                                        if (hasSubmenu) {
                                            submenuStack += node
                                        } else {
                                            scope.launch {
                                                onTriggerMenu(selectedItem, node.id)
                                                menuNodes = onLoadMenu(selectedItem)
                                            }
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (node.toggleType.isNotEmpty()) {
                                    val mark = when {
                                        node.toggleState == 1 -> if (node.toggleType == "radio") "●" else "✓"
                                        else -> if (node.toggleType == "radio") "○" else "☐"
                                    }
                                    Text(
                                        mark,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (node.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    node.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (node.enabled) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (hasSubmenu) {
                                    Text(
                                        "›",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else if (items.isEmpty()) {
            Text(
                if (state.connected) {
                    "No tray applications registered yet."
                } else {
                    "Waiting for session D-Bus..."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(8.dp),
            )
        } else {
            items.forEach { item ->
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .clickable {
                            if (item.menuPath != null) {
                                selectedItemKey = item.key
                            } else {
                                scope.launch { onActivate(item) }
                            }
                        },
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TrayIconGraphic(item, iconLoader, size = 22.dp)
                        Column(Modifier.weight(1f)) {
                            Text(
                                item.displayTitle,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitle = item.tooltip?.description?.takeIf { it.isNotBlank() }
                                ?: item.tooltip?.title?.takeIf { it.isNotBlank() && it != item.displayTitle }
                            if (subtitle != null) {
                                Text(
                                    subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (item.status == TrayStatus.NeedsAttention) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.error),
                            )
                        }
                        if (item.menuPath != null) {
                            Text(
                                "›",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrayIconGraphic(
    item: TrayItem,
    iconLoader: AppIconLoader?,
    size: Dp,
) {
    val targetPx = (size.value * 2f).roundToInt().coerceAtLeast(16)
    val bitmap: ImageBitmap? = remember(
        item.effectiveIconName,
        item.iconThemePath,
        item.effectivePixmaps,
        iconLoader,
        targetPx,
    ) {
        val fromTheme = item.effectiveIconName?.let { iconLoader?.load(it, targetPx) }
        if (fromTheme != null) {
            fromTheme
        } else {
            val fromCustomDir = SniPixmapDecoder.loadIconFromPath(item.iconThemePath, item.effectiveIconName)
            if (fromCustomDir != null) {
                fromCustomDir
            } else {
                SniPixmapDecoder.selectBestPixmap(item.effectivePixmaps, targetPx)?.let(SniPixmapDecoder::decodeArgb32Pixmap)
            }
        }
    }
    if (bitmap != null) {
        Image(bitmap = bitmap, contentDescription = item.displayTitle, modifier = Modifier.size(size))
    } else {
        Box(
            Modifier
                .size(size)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                item.displayTitle.take(1).uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun TrayPlaceholderGlyph(size: Dp) {
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant),
        )
    }
}

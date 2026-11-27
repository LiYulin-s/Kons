package uk.yurin.kons.extra.appindicator

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.platform.testTag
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
            visibleItems.isEmpty() -> ""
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

/**
 * Icon-as-tab + menu-as-content tray panel:
 * - Top fixed horizontal icon tab strip lets the user switch tray apps in a single tap.
 * - Selected app's quick activate action and DBusMenu render immediately below in a scrollable pane.
 */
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

    // Auto-select the first NeedsAttention item, otherwise the first item, while preserving manual choice.
    val selectedItem = remember(items, selectedItemKey) {
        items.firstOrNull { it.key == selectedItemKey }
            ?: items.firstOrNull { it.status == TrayStatus.NeedsAttention }
            ?: items.firstOrNull()
    }
    LaunchedEffect(selectedItem?.key) {
        selectedItemKey = selectedItem?.key
        submenuStack.clear()
        val item = selectedItem
        if (item == null || item.menuPath == null) {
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
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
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

        if (items.isEmpty()) {
            Text(
                text = if (state.connected) "No tray apps" else "Connecting…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(4.dp),
            )
            return
        }

        // Fixed horizontal icon tab strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .testTag("tray-icon-tabs"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEach { item ->
                val isSelected = item.key == selectedItem?.key
                val shape = RoundedCornerShape(10.dp)
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(shape)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                        )
                        .clickable {
                            selectedItemKey = item.key
                            submenuStack.clear()
                        }
                        .testTag("tray-tab-${item.key}"),
                    contentAlignment = Alignment.Center,
                ) {
                    TrayIconGraphic(item, iconLoader, size = 20.dp)
                    if (item.status == TrayStatus.NeedsAttention) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(5.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error),
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

        // Selected item header + scrollable menu content
        if (selectedItem != null) {
            val activeSubmenu = submenuStack.lastOrNull()
            val activeNodes = activeSubmenu?.children ?: menuNodes
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (activeSubmenu != null) {
                    TextButton(onClick = { submenuStack.removeAt(submenuStack.lastIndex) }) {
                        Text("Back")
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = activeSubmenu?.label ?: selectedItem.displayTitle,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (activeSubmenu == null) {
                        val subtitle = selectedItem.tooltip?.description?.takeIf { it.isNotBlank() }
                            ?: selectedItem.tooltip?.title?.takeIf { it.isNotBlank() && it != selectedItem.displayTitle }
                        if (subtitle != null) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (activeSubmenu == null && !selectedItem.itemIsMenu) {
                    FilledTonalButton(
                        onClick = { scope.launch { onActivate(selectedItem) } },
                    ) {
                        Text("Open")
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                when {
                    menuLoading -> Text(
                        "Loading…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(6.dp),
                    )
                    activeNodes.isEmpty() -> {
                        if (selectedItem.itemIsMenu) {
                            Text(
                                "No menu actions",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(6.dp),
                            )
                        }
                    }
                    else -> {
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
                                        .heightIn(min = 36.dp)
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
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (node.toggleType.isNotEmpty()) {
                                        TrayToggleIndicator(
                                            isRadio = node.toggleType == "radio",
                                            checked = node.toggleState == 1,
                                            enabled = node.enabled,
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
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrayToggleIndicator(
    isRadio: Boolean,
    checked: Boolean,
    enabled: Boolean,
) {
    val activeColor = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val borderColor = MaterialTheme.colorScheme.outline.copy(alpha = if (enabled) 0.8f else 0.4f)
    val shape = if (isRadio) CircleShape else RoundedCornerShape(4.dp)
    Box(
        modifier = Modifier
            .size(14.dp)
            .clip(shape)
            .border(1.5.dp, if (checked) activeColor else borderColor, shape)
            .background(if (checked && !isRadio) activeColor else MaterialTheme.colorScheme.surface.copy(alpha = 0f)),
        contentAlignment = Alignment.Center,
    ) {
        if (checked && isRadio) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(activeColor),
            )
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

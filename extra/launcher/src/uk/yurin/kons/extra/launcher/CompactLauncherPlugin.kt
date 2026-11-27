package uk.yurin.kons.extra.launcher

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.keybind.keybinds
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.launcher.launcher
import uk.yurin.kons.plugin.KONS_PLUGIN_API_VERSION
import uk.yurin.kons.plugin.KonsPlugin
import uk.yurin.kons.plugin.PluginContext
import uk.yurin.kons.plugin.PluginContributionsBuilder
import uk.yurin.kons.plugin.PluginMetadata

@Immutable
@Serializable
data class CompactLauncherPreferences(
    val maxResults: Int = 8,
    val showDescriptions: Boolean = true,
) {
    fun normalized(): CompactLauncherPreferences = copy(
        maxResults = maxResults.coerceIn(4, 20),
    )
}

fun rankApps(apps: List<DesktopApp>, query: String, maxResults: Int): List<DesktopApp> {
    val trimmed = query.trim().lowercase()
    if (trimmed.isEmpty()) return apps.take(maxResults)
    return apps.mapNotNull { app ->
        val score = fuzzyScore(app.name.lowercase(), trimmed)
            ?: fuzzyScore(app.id.lowercase(), trimmed)?.let { it + 50 }
            ?: app.comment?.lowercase()?.let { fuzzyScore(it, trimmed)?.plus(100) }
        score?.let { app to it }
    }.sortedWith(compareBy<Pair<DesktopApp, Int>> { it.second }.thenBy { it.first.name.lowercase() })
        .take(maxResults)
        .map { it.first }
}

internal fun fuzzyScore(haystack: String, needle: String): Int? {
    if (needle.isEmpty()) return 0
    if (haystack.startsWith(needle)) return 0
    val exactIndex = haystack.indexOf(needle)
    if (exactIndex >= 0) return 10 + exactIndex
    var ni = 0
    var gaps = 0
    var lastMatch = -1
    for (hi in haystack.indices) {
        if (haystack[hi] == needle[ni]) {
            if (lastMatch >= 0) gaps += (hi - lastMatch - 1)
            lastMatch = hi
            ni++
            if (ni == needle.length) return 40 + gaps
        }
    }
    return null
}

val CompactLauncherSpec: LauncherSpec<CompactLauncherPreferences> = launcher(
    id = "extra.compact-launcher",
    label = "Compact",
    serializer = CompactLauncherPreferences.serializer(),
    defaultPreferences = { CompactLauncherPreferences() },
) {
    normalize { it.normalized() }

    content { state, ctx, modifier ->
        val normalized = state.normalized()
        var query by remember { mutableStateOf("") }
        val results = remember(applications.installed, query, normalized.maxResults) {
            rankApps(applications.installed, query, normalized.maxResults)
        }
        var selectedIndex by remember(query, results.size) { mutableIntStateOf(0) }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = modifier
                .fillMaxSize()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Escape -> {
                            ctx.onDismiss()
                            true
                        }
                        Key.DirectionDown -> {
                            if (results.isNotEmpty()) selectedIndex = (selectedIndex + 1).mod(results.size)
                            true
                        }
                        Key.DirectionUp -> {
                            if (results.isNotEmpty()) selectedIndex = (selectedIndex - 1).mod(results.size)
                            true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            results.getOrNull(selectedIndex)?.let(ctx.onSelect)
                            true
                        }
                        else -> false
                    }
                },
        ) {
            Column(
                Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().then(ctx.dragHandle),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text("Quick launch...") },
                        modifier = Modifier.weight(1f).focusRequester(ctx.searchFocusRequester),
                    )
                    ctx.actions()
                }
                if (results.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            "No matching applications",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        itemsIndexed(results, key = { _, app -> app.id }) { index, app ->
                            val selected = index == selectedIndex
                            val iconBitmap = remember(app.icon, applications.iconLoader) {
                                app.icon?.let { applications.iconLoader?.load(it, 32) }
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                                    )
                                    .clickable { ctx.onSelect(app) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (iconBitmap != null) {
                                    Image(iconBitmap, contentDescription = null, modifier = Modifier.size(28.dp))
                                } else {
                                    Box(
                                        Modifier
                                            .size(28.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.primaryContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            app.name.take(1).uppercase(),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    }
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        app.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (normalized.showDescriptions && !app.comment.isNullOrBlank()) {
                                        Text(
                                            app.comment!!,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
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

    configurator { state, onSet, modifier ->
        val current = state.normalized()
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Max visible results", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${current.maxResults}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Slider(
                value = current.maxResults.toFloat(),
                onValueChange = { onSet(current.copy(maxResults = it.roundToInt()).normalized()) },
                valueRange = 4f..20f,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Show app descriptions", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = current.showDescriptions,
                    onCheckedChange = { onSet(current.copy(showDescriptions = it)) },
                )
            }
        }
    }
}

class CompactLauncherPlugin : KonsPlugin {
    override val metadata: PluginMetadata = PluginMetadata(
        id = "uk.yurin.kons.extra.launcher",
        name = "Compact Launcher & Shortcuts",
        version = "1.0.0",
        description = "Keyboard-first fuzzy launcher plus utility keybind actions.",
        author = "Kons Extra",
        apiVersion = KONS_PLUGIN_API_VERSION,
    )

    override fun PluginContributionsBuilder.register(context: PluginContext) {
        launcher(CompactLauncherSpec)
        keybinds(
            keybinds(namespace = "extra.launcher", group = "Extra Plugins") {
                action(
                    id = "reset_gap",
                    label = "Reset window gap to default",
                    defaultChords = emptyList(),
                ) {
                    wm.setWindowGap(8.dp)
                }
            },
        )
    }
}

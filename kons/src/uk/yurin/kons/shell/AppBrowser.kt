package uk.yurin.kons.shell

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.apps.search
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_keep
import uk.yurin.kons.resources.ic_keep_off
import uk.yurin.kons.resources.ic_search

internal val AppChipIconSize = 44.dp
internal val AppGridIconSize = 48.dp

/** Pin/unpin and reorder actions shared by the browser and the topbar. */
internal class AppMenuActions(
    val isPinned: (DesktopApp) -> Boolean,
    val togglePin: (DesktopApp) -> Unit,
    val movePin: (DesktopApp, Int) -> Unit,
)

/** Builds [AppMenuActions] that write through [AppCatalog] on the given scope. */
@Composable
internal fun rememberAppMenuActions(catalog: AppCatalog): AppMenuActions {
    val scope = rememberCoroutineScope()
    return remember(catalog, scope) {
        AppMenuActions(
            isPinned = catalog::isPinned,
            togglePin = { app -> scope.launch { catalog.togglePin(app) } },
            movePin = { app, delta -> scope.launch { catalog.movePin(app, delta) } },
        )
    }
}

/**
 * Searchable browser over every installed desktop application, with the pinned row above the
 * grid. This is the `Applet.Apps` full view; the surrounding drawer provides the surface and the
 * close affordance, so this composable draws no chrome.
 */
@Composable
internal fun AppBrowser(
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    onLaunch: (DesktopApp) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val results = catalog.apps.search(query)
    val menu = rememberAppMenuActions(catalog)
    // The browser is self-sufficient: entering it rescans desktop entries, so a host that only
    // shows it still gets a populated list.
    LaunchedEffect(catalog) { runCatching { catalog.refresh() } }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(modifier.fillMaxSize()) {
        TextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("Search apps") },
            leadingIcon = { ShellIcon(Res.drawable.ic_search, null) },
            shape = RoundedCornerShape(28.dp),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { results.firstOrNull()?.let(onLaunch) }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    if (event.key == Key.Enter && event.type == KeyEventType.KeyDown) {
                        results.firstOrNull()?.let(onLaunch)
                        true
                    } else false
                },
        )
        val pinned = catalog.pinnedApps
        if (query.isBlank() && pinned.isNotEmpty()) {
            Row(
                Modifier.padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pinned.forEach { app ->
                    AppButton(app, iconLoader, AppChipIconSize, showLabel = false, menu = menu) { onLaunch(app) }
                }
            }
            HorizontalDivider()
        } else {
            Box(Modifier.height(12.dp))
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(104.dp),
            contentPadding = PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(results, key = { it.id }) { app ->
                AppButton(app, iconLoader, AppGridIconSize, showLabel = true, menu = menu) { onLaunch(app) }
            }
        }
    }
}

/**
 * App icon (and label in the grid); click launches, long-press or right-click opens the pin menu.
 * Icon-only buttons carry the app name as their accessibility label and hover tooltip.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AppButton(
    app: DesktopApp,
    loader: AppIconLoader?,
    iconSize: Dp,
    showLabel: Boolean,
    menu: AppMenuActions,
    onClick: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        val button = @Composable {
            Column(
                Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                                    event.changes.forEach { it.consume() }
                                    menuOpen = true
                                }
                            }
                        }
                    }
                    .combinedClickable(onLongClick = { menuOpen = true }, onClick = onClick)
                    .then(
                        if (showLabel) Modifier.width(104.dp).padding(vertical = 8.dp)
                        else Modifier.padding(4.dp).semantics(mergeDescendants = true) { contentDescription = app.name },
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppIcon(app, loader, iconSize)
                if (showLabel) {
                    Text(
                        app.name,
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
        if (showLabel) {
            button()
        } else {
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                tooltip = { PlainTooltip { Text(app.name) } },
                state = rememberTooltipState(),
            ) { button() }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            val pinned = menu.isPinned(app)
            DropdownMenuItem(
                text = { Text(if (pinned) "Unpin" else "Pin") },
                leadingIcon = { ShellIcon(if (pinned) Res.drawable.ic_keep_off else Res.drawable.ic_keep, null) },
                onClick = { menu.togglePin(app); menuOpen = false },
            )
            if (pinned) {
                DropdownMenuItem(
                    text = { Text("Move left") },
                    leadingIcon = { ShellIcon(Res.drawable.ic_chevron_left, null) },
                    onClick = { menu.movePin(app, -1); menuOpen = false },
                )
                DropdownMenuItem(
                    text = { Text("Move right") },
                    leadingIcon = { ShellIcon(Res.drawable.ic_chevron_right, null) },
                    onClick = { menu.movePin(app, 1); menuOpen = false },
                )
            }
        }
    }
}

/** Themed app icon at [size]; the app initial on a tonal disc until (or unless) it loads. */
@Composable
internal fun AppIcon(app: DesktopApp, loader: AppIconLoader?, size: Dp) {
    val px = with(LocalDensity.current) { size.roundToPx() }
    val bitmap by produceState<ImageBitmap?>(null, app.icon, px, loader) {
        val icon = app.icon
        value = if (icon == null || loader == null) null else withContext(Dispatchers.IO) { loader.load(icon, px) }
    }
    val image = bitmap
    if (image != null) {
        Image(BitmapPainter(image), contentDescription = app.name, modifier = Modifier.size(size))
    } else {
        AppIconFallback(app.name, size)
    }
}

/** Tonal disc with a name's initial, used before an icon loads and when the app is gone. */
@Composable
internal fun AppIconFallback(name: String, size: Dp) {
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.take(1).uppercase(),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

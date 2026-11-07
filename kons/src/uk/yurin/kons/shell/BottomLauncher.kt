package uk.yurin.kons.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_keep
import uk.yurin.kons.resources.ic_keep_off
import uk.yurin.kons.resources.ic_search

/** Bottom launcher stages: closed, the pinned dock, and the full app list. */
internal enum class LauncherStage { Hidden, Dock, All }

private val DockIconSize = 44.dp
private val GridIconSize = 48.dp
private val StageDragThreshold = 40.dp

/**
 * Two-stage bottom launcher for desktop-entry applications.
 *
 * - Hidden: a 12dp bottom-edge gesture strip and a centre pill handle.
 * - Dock: the pinned apps in a floating pill. Swipe up (or the apps button)
 *   expands it; swipe down or a click outside closes it.
 * - All: a sheet with a search field (focused, Enter launches the top hit),
 *   the pinned row and every installed app. Swipe the header down to return
 *   to the dock; Escape closes.
 *
 * Long-press or right-click an app to pin/unpin it; pinned apps can also be
 * moved. Launching closes the launcher.
 */
@Composable
internal fun BottomLauncher(
    stage: LauncherStage,
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    settings: ShellSettings,
    onStageChange: (LauncherStage) -> Unit,
    onLaunch: (DesktopApp) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val threshold = with(LocalDensity.current) { StageDragThreshold.toPx() }
    val panelAlpha = if (settings.reduceTransparency) 1f else 0.94f
    val scrimInteraction = remember { MutableInteractionSource() }

    LaunchedEffect(stage == LauncherStage.Hidden) {
        if (stage != LauncherStage.Hidden) catalog.refresh()
    }

    // The sheet's content outlives a quick close/reopen while its exit animation
    // runs, so the query lives here and is cleared whenever it is not showing.
    var query by remember { mutableStateOf("") }
    val allVisible = stage == LauncherStage.All
    LaunchedEffect(allVisible) { if (!allVisible) query = "" }

    fun launch(app: DesktopApp) {
        onLaunch(app)
        onStageChange(LauncherStage.Hidden)
    }

    val menu = AppMenuActions(
        isPinned = catalog::isPinned,
        togglePin = { app -> scope.launch { catalog.togglePin(app) } },
        movePin = { app, delta -> scope.launch { catalog.movePin(app, delta) } },
    )

    /** Vertical swipe between stages: up = [up], down = [down]. */
    fun Modifier.stageSwipe(up: LauncherStage, down: LauncherStage): Modifier = pointerInput(up, down) {
        var total = 0f
        detectVerticalDragGestures(
            onDragStart = { total = 0f },
            onDragEnd = { total = 0f },
            onDragCancel = { total = 0f },
        ) { change, amount ->
            change.consume()
            total += amount
            if (total < -threshold) { total = 0f; onStageChange(up) }
            if (total > threshold) { total = 0f; onStageChange(down) }
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        if (stage != LauncherStage.Hidden) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(if (stage == LauncherStage.All) Color.Black.copy(alpha = 0.32f) else Color.Transparent)
                    .clickable(interactionSource = scrimInteraction, indication = null) { onStageChange(LauncherStage.Hidden) },
            )
        }
        if (stage == LauncherStage.Hidden) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(12.dp)
                    .stageSwipe(up = LauncherStage.Dock, down = LauncherStage.Hidden),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Surface(
                    shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                    modifier = Modifier
                        .size(width = 56.dp, height = 5.dp)
                        .clickable { onStageChange(LauncherStage.Dock) },
                ) {}
            }
        }

        AnimatedVisibility(
            visible = stage == LauncherStage.Dock,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha),
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                modifier = Modifier.stageSwipe(up = LauncherStage.All, down = LauncherStage.Hidden),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    DragHandle()
                    Row(
                        Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        catalog.pinnedApps.forEach { app ->
                            AppButton(app, iconLoader, DockIconSize, showLabel = false, menu = menu, onClick = { launch(app) })
                        }
                        TooltipIconButton(
                            Res.drawable.ic_apps,
                            "All apps",
                            onClick = { onStageChange(LauncherStage.All) },
                            modifier = Modifier.size(DockIconSize + 8.dp),
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = stage == LauncherStage.All,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            AllAppsSheet(
                catalog = catalog,
                iconLoader = iconLoader,
                query = query,
                onQueryChange = { query = it },
                visible = allVisible,
                panelAlpha = panelAlpha,
                maxHeight = (maxHeight * 0.8f).coerceAtMost(720.dp),
                menu = menu,
                headerModifier = Modifier.stageSwipe(up = LauncherStage.All, down = LauncherStage.Dock),
                onLaunch = ::launch,
                onClose = { onStageChange(LauncherStage.Hidden) },
            )
        }
    }
}

@Composable
private fun AllAppsSheet(
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    query: String,
    onQueryChange: (String) -> Unit,
    visible: Boolean,
    panelAlpha: Float,
    maxHeight: Dp,
    menu: AppMenuActions,
    headerModifier: Modifier,
    onLaunch: (DesktopApp) -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val results = catalog.apps.search(query)
    LaunchedEffect(visible) { if (visible) runCatching { focus.requestFocus() } }
    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha),
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 6.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier
            .widthIn(max = 920.dp)
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .padding(horizontal = 24.dp)
            .onPreviewKeyEvent { event ->
                if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) { onClose(); true } else false
            },
    ) {
        Column {
            Column(headerModifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                DragHandle()
                TextField(
                    value = query,
                    onValueChange = onQueryChange,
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
                        .padding(horizontal = 20.dp)
                        .fillMaxWidth()
                        .focusRequester(focus)
                        .onPreviewKeyEvent { event ->
                            if (event.key == Key.Enter && event.type == KeyEventType.KeyDown) {
                                results.firstOrNull()?.let(onLaunch)
                                true
                            } else false
                        },
                )
            }
            val pinned = catalog.pinnedApps
            if (query.isBlank() && pinned.isNotEmpty()) {
                Row(
                    Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    pinned.forEach { app ->
                        AppButton(app, iconLoader, DockIconSize, showLabel = false, menu = menu, onClick = { onLaunch(app) })
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 20.dp))
            } else {
                Box(Modifier.height(12.dp))
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(104.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(results, key = { it.id }) { app ->
                    AppButton(app, iconLoader, GridIconSize, showLabel = true, menu = menu, onClick = { onLaunch(app) })
                }
            }
        }
    }
}

/** M3 bottom-sheet drag handle; its 24dp-tall box is the touch target, the bar is 32×4dp. */
@Composable
private fun DragHandle() {
    Box(
        Modifier
            .semantics { contentDescription = "Drag handle" }
            .padding(vertical = 10.dp)
            .size(width = 32.dp, height = 4.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
    )
}

private class AppMenuActions(
    val isPinned: (DesktopApp) -> Boolean,
    val togglePin: (DesktopApp) -> Unit,
    val movePin: (DesktopApp, Int) -> Unit,
)

/**
 * App icon (and label in the grid); click launches, long-press or right-click
 * opens the pin menu. Icon-only buttons carry the app name as their
 * accessibility label and hover tooltip.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun AppButton(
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
        Box(
            Modifier
                .size(size)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                app.name.take(1).uppercase(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

package uk.yurin.kons.shell.launcher

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed as lazyItemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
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
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_keep
import uk.yurin.kons.resources.ic_keep_off
import uk.yurin.kons.resources.ic_search
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.runtime.LocalOutputScale
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.shellFocusHighlight

internal val AppChipIconSize = 44.dp
internal val AppGridIconSize = 48.dp

/**
 * Standard Android-style application drawer categories mapped from freedesktop `.desktop` categories.
 */
internal enum class AppCategory(val label: String, val xdgCategories: Set<String>) {
    All("All", emptySet()),
    Internet(
        "Internet",
        setOf("Network", "WebBrowser", "Email", "InstantMessaging", "Chat", "FileTransfer", "P2P"),
    ),
    Development(
        "Development",
        setOf("Development", "IDE", "RevisionControl", "WebDevelopment", "Debugger"),
    ),
    Media(
        "Media",
        setOf("AudioVideo", "Audio", "Video", "Player", "Recorder", "Music", "Midi", "Mixer"),
    ),
    Graphics(
        "Graphics",
        setOf("Graphics", "2DGraphics", "3DGraphics", "VectorGraphics", "RasterGraphics", "Photography", "Viewer"),
    ),
    Office(
        "Office",
        setOf("Office", "WordProcessor", "Spreadsheet", "Presentation", "Calendar", "ContactManagement", "Publishing"),
    ),
    System(
        "System",
        setOf("System", "Settings", "Monitor", "FileTools", "FileManager", "TerminalEmulator", "Security", "PackageManager"),
    ),
    Utilities(
        "Utilities",
        setOf("Utility", "Accessories", "Archiving", "Calculator", "Clock", "TextEditor", "Core"),
    ),
    Games(
        "Games",
        setOf(
            "Game",
            "ActionGame",
            "AdventureGame",
            "ArcadeGame",
            "BoardGame",
            "BlocksGame",
            "CardGame",
            "LogicGame",
            "RolePlaying",
            "Simulation",
            "SportsGame",
            "StrategyGame",
        ),
    ),
}

internal fun DesktopApp.matchesCategory(category: AppCategory): Boolean {
    if (category == AppCategory.All) return true
    return categories.any { raw ->
        category.xdgCategories.any { target -> target.equals(raw, ignoreCase = true) }
    }
}

/**
 * Android Material 3 application drawer over caller-supplied [apps] and [pinnedApps].
 *
 * Features a Material 3 docked search bar pill with query clear action, optional XDG category
 * filter chips, a tonal Pinned dock card, and an All Apps grid/list with adaptive squircle icon
 * containers. Holds only local query, category, selection, context-menu and focus state.
 */
@Composable
internal fun AppBrowser(
    apps: List<DesktopApp>,
    pinnedApps: List<DesktopApp>,
    iconLoader: AppIconLoader?,
    state: LauncherState,
    searchFocusRequester: FocusRequester,
    onSelect: (DesktopApp) -> Unit,
    onDismiss: () -> Unit,
    dragHandle: Modifier = Modifier,
    actions: @Composable () -> Unit = {},
    onPinned: ((DesktopApp) -> Unit)? = null,
    onUnpinned: ((DesktopApp) -> Unit)? = null,
    onMovePinned: ((DesktopApp, Int) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var queryField by remember { mutableStateOf(TextFieldValue("")) }
    val query = queryField.text
    var selectedCategory by remember { mutableStateOf(AppCategory.All) }
    var selectedAppId by remember { mutableStateOf<String?>(null) }
    var openMenuKey by remember { mutableStateOf<String?>(null) }
    var enterDownInSearch by remember { mutableStateOf(false) }
    var gridColumns by remember { mutableIntStateOf(1) }
    var searchFocused by remember { mutableStateOf(false) }
    var focusedMenuKey by remember { mutableStateOf<String?>(null) }
    var focusedResultAppId by remember { mutableStateOf<String?>(null) }
    var suppressNextTypedCodePoint by remember { mutableIntStateOf(0) }
    var pendingFocusAppId by remember { mutableStateOf<String?>(null) }
    val resultFocusRequesters = remember { mutableStateMapOf<String, FocusRequester>() }
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    val availableCategories = remember(apps) {
        AppCategory.entries.filter { cat ->
            cat == AppCategory.All || apps.any { app -> app.matchesCategory(cat) }
        }
    }
    val effectiveCategory = if (selectedCategory in availableCategories) selectedCategory else AppCategory.All
    SideEffect {
        if (selectedCategory != effectiveCategory) {
            selectedCategory = effectiveCategory
        }
    }

    val categoryFiltered = remember(apps, effectiveCategory) {
        if (effectiveCategory == AppCategory.All) {
            apps
        } else {
            apps.filter { it.matchesCategory(effectiveCategory) }
        }
    }
    val results = remember(categoryFiltered, query) { categoryFiltered.search(query) }
    val visiblePins = remember(apps, pinnedApps) {
        val availableIds = apps.mapTo(HashSet()) { it.id }
        pinnedApps.filter { it.id in availableIds }
    }
    val pinnedIdSet = remember(pinnedApps) { pinnedApps.mapTo(HashSet()) { it.id } }
    val hasAnyAction = onPinned != null || onUnpinned != null || onMovePinned != null
    val effectiveSelectedId = when {
        results.isEmpty() -> null
        selectedAppId != null && results.any { it.id == selectedAppId } -> selectedAppId
        else -> results.first().id
    }
    val selectedIndex = if (effectiveSelectedId == null) {
        -1
    } else {
        results.indexOfFirst { it.id == effectiveSelectedId }
    }

    SideEffect {
        if (selectedAppId != effectiveSelectedId) {
            selectedAppId = effectiveSelectedId
        }
        val staleFocused = focusedResultAppId
        if (staleFocused != null && results.none { it.id == staleFocused }) {
            focusedResultAppId = null
            val nextId = effectiveSelectedId
            val immediate = nextId?.let { resultFocusRequesters[it] }
            if (immediate != null) {
                runCatching { immediate.requestFocus() }
            } else {
                runCatching { searchFocusRequester.requestFocus() }
                if (nextId != null) pendingFocusAppId = nextId
            }
        }
    }

    LaunchedEffect(hasAnyAction, state.showPinned, visiblePins, results) {
        val key = openMenuKey ?: return@LaunchedEffect
        if (!hasAnyAction) {
            openMenuKey = null
            return@LaunchedEffect
        }
        if (!state.showPinned && key.startsWith("pin:")) {
            openMenuKey = null
            return@LaunchedEffect
        }
        val stillPresent = when {
            key.startsWith("pin:") -> {
                val id = key.removePrefix("pin:")
                visiblePins.any { it.id == id }
            }
            key.startsWith("grid:") -> {
                val id = key.removePrefix("grid:")
                results.any { it.id == id }
            }
            else -> false
        }
        if (!stillPresent) openMenuKey = null
    }

    fun scrollResultIntoView(index: Int) {
        if (index !in results.indices) return
        scope.launch {
            if (state.kind == LauncherKind.List) {
                val info = listState.layoutInfo
                val visible = info.visibleItemsInfo.firstOrNull { it.index == index }
                val start = info.viewportStartOffset
                val end = info.viewportEndOffset
                if (visible == null || visible.offset < start || visible.offset + visible.size > end) {
                    listState.scrollToItem(index)
                }
            } else {
                val info = gridState.layoutInfo
                val visible = info.visibleItemsInfo.firstOrNull { it.index == index }
                val start = info.viewportStartOffset
                val end = info.viewportEndOffset
                if (visible == null || visible.offset.y < start || visible.offset.y + visible.size.height > end) {
                    gridState.scrollToItem(index)
                }
            }
        }
    }

    LaunchedEffect(pendingFocusAppId) {
        val id = pendingFocusAppId ?: return@LaunchedEffect
        withFrameNanos { }
        resultFocusRequesters[id]?.let { runCatching { it.requestFocus() } }
        pendingFocusAppId = null
    }

    fun applySelectionTarget(targetIndex: Int, requestFocus: Boolean): Boolean {
        if (targetIndex !in results.indices) return false
        val targetApp = results[targetIndex]
        selectedAppId = targetApp.id
        scrollResultIntoView(targetIndex)
        if (requestFocus) {
            val immediate = resultFocusRequesters[targetApp.id]
            if (immediate != null) {
                runCatching { immediate.requestFocus() }
            } else {
                pendingFocusAppId = targetApp.id
            }
        }
        return true
    }

    fun moveSelection(delta: Int, requestFocus: Boolean = false): Boolean {
        if (results.isEmpty()) return false
        val base = if (selectedIndex < 0) 0 else selectedIndex
        val target = (base + delta).coerceIn(0, results.lastIndex)
        return applySelectionTarget(target, requestFocus)
    }

    fun moveGridVertical(rowDelta: Int, requestFocus: Boolean): Boolean {
        if (results.isEmpty()) return false
        val cols = gridColumns.coerceAtLeast(1)
        if (cols == 1 || (results.size <= cols && searchFocused)) {
            return moveSelection(rowDelta, requestFocus)
        }
        val base = if (selectedIndex < 0) 0 else selectedIndex
        val currentRow = base / cols
        val lastRow = results.lastIndex / cols
        val targetIndex = when {
            rowDelta > 0 && currentRow < lastRow -> minOf(base + cols, results.lastIndex)
            rowDelta > 0 && searchFocused && requestFocus -> base
            rowDelta < 0 && currentRow > 0 -> (base - cols).coerceAtLeast(0)
            else -> return true
        }
        return applySelectionTarget(targetIndex, requestFocus)
    }

    fun selectCurrent(): Boolean {
        val chosen = results.firstOrNull { it.id == effectiveSelectedId } ?: results.firstOrNull() ?: return false
        onSelect(chosen)
        return true
    }

    fun handleResultTypeToSearch(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown || searchFocused || openMenuKey != null) return false
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        if (event.key == Key.Backspace) {
            val next = query.dropLast(1)
            queryField = TextFieldValue(next, TextRange(next.length))
            runCatching { searchFocusRequester.requestFocus() }
            return true
        }
        val cp = event.utf16CodePoint
        if (cp > 32 && cp != 127 && !Character.isISOControl(cp)) {
            val next = query + cp.toChar()
            queryField = TextFieldValue(next, TextRange(next.length))
            suppressNextTypedCodePoint = cp
            runCatching { searchFocusRequester.requestFocus() }
            return true
        }
        return false
    }

    val mode: Any = when {
        apps.isEmpty() -> "empty"
        results.isEmpty() -> "none"
        else -> state.kind
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    event.key == Key.Escape -> {
                        if (openMenuKey != null) {
                            openMenuKey = null
                        } else {
                            onDismiss()
                        }
                        true
                    }
                    event.key == Key.Tab && event.isCtrlPressed && availableCategories.size > 1 -> {
                        val idx = availableCategories.indexOf(effectiveCategory).coerceAtLeast(0)
                        val step = if (event.isShiftPressed) -1 else 1
                        selectedCategory = availableCategories[(idx + step).mod(availableCategories.size)]
                        true
                    }
                    hasAnyAction && openMenuKey == null &&
                        ((event.key == Key.F10 && event.isShiftPressed) || event.key == Key.Menu) -> {
                        val targetMenu = focusedMenuKey ?: effectiveSelectedId?.let { "grid:$it" }
                        if (targetMenu != null) {
                            openMenuKey = targetMenu
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            },
    ) {
        // Material 3 docked SearchBar pill header
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .semantics { contentDescription = "Move launcher" }
                        .then(dragHandle),
                    contentAlignment = Alignment.Center,
                ) {
                    ShellIcon(
                        Res.drawable.ic_apps,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                TextField(
                    value = queryField,
                    onValueChange = { next ->
                        val cleaned = next.text.filter { it != '\n' && it != '\r' && it != '\t' }
                        queryField = if (cleaned.length == next.text.length) {
                            next
                        } else {
                            TextFieldValue(cleaned, TextRange(cleaned.length))
                        }
                    },
                    singleLine = true,
                    placeholder = { Text("Search apps") },
                    leadingIcon = { ShellIcon(Res.drawable.ic_search, null) },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            TooltipIconButton(
                                icon = Res.drawable.ic_close,
                                label = "Clear search",
                                onClick = {
                                    queryField = TextFieldValue("")
                                    runCatching { searchFocusRequester.requestFocus() }
                                },
                                modifier = Modifier.testTag("clear-search-button"),
                                iconSize = 18.dp,
                            )
                        }
                    } else {
                        null
                    },
                    shape = CircleShape,
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { selectCurrent() }),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(searchFocusRequester)
                        .onFocusChanged { focusState ->
                            searchFocused = focusState.hasFocus
                            if (focusState.hasFocus) {
                                focusedMenuKey = null
                                focusedResultAppId = null
                            }
                        }
                        .semantics { contentDescription = "Search apps" }
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.Unknown &&
                                suppressNextTypedCodePoint != 0 &&
                                event.utf16CodePoint == suppressNextTypedCodePoint
                            ) {
                                suppressNextTypedCodePoint = 0
                                return@onPreviewKeyEvent true
                            }
                            if ((event.type == KeyEventType.KeyDown || event.type == KeyEventType.KeyUp) &&
                                suppressNextTypedCodePoint != 0
                            ) {
                                suppressNextTypedCodePoint = 0
                            }
                            when (event.key) {
                                Key.Enter, Key.NumPadEnter -> {
                                    if (event.type == KeyEventType.KeyDown) {
                                        enterDownInSearch = true
                                        selectCurrent()
                                        true
                                    } else if (event.type == KeyEventType.KeyUp) {
                                        val consumed = enterDownInSearch
                                        enterDownInSearch = false
                                        consumed
                                    } else {
                                        false
                                    }
                                }
                                Key.DirectionDown -> {
                                    if (event.type == KeyEventType.KeyDown) {
                                        if (state.kind == LauncherKind.Grid) moveGridVertical(1, requestFocus = true)
                                        else moveSelection(1, requestFocus = true)
                                    } else {
                                        false
                                    }
                                }
                                Key.DirectionUp -> {
                                    if (event.type == KeyEventType.KeyDown) {
                                        val cols = gridColumns.coerceAtLeast(1)
                                        val canMoveUp = if (state.kind == LauncherKind.Grid) {
                                            selectedIndex >= cols
                                        } else {
                                            selectedIndex > 0
                                        }
                                        if (canMoveUp) {
                                            if (state.kind == LauncherKind.Grid) moveGridVertical(-1, requestFocus = true)
                                            else moveSelection(-1, requestFocus = true)
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                Key.DirectionLeft -> {
                                    if (event.type == KeyEventType.KeyDown &&
                                        query.isEmpty() &&
                                        state.kind == LauncherKind.Grid &&
                                        results.isNotEmpty()
                                    ) {
                                        moveSelection(-1, requestFocus = true)
                                    } else {
                                        false
                                    }
                                }
                                Key.DirectionRight -> {
                                    if (event.type == KeyEventType.KeyDown &&
                                        query.isEmpty() &&
                                        state.kind == LauncherKind.Grid &&
                                        results.isNotEmpty()
                                    ) {
                                        moveSelection(1, requestFocus = true)
                                    } else {
                                        false
                                    }
                                }
                                Key.Tab -> {
                                    if (!event.isCtrlPressed && event.type == KeyEventType.KeyDown) {
                                        focusManager.moveFocus(
                                            if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next,
                                        )
                                        true
                                    } else {
                                        false
                                    }
                                }
                                else -> false
                            }
                        },
                )
                TooltipIconButton(Res.drawable.ic_close, "Close launcher", onDismiss)
                actions()
            }
        }

        // Horizontal Android App Drawer Category FilterChip Bar
        if (availableCategories.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(top = 8.dp, bottom = 2.dp)
                    .testTag("launcher-category-bar"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                availableCategories.forEach { category ->
                    key(category) {
                        FilterChip(
                            selected = effectiveCategory == category,
                            onClick = { selectedCategory = category },
                            label = { Text(category.label, style = MaterialTheme.typography.labelMedium) },
                            modifier = Modifier
                                .testTag("category-chip-${category.name}")
                                .onFocusChanged { if (it.isFocused) focusedResultAppId = null },
                        )
                    }
                }
            }
        }

        // Android Pixel-style Pinned Apps Dock Card
        val pinnedFadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
        val pinnedExpandSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
        val pinnedShrinkSpec = MaterialTheme.motionScheme.fastEffectsSpec<IntSize>()
        AnimatedVisibility(
            visible = query.isBlank() && effectiveCategory == AppCategory.All && visiblePins.isNotEmpty() && state.showPinned,
            enter = fadeIn(pinnedFadeSpec) + expandVertically(pinnedExpandSpec),
            exit = fadeOut(pinnedFadeSpec) + shrinkVertically(pinnedShrinkSpec),
        ) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionTitle("Pinned")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        visiblePins.forEach { app ->
                            key(app.id) {
                                val menuKey = "pin:${app.id}"
                                AppButton(
                                    app = app,
                                    loader = iconLoader,
                                    iconSize = AppChipIconSize,
                                    showLabel = false,
                                    selected = false,
                                    pinned = app.id in pinnedIdSet,
                                    onPinned = onPinned,
                                    onUnpinned = onUnpinned,
                                    onMovePinned = onMovePinned,
                                    menuOpen = openMenuKey == menuKey,
                                    onMenuOpenChange = { open -> openMenuKey = if (open) menuKey else null },
                                    onFocused = {
                                        focusedMenuKey = menuKey
                                        focusedResultAppId = null
                                    },
                                    onClick = { onSelect(app) },
                                )
                            }
                        }
                    }
                }
            }
        }

        Box(Modifier.height(10.dp))

        if (results.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val sectionHeading = when {
                    query.isNotBlank() -> "Search results"
                    effectiveCategory != AppCategory.All -> effectiveCategory.label
                    else -> "All apps"
                }
                SectionTitle(sectionHeading)
                Text(
                    text = "${results.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Box(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            val modeFadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
            AnimatedContent(
                targetState = mode,
                transitionSpec = { fadeIn(modeFadeSpec) togetherWith fadeOut(modeFadeSpec) },
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
                label = "launcherMode",
            ) { currentMode ->
                when (currentMode) {
                    "empty" -> Text(
                        "No apps available",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    "none" -> Text(
                        "No matching apps",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LauncherKind.List -> LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (event.key) {
                                    Key.DirectionDown -> moveSelection(1, requestFocus = true)
                                    Key.DirectionUp -> {
                                        if (selectedIndex <= 0) {
                                            runCatching { searchFocusRequester.requestFocus() }
                                            true
                                        } else {
                                            moveSelection(-1, requestFocus = true)
                                        }
                                    }
                                    else -> handleResultTypeToSearch(event)
                                }
                            },
                    ) {
                        lazyItemsIndexed(results, key = { _, app -> app.id }) { _, app ->
                            val menuKey = "grid:${app.id}"
                            val itemRequester = remember(app.id) { FocusRequester() }
                            SideEffect { resultFocusRequesters[app.id] = itemRequester }
                            DisposableEffect(app.id) {
                                onDispose { resultFocusRequesters.remove(app.id) }
                            }
                            Box(Modifier.animateItem()) {
                                AppListRow(
                                    app = app,
                                    loader = iconLoader,
                                    selected = app.id == effectiveSelectedId,
                                    pinned = app.id in pinnedIdSet,
                                    onPinned = onPinned,
                                    onUnpinned = onUnpinned,
                                    onMovePinned = onMovePinned,
                                    menuOpen = openMenuKey == menuKey,
                                    onMenuOpenChange = { open -> openMenuKey = if (open) menuKey else null },
                                    focusRequester = itemRequester,
                                    onFocused = {
                                        selectedAppId = app.id
                                        focusedMenuKey = menuKey
                                        focusedResultAppId = app.id
                                    },
                                    onClick = { onSelect(app) },
                                )
                            }
                        }
                    }
                    else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                        val colsFromWidth = ((maxWidth.value + 4f) / (state.gridMinCellWidthDp + 4f))
                            .toInt()
                            .coerceAtLeast(1)
                        val visible = gridState.layoutInfo.visibleItemsInfo
                        val firstRowY = visible.firstOrNull()?.offset?.y
                        val colsFromLayout = if (firstRowY != null) visible.count { it.offset.y == firstRowY } else 0
                        val liveCols = if (results.size >= colsFromWidth && colsFromLayout > 0) colsFromLayout else colsFromWidth
                        SideEffect {
                            if (gridColumns != liveCols) gridColumns = liveCols
                        }
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(state.gridMinCellWidthDp.dp),
                            state = gridState,
                            contentPadding = PaddingValues(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (event.key) {
                                        Key.DirectionDown -> moveGridVertical(1, requestFocus = true)
                                        Key.DirectionUp -> {
                                            val cols = gridColumns.coerceAtLeast(1)
                                            val base = if (selectedIndex < 0) 0 else selectedIndex
                                            if (base < cols) {
                                                runCatching { searchFocusRequester.requestFocus() }
                                                true
                                            } else {
                                                moveGridVertical(-1, requestFocus = true)
                                            }
                                        }
                                        Key.DirectionLeft -> moveSelection(-1, requestFocus = true)
                                        Key.DirectionRight -> moveSelection(1, requestFocus = true)
                                        else -> handleResultTypeToSearch(event)
                                    }
                                },
                        ) {
                            itemsIndexed(results, key = { _, app -> app.id }) { _, app ->
                                val menuKey = "grid:${app.id}"
                                val itemRequester = remember(app.id) { FocusRequester() }
                                SideEffect { resultFocusRequesters[app.id] = itemRequester }
                                DisposableEffect(app.id) {
                                    onDispose { resultFocusRequesters.remove(app.id) }
                                }
                                Box(Modifier.animateItem()) {
                                    AppButton(
                                        app = app,
                                        loader = iconLoader,
                                        iconSize = AppGridIconSize,
                                        showLabel = true,
                                        selected = app.id == effectiveSelectedId,
                                        pinned = app.id in pinnedIdSet,
                                        onPinned = onPinned,
                                        onUnpinned = onUnpinned,
                                        onMovePinned = onMovePinned,
                                        menuOpen = openMenuKey == menuKey,
                                        onMenuOpenChange = { open -> openMenuKey = if (open) menuKey else null },
                                        focusRequester = itemRequester,
                                        onFocused = {
                                            selectedAppId = app.id
                                            focusedMenuKey = menuKey
                                            focusedResultAppId = app.id
                                        },
                                        onClick = { onSelect(app) },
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

/**
 * App icon (and label in the grid); click selects, long-press or right-click opens the pin menu
 * when the host supplied any applicable action. Hover scaling is animated (120ms) in the
 * graphics layer only.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AppButton(
    app: DesktopApp,
    loader: AppIconLoader?,
    iconSize: Dp,
    showLabel: Boolean,
    pinned: Boolean,
    selected: Boolean = false,
    onPinned: ((DesktopApp) -> Unit)? = null,
    onUnpinned: ((DesktopApp) -> Unit)? = null,
    onMovePinned: ((DesktopApp, Int) -> Unit)? = null,
    menuOpen: Boolean = false,
    onMenuOpenChange: (Boolean) -> Unit = {},
    focusRequester: FocusRequester = remember { FocusRequester() },
    onFocused: () -> Unit = {},
    onClick: () -> Unit,
) {
    val hasMenu = if (pinned) onUnpinned != null || onMovePinned != null else onPinned != null
    val hoverInteraction = remember { MutableInteractionSource() }
    val isHovered by hoverInteraction.collectIsHoveredAsState()
    val hoverScale by animateFloatAsState(
        targetValue = if (isHovered) 1.05f else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "appButtonHoverScale",
    )
    val bgColor by animateColorAsState(
        targetValue = when {
            selected -> MaterialTheme.colorScheme.secondaryContainer
            isHovered -> MaterialTheme.colorScheme.surfaceContainerHigh
            else -> Color.Transparent
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "appButtonBg",
    )
    Box {
        val button = @Composable {
            val latestOnMenuOpenChange by rememberUpdatedState(onMenuOpenChange)
            val secondaryClickModifier = if (hasMenu) {
                Modifier.pointerInput(app.id, pinned) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                                event.changes.forEach { it.consume() }
                                latestOnMenuOpenChange(true)
                            }
                        }
                    }
                }
            } else {
                Modifier
            }
            val clickModifier = if (hasMenu) {
                Modifier.combinedClickable(
                    role = Role.Button,
                    onLongClickLabel = "Open app menu",
                    onLongClick = { onMenuOpenChange(true) },
                    onClick = onClick,
                )
            } else {
                Modifier.clickable(role = Role.Button, onClick = onClick)
            }
            val appShape = MaterialTheme.shapes.large
            Column(
                Modifier
                    .clip(appShape)
                    .hoverable(hoverInteraction)
                    .graphicsLayer {
                        scaleX = hoverScale
                        scaleY = hoverScale
                    }
                    .then(secondaryClickModifier)
                    .focusRequester(focusRequester)
                    .shellFocusHighlight(shape = appShape)
                    .onFocusChanged { state ->
                        if (state.isFocused) onFocused()
                    }
                    .then(clickModifier)
                    .background(bgColor, appShape)
                    .then(
                        if (showLabel) {
                            Modifier.fillMaxWidth().padding(vertical = 8.dp)
                        } else {
                            Modifier.padding(4.dp).semantics(mergeDescendants = true) {
                                contentDescription = app.name
                            }
                        },
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.clearAndSetSemantics {}) {
                    AppIcon(app, loader, iconSize)
                }
                if (showLabel) {
                    Text(
                        app.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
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
        if (hasMenu) {
            val menuFocusRequester = remember { FocusRequester() }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { onMenuOpenChange(false) },
                modifier = Modifier
                    .focusRequester(menuFocusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                            onMenuOpenChange(false)
                            true
                        } else {
                            false
                        }
                    },
            ) {
                LaunchedEffect(Unit) {
                    runCatching { menuFocusRequester.requestFocus() }
                }
                if (!pinned) {
                    if (onPinned != null) {
                        DropdownMenuItem(
                            text = { Text("Pin") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_keep, null) },
                            onClick = {
                                onPinned(app)
                                onMenuOpenChange(false)
                            },
                        )
                    }
                } else {
                    if (onUnpinned != null) {
                        DropdownMenuItem(
                            text = { Text("Unpin") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_keep_off, null) },
                            onClick = {
                                onUnpinned(app)
                                onMenuOpenChange(false)
                            },
                        )
                    }
                    if (onMovePinned != null) {
                        DropdownMenuItem(
                            text = { Text("Move left") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_chevron_left, null) },
                            onClick = {
                                onMovePinned(app, -1)
                                onMenuOpenChange(false)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Move right") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_chevron_right, null) },
                            onClick = {
                                onMovePinned(app, 1)
                                onMenuOpenChange(false)
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AppListRow(
    app: DesktopApp,
    loader: AppIconLoader?,
    pinned: Boolean,
    selected: Boolean = false,
    onPinned: ((DesktopApp) -> Unit)? = null,
    onUnpinned: ((DesktopApp) -> Unit)? = null,
    onMovePinned: ((DesktopApp, Int) -> Unit)? = null,
    menuOpen: Boolean = false,
    onMenuOpenChange: (Boolean) -> Unit = {},
    focusRequester: FocusRequester = remember { FocusRequester() },
    onFocused: () -> Unit = {},
    onClick: () -> Unit,
) {
    val hasMenu = if (pinned) onUnpinned != null || onMovePinned != null else onPinned != null
    val hoverInteraction = remember { MutableInteractionSource() }
    val isHovered by hoverInteraction.collectIsHoveredAsState()
    val effectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Color>()
    val bgColor by animateColorAsState(
        targetValue = when {
            selected -> MaterialTheme.colorScheme.secondaryContainer
            isHovered -> MaterialTheme.colorScheme.surfaceContainerHigh
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        animationSpec = effectsSpec,
        label = "appListRowBg",
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
        animationSpec = effectsSpec,
        label = "appListRowFg",
    )
    val subtitleColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = effectsSpec,
        label = "appListRowSub",
    )
    Box {
        val latestOnMenuOpenChange by rememberUpdatedState(onMenuOpenChange)
        val secondaryClickModifier = if (hasMenu) {
            Modifier.pointerInput(app.id, pinned) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                            event.changes.forEach { it.consume() }
                            latestOnMenuOpenChange(true)
                        }
                    }
                }
            }
        } else {
            Modifier
        }
        val clickModifier = if (hasMenu) {
            Modifier.combinedClickable(
                role = Role.Button,
                onLongClickLabel = "Open app menu",
                onLongClick = { onMenuOpenChange(true) },
                onClick = onClick,
            )
        } else {
            Modifier.clickable(role = Role.Button, onClick = onClick)
        }
        val rowShape = MaterialTheme.shapes.large
        Row(
            Modifier
                .fillMaxWidth()
                .clip(rowShape)
                .background(bgColor, rowShape)
                .hoverable(hoverInteraction)
                .then(secondaryClickModifier)
                .focusRequester(focusRequester)
                .shellFocusHighlight(shape = rowShape)
                .onFocusChanged { state -> if (state.isFocused) onFocused() }
                .then(clickModifier)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.clearAndSetSemantics {}) {
                AppIcon(app, loader, 42.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    app.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = app.comment?.takeIf { it.isNotBlank() }
                    ?: app.genericName?.takeIf { it.isNotBlank() }
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = subtitleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (pinned) {
                ShellIcon(
                    Res.drawable.ic_keep,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = subtitleColor,
                )
            }
        }
        if (hasMenu) {
            val menuFocusRequester = remember { FocusRequester() }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { onMenuOpenChange(false) },
                modifier = Modifier
                    .focusRequester(menuFocusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                            onMenuOpenChange(false)
                            true
                        } else {
                            false
                        }
                    },
            ) {
                LaunchedEffect(Unit) {
                    runCatching { menuFocusRequester.requestFocus() }
                }
                if (!pinned) {
                    if (onPinned != null) {
                        DropdownMenuItem(
                            text = { Text("Pin") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_keep, null) },
                            onClick = {
                                onPinned(app)
                                onMenuOpenChange(false)
                            },
                        )
                    }
                } else {
                    if (onUnpinned != null) {
                        DropdownMenuItem(
                            text = { Text("Unpin") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_keep_off, null) },
                            onClick = {
                                onUnpinned(app)
                                onMenuOpenChange(false)
                            },
                        )
                    }
                    if (onMovePinned != null) {
                        DropdownMenuItem(
                            text = { Text("Move left") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_chevron_left, null) },
                            onClick = {
                                onMovePinned(app, -1)
                                onMenuOpenChange(false)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Move right") },
                            leadingIcon = { ShellIcon(Res.drawable.ic_chevron_right, null) },
                            onClick = {
                                onMovePinned(app, 1)
                                onMenuOpenChange(false)
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Android adaptive-icon style squircle container at [size]; renders loaded icon inside a unified
 * rounded-square tonal pad or falls back to [AppIconFallback].
 */
@Composable
internal fun AppIcon(app: DesktopApp, loader: AppIconLoader?, size: Dp) {
    val outputScale = LocalOutputScale.current
    val px = kotlin.math.ceil(with(LocalDensity.current) { size.toPx() } * outputScale).toInt().coerceAtLeast(16)
    val bitmap by produceState<ImageBitmap?>(null, app.icon, px, loader) {
        val icon = app.icon
        value = if (icon == null || loader == null) null else withContext(Dispatchers.IO) { loader.load(icon, px) }
    }
    val image = bitmap
    val corner = (size.value * 0.30f).dp
    if (image != null) {
        Box(
            Modifier
                .size(size)
                .clip(RoundedCornerShape(corner))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Image(BitmapPainter(image), contentDescription = app.name, modifier = Modifier.fillMaxSize())
        }
    } else {
        AppIconFallback(app.name, size)
    }
}

/** Tonal squircle badge with a name's initial, used before an icon loads and when the app is gone. */
@Composable
internal fun AppIconFallback(name: String, size: Dp) {
    val corner = (size.value * 0.30f).dp
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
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

package uk.yurin.kons.shell.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import uk.yurin.kons.applet.AppletGridItem
import uk.yurin.kons.applet.AppletGridScope
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.LocalAppletTileExpanded
import uk.yurin.kons.applet.createAppletGridItem
import uk.yurin.kons.applet.rememberAppletTileScope
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_expand_less
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.interaction.shellInputGate

internal data class ResolvedGridCell(
    val id: String,
    val applet: AppletSpec<*>,
    val item: AppletGridItem,
    val spanCols: Int,
    val isLegacyFull: Boolean,
)

private data class PlacedGridCell(
    val cell: ResolvedGridCell,
    val rowIndex: Int,
    val colStart: Int,
)

private data class GridRow(
    val index: Int,
    val cells: List<PlacedGridCell>,
    val usedCols: Int,
)

internal fun globalGridCellId(appletId: String, itemKey: String): String = "$appletId/$itemKey"

internal fun resolveAppletGridCells(
    applets: AppletHost,
    drawerApplets: List<AppletSpec<*>>,
    columns: Int,
): List<ResolvedGridCell> = buildList {
    drawerApplets.forEach { spec ->
        if (spec.hasGrid) {
            applets.contributeGrid(
                spec = spec,
                scope = object : AppletGridScope {
                    override val columns: Int = columns
                    override fun item(
                        key: String,
                        span: AppletTileSpan,
                        expandable: Boolean,
                        detail: (@Composable ShellScope.(Modifier) -> Unit)?,
                        content: @Composable uk.yurin.kons.applet.AppletTileScope.(Modifier) -> Unit,
                    ) {
                        val gridItem = createAppletGridItem(key, span, expandable, detail, content)
                        val spanCols = if (columns <= 1 || span == AppletTileSpan.Full) columns else 1
                        add(
                            ResolvedGridCell(
                                id = globalGridCellId(spec.id, key),
                                applet = spec,
                                item = gridItem,
                                spanCols = spanCols,
                                isLegacyFull = false,
                            ),
                        )
                    }
                },
            )
        } else {
            val legacyItem = createAppletGridItem(
                key = "default",
                span = AppletTileSpan.Full,
                expandable = true,
                detail = null,
                content = { _ -> },
            )
            add(
                ResolvedGridCell(
                    id = globalGridCellId(spec.id, "default"),
                    applet = spec,
                    item = legacyItem,
                    spanCols = columns,
                    isLegacyFull = true,
                ),
            )
        }
    }
}

private fun packGridRows(cells: List<ResolvedGridCell>, columns: Int): List<GridRow> {
    if (cells.isEmpty()) return emptyList()
    val rows = mutableListOf<GridRow>()
    var current = mutableListOf<PlacedGridCell>()
    var used = 0
    var rowIndex = 0
    for (cell in cells) {
        val span = cell.spanCols.coerceIn(1, columns)
        if (used + span > columns && current.isNotEmpty()) {
            rows += GridRow(rowIndex, current.toList(), used)
            rowIndex++
            current = mutableListOf()
            used = 0
        }
        current += PlacedGridCell(cell, rowIndex, colStart = used)
        used += span
    }
    if (current.isNotEmpty()) {
        rows += GridRow(rowIndex, current.toList(), used)
    }
    return rows
}

/**
 * 2-column (or 1-column when narrow) quick-control grid driven by [AppletGridScope],
 * morphing each expanded row smoothly in place into [AppletControlCard] with Material Expressive
 * spatial transitions and 2D directional keyboard navigation with focus restoration.
 */
@Composable
internal fun ControlGrid(
    applets: AppletHost,
    drawerApplets: List<AppletSpec<*>>,
    expandedCellId: String?,
    onExpandedCellChange: (String?) -> Unit,
    controlsActive: Boolean,
    initialFocusToken: Int = 0,
    modifier: Modifier = Modifier,
) {
    val shellScope = LocalShellScope.current
    val cellFocusRequesters = remember { mutableStateMapOf<String, FocusRequester>() }
    val cellBringIntoViews = remember { mutableStateMapOf<String, BringIntoViewRequester>() }
    var lastExpandedCellId by remember { mutableStateOf<String?>(null) }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = if (maxWidth < 300.dp) 1 else 2
        val cells = resolveAppletGridCells(applets, drawerApplets, columns)
        val rows = remember(cells, columns) { packGridRows(cells, columns) }
        val validIds = remember(cells) { cells.mapTo(HashSet()) { it.id } }

        LaunchedEffect(expandedCellId, validIds) {
            if (expandedCellId != null && expandedCellId !in validIds) {
                onExpandedCellChange(null)
            }
        }

        LaunchedEffect(expandedCellId, controlsActive) {
            val previous = lastExpandedCellId
            lastExpandedCellId = expandedCellId
            if (controlsActive && previous != null && expandedCellId == null && previous in validIds) {
                withFrameNanos { }
                cellFocusRequesters[previous]?.let { runCatching { it.requestFocus() } }
                withFrameNanos { }
                cellFocusRequesters[previous]?.let { runCatching { it.requestFocus() } }
            }
        }

        LaunchedEffect(initialFocusToken, controlsActive) {
            if (!controlsActive || initialFocusToken == 0) return@LaunchedEffect
            val firstFocusableId = cells.firstOrNull { !it.applet.preservesEditorFocus }?.id ?: return@LaunchedEffect
            if (expandedCellId == null) {
                withFrameNanos { }
                cellFocusRequesters[firstFocusableId]?.let { runCatching { it.requestFocus() } }
            }
        }

        fun moveFocusToCell(targetId: String) {
            cellFocusRequesters[targetId]?.let { runCatching { it.requestFocus() } }
        }

        fun findVerticalNeighbor(from: PlacedGridCell, rowDelta: Int): String? {
            val targetRow = rows.getOrNull(from.rowIndex + rowDelta) ?: return null
            val targetCenter = from.colStart + from.cell.spanCols * 0.5f
            return targetRow.cells.minByOrNull { candidate ->
                val center = candidate.colStart + candidate.cell.spanCols * 0.5f
                abs(center - targetCenter)
            }?.cell?.id
        }

        fun handleGridArrow(from: PlacedGridCell, key: Key): Boolean {
            val row = rows.getOrNull(from.rowIndex) ?: return false
            val indexInRow = row.cells.indexOfFirst { it.cell.id == from.cell.id }
            val targetId = when (key) {
                Key.DirectionLeft -> when {
                    indexInRow > 0 -> row.cells[indexInRow - 1].cell.id
                    from.rowIndex > 0 -> rows[from.rowIndex - 1].cells.lastOrNull()?.cell?.id
                    else -> null
                }
                Key.DirectionRight -> when {
                    indexInRow >= 0 && indexInRow < row.cells.lastIndex -> row.cells[indexInRow + 1].cell.id
                    from.rowIndex < rows.lastIndex -> rows[from.rowIndex + 1].cells.firstOrNull()?.cell?.id
                    else -> null
                }
                Key.DirectionUp -> findVerticalNeighbor(from, -1)
                Key.DirectionDown -> findVerticalNeighbor(from, 1)
                else -> null
            } ?: return false
            moveFocusToCell(targetId)
            return true
        }

        val sizeSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
        val scaleSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
        val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("control-center-quick-controls"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            rows.forEach { row ->
                key(row.index) {
                    val rowExpandedCell = row.cells
                        .firstOrNull { !it.cell.isLegacyFull && it.cell.id == expandedCellId }
                        ?.cell
                    val hasExpandableGridCells = row.cells.any { !it.cell.isLegacyFull && it.cell.item.expandable }

                    if (hasExpandableGridCells) {
                        val rowTransition = updateTransition(rowExpandedCell, label = "controlGridRowMorph")
                        rowTransition.AnimatedContent(
                            modifier = Modifier.fillMaxWidth(),
                            contentKey = { it?.id ?: "collapsed" },
                            transitionSpec = {
                                ContentTransform(
                                    targetContentEnter = fadeIn(effectsSpec) + scaleIn(scaleSpec, initialScale = 0.96f),
                                    initialContentExit = fadeOut(effectsSpec) + scaleOut(scaleSpec, targetScale = 0.96f),
                                    sizeTransform = SizeTransform(clip = true) { _, _ -> sizeSpec },
                                )
                            },
                        ) { targetExpanded ->
                            if (targetExpanded == null) {
                                CollapsedGridRow(
                                    row = row,
                                    columns = columns,
                                    applets = applets,
                                    shellScope = shellScope,
                                    expandedCellId = expandedCellId,
                                    onExpandedCellChange = onExpandedCellChange,
                                    controlsActive = controlsActive,
                                    cellFocusRequesters = cellFocusRequesters,
                                    cellBringIntoViews = cellBringIntoViews,
                                    onArrowKey = ::handleGridArrow,
                                )
                            } else {
                                val currentDetail = controlsActive && rowExpandedCell?.id == targetExpanded.id
                                var broughtIntoView by remember(targetExpanded.id) { mutableStateOf(false) }
                                val bringIntoView = remember(targetExpanded.id) { BringIntoViewRequester() }
                                val detailFocusRequester = remember(targetExpanded.id) { FocusRequester() }

                                LaunchedEffect(targetExpanded.id, currentDetail) {
                                    broughtIntoView = false
                                    if (!currentDetail) return@LaunchedEffect
                                    if (!targetExpanded.applet.preservesEditorFocus) {
                                        withFrameNanos { }
                                        runCatching { detailFocusRequester.requestFocus() }
                                    }
                                    snapshotFlow {
                                        !rowTransition.isRunning &&
                                            rowTransition.currentState?.id == targetExpanded.id &&
                                            rowTransition.targetState?.id == targetExpanded.id
                                    }.first { it }
                                    withFrameNanos { }
                                    bringIntoView.bringIntoView()
                                    if (!targetExpanded.applet.preservesEditorFocus) {
                                        runCatching { detailFocusRequester.requestFocus() }
                                    }
                                    broughtIntoView = true
                                }

                                AppletControlCard(
                                    applets = applets,
                                    kind = targetExpanded.applet,
                                    detailRenderer = targetExpanded.item.detail,
                                    fillBody = !targetExpanded.applet.wrapPopoverHeight,
                                    maxBodyHeight = if (targetExpanded.applet.wrapPopoverHeight) {
                                        maxOf(targetExpanded.applet.popoverHeight, 320.dp).coerceAtMost(480.dp)
                                    } else {
                                        maxOf(280.dp, targetExpanded.applet.popoverHeight).coerceAtMost(480.dp)
                                    },
                                    onCollapse = { onExpandedCellChange(null) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .bringIntoViewRequester(bringIntoView)
                                        .focusRequester(detailFocusRequester)
                                        .focusable(enabled = !targetExpanded.applet.preservesEditorFocus && currentDetail)
                                        .then(
                                            if (rowExpandedCell?.id == targetExpanded.id) {
                                                Modifier.testTag("applet-detail-${targetExpanded.applet.id}")
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .shellInputGate(currentDetail && broughtIntoView),
                                )
                            }
                        }
                    } else {
                        CollapsedGridRow(
                            row = row,
                            columns = columns,
                            applets = applets,
                            shellScope = shellScope,
                            expandedCellId = expandedCellId,
                            onExpandedCellChange = onExpandedCellChange,
                            controlsActive = controlsActive,
                            cellFocusRequesters = cellFocusRequesters,
                            cellBringIntoViews = cellBringIntoViews,
                            onArrowKey = ::handleGridArrow,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsedGridRow(
    row: GridRow,
    columns: Int,
    applets: AppletHost,
    shellScope: ShellScope,
    expandedCellId: String?,
    onExpandedCellChange: (String?) -> Unit,
    controlsActive: Boolean,
    cellFocusRequesters: MutableMap<String, FocusRequester>,
    cellBringIntoViews: MutableMap<String, BringIntoViewRequester>,
    onArrowKey: (PlacedGridCell, Key) -> Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        row.cells.forEach { placed ->
            val cell = placed.cell
            key(cell.id) {
                val cellRequester = remember(cell.id) { FocusRequester() }
                val cellBringIntoView = remember(cell.id) { BringIntoViewRequester() }
                SideEffect {
                    cellFocusRequesters[cell.id] = cellRequester
                    cellBringIntoViews[cell.id] = cellBringIntoView
                }
                DisposableEffect(cell.id, cellRequester, cellBringIntoView) {
                    onDispose {
                        if (cellFocusRequesters[cell.id] === cellRequester) {
                            cellFocusRequesters.remove(cell.id)
                        }
                        if (cellBringIntoViews[cell.id] === cellBringIntoView) {
                            cellBringIntoViews.remove(cell.id)
                        }
                    }
                }
                val isExpanded = expandedCellId == cell.id
                val focusManager = LocalFocusManager.current
                val intraCellExitTrap = remember(cell.id) { booleanArrayOf(false) }

                Box(
                    modifier = Modifier
                        .weight(cell.spanCols.toFloat())
                        .bringIntoViewRequester(cellBringIntoView)
                        .focusRequester(cellRequester)
                        .focusProperties {
                            onExit = {
                                if (intraCellExitTrap[0]) cancelFocusChange()
                            }
                        }
                        .focusGroup()
                        .onKeyEvent { event ->
                            if (!controlsActive || event.type != KeyEventType.KeyDown) {
                                return@onKeyEvent false
                            }
                            if (row.cells.size == 1 &&
                                (event.key == Key.DirectionLeft || event.key == Key.DirectionRight)
                            ) {
                                val direction = if (event.key == Key.DirectionRight) {
                                    FocusDirection.Next
                                } else {
                                    FocusDirection.Previous
                                }
                                val movedWithinCell = try {
                                    intraCellExitTrap[0] = true
                                    focusManager.moveFocus(direction)
                                } finally {
                                    intraCellExitTrap[0] = false
                                }
                                if (movedWithinCell) {
                                    return@onKeyEvent true
                                }
                            }
                            onArrowKey(placed, event.key)
                        },
                ) {
                    if (cell.isLegacyFull) {
                        var broughtIntoView by remember(cell.id, isExpanded) { mutableStateOf(false) }
                        LaunchedEffect(cell.id, isExpanded, controlsActive) {
                            broughtIntoView = false
                            if (!controlsActive || !isExpanded) return@LaunchedEffect
                            withFrameNanos { }
                            cellBringIntoView.bringIntoView()
                            broughtIntoView = true
                        }
                        AppletControlCard(
                            applets = applets,
                            kind = cell.applet,
                            detailRenderer = cell.item.detail,
                            fillBody = !cell.applet.wrapPopoverHeight,
                            maxBodyHeight = if (isExpanded) {
                                maxOf(220.dp, cell.applet.popoverHeight).coerceAtMost(480.dp)
                            } else {
                                216.dp
                            },
                            onCollapse = if (isExpanded) {
                                { onExpandedCellChange(null) }
                            } else {
                                null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(
                                    if (isExpanded) "applet-detail-${cell.applet.id}" else "applet-control-${cell.applet.id}",
                                )
                                .then(
                                    if (isExpanded) Modifier.shellInputGate(controlsActive && broughtIntoView)
                                    else Modifier,
                                ),
                        )
                    } else {
                        val tileScope = rememberAppletTileScope(
                            shellScope = shellScope,
                            expanded = isExpanded,
                            canExpand = cell.item.expandable,
                            onToggleExpanded = {
                                onExpandedCellChange(if (isExpanded) null else cell.id)
                            },
                        )
                        CompositionLocalProvider(LocalAppletTileExpanded provides isExpanded) {
                            cell.item.content(tileScope, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
        val remainingCols = columns - row.usedCols
        if (remainingCols > 0) {
            Spacer(Modifier.weight(remainingCols.toFloat()))
        }
    }
}

@Composable
internal fun AppletControlCard(
    applets: AppletHost,
    kind: AppletSpec<*>,
    maxBodyHeight: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    detailRenderer: (@Composable ShellScope.(Modifier) -> Unit)? = null,
    fillBody: Boolean = true,
    onCollapse: (() -> Unit)? = null,
) {
    val shellScope = LocalShellScope.current
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.largeIncreased,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = kind.label,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onCollapse != null) {
                    TooltipIconButton(
                        icon = Res.drawable.ic_expand_less,
                        label = "Collapse ${kind.label}",
                        onClick = onCollapse,
                        modifier = Modifier.size(40.dp),
                        iconSize = 20.dp,
                    )
                }
            }
            val bodyModifier = if (fillBody) {
                Modifier.fillMaxWidth().height(maxBodyHeight)
            } else {
                Modifier.fillMaxWidth().heightIn(max = maxBodyHeight)
            }
            Box(bodyModifier) {
                val contentMod = if (fillBody) Modifier.fillMaxSize() else Modifier.fillMaxWidth()
                if (detailRenderer != null) {
                    shellScope.detailRenderer(contentMod)
                } else {
                    applets.RenderFull(kind, contentMod)
                }
            }
        }
    }
}

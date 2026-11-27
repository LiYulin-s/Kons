package uk.yurin.kons.shell.chrome

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import uk.yurin.kons.applet.AppletGridScope
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileScope
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.interaction.shellInputGate
import uk.yurin.kons.shell.notification.NotificationCenterSection
import uk.yurin.kons.shell.ui.ControlGrid
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.globalGridCellId
import uk.yurin.kons.shell.ui.keyboardScrollable

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ControlCenter(
    applets: AppletHost,
    notifications: NotificationHost?,
    iconLoader: AppIconLoader?,
    modifier: Modifier = Modifier,
    controlsExpansion: Float = 1f,
    controlsInteractive: Boolean = true,
    onExpandControls: () -> Unit = {},
) {
    val expansion = controlsExpansion.coerceIn(0f, 1f)
    val fullControlsReady = controlsInteractive && expansion == 1f
    val compactControlsReady = expansion == 0f
    val drawerApplets = applets.drawerApplets
    var expandedCellId by remember(applets) { mutableStateOf<String?>(null) }
    LaunchedEffect(expandedCellId, drawerApplets) {
        val current = expandedCellId ?: return@LaunchedEffect
        if (drawerApplets.none { current.startsWith("${it.id}/") }) {
            expandedCellId = null
        }
    }
    var wasFullControlsReady by remember { mutableStateOf(fullControlsReady) }
    var wasAboveNotifications by remember { mutableStateOf(expansion > 0f) }
    LaunchedEffect(fullControlsReady, compactControlsReady) {
        // Spring overshoot is not a collapse command. Clear when leaving a settled
        // Controls stage, or when a reversed opening actually returns to Notifications.
        if ((wasFullControlsReady && !fullControlsReady) ||
            (wasAboveNotifications && compactControlsReady)
        ) expandedCellId = null
        wasFullControlsReady = fullControlsReady
        wasAboveNotifications = !compactControlsReady
    }

    var notificationsScrollOffset by rememberSaveable { mutableIntStateOf(0) }
    var controlsScrollOffset by rememberSaveable { mutableIntStateOf(0) }
    // Persist the stages, not the transient viewport shared by both. NavDisplay may
    // recreate this root after Settings while a different stage is being opened.
    val scrollState = remember {
        ScrollState(if (compactControlsReady) notificationsScrollOffset else controlsScrollOffset)
    }
    val scrollStage = when {
        compactControlsReady -> ShadeStage.Notifications
        fullControlsReady -> ShadeStage.Controls
        else -> null
    }
    var restoredScrollStage by remember { mutableStateOf(scrollStage) }
    LaunchedEffect(scrollStage) {
        if (scrollStage == null) {
            restoredScrollStage = null
            return@LaunchedEffect
        }
        if (restoredScrollStage != scrollStage) {
            restoredScrollStage = null
            val savedOffset = when (scrollStage) {
                ShadeStage.Notifications -> notificationsScrollOffset
                else -> controlsScrollOffset
            }
            // The endpoint's measured content/viewport must own the scroll range first.
            withFrameNanos { }
            scrollState.scrollTo(savedOffset)
        }
        restoredScrollStage = scrollStage
        snapshotFlow { scrollState.value }.collect { offset ->
            when (scrollStage) {
                ShadeStage.Notifications -> notificationsScrollOffset = offset
                else -> controlsScrollOffset = offset
            }
        }
    }
    val fullControlsActive = fullControlsReady && restoredScrollStage == ShadeStage.Controls
    val coroutineScope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    var initialFocusToken by remember { mutableIntStateOf(0) }
    LaunchedEffect(fullControlsActive) {
        if (fullControlsActive) {
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
            initialFocusToken++
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (fullControlsActive && event.type == KeyEventType.KeyDown &&
                    event.key == Key.Escape && expandedCellId != null
                ) {
                    expandedCellId = null
                    true
                } else {
                    false
                }
            }
            .focusRequester(focusRequester)
            .focusable(enabled = fullControlsActive)
            .keyboardScrollable(scrollState, coroutineScope)
            .verticalScroll(scrollState)
            .padding(16.dp),
    ) {
        val compactExpansion = 1f - expansion
        if (compactExpansion > 0f) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds()
                    .layout { measurable, constraints ->
                        val content = measurable.measure(constraints)
                        layout(
                            content.width,
                            (content.height * compactExpansion).roundToInt(),
                        ) {
                            content.place(0, 0)
                        }
                    }
                    .height(48.dp)
                    .graphicsLayer { alpha = compactExpansion }
                    .shellInputGate(compactControlsReady)
                    .testTag("notification-shade-compact-controls"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(minOf(2, drawerApplets.size)) { index ->
                        val kind = drawerApplets[index]
                        key(kind.id) {
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                // Keep plugin icon content behind the Material hit target:
                                // compact renderers cannot turn this entry into a quick action.
                                Box(Modifier.size(24.dp).shellInputGate(false)) {
                                    applets.RenderCompact(kind, Modifier.fillMaxSize())
                                }
                                val tooltipLabel = "Open ${kind.label} controls"
                                TooltipBox(
                                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                                        TooltipAnchorPosition.Below,
                                    ),
                                    tooltip = { PlainTooltip { Text(tooltipLabel) } },
                                    state = rememberTooltipState(),
                                ) {
                                    IconButton(
                                        onClick = {
                                            expandedCellId = firstExpandableCellId(applets, kind)
                                            onExpandControls()
                                        },
                                        enabled = compactControlsReady,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .semantics {
                                                contentDescription = tooltipLabel
                                            },
                                    ) {}
                                }
                            }
                        }
                    }
                }
                TooltipIconButton(
                    icon = Res.drawable.ic_expand_more,
                    label = "Expand controls",
                    onClick = onExpandControls,
                    enabled = compactControlsReady,
                    modifier = Modifier.size(48.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp * compactExpansion)
                .clipToBounds()
                .layout { measurable, constraints ->
                    val content = measurable.measure(constraints.copy(minHeight = 0))
                    layout(content.width, (content.height * expansion).roundToInt()) {
                        content.place(0, 0)
                    }
                }
                .graphicsLayer { alpha = expansion }
                .shellInputGate(fullControlsActive),
        ) {
            if (drawerApplets.isEmpty()) {
                Text(
                    text = "No controls enabled",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                ControlGrid(
                    applets = applets,
                    drawerApplets = drawerApplets,
                    expandedCellId = expandedCellId,
                    onExpandedCellChange = { expandedCellId = it },
                    controlsActive = fullControlsActive,
                    initialFocusToken = initialFocusToken,
                )
            }
        }

        if (notifications != null) {
            NotificationCenterSection(
                host = notifications,
                iconLoader = iconLoader,
                showSectionTitle = expansion > 0.5f,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

private fun firstExpandableCellId(applets: AppletHost, spec: AppletSpec<*>): String {
    if (!spec.hasGrid) return globalGridCellId(spec.id, "default")
    var firstKey: String? = null
    var firstExpandableKey: String? = null
    applets.contributeGrid(
        spec = spec,
        scope = object : AppletGridScope {
            override val columns: Int = 2
            override fun item(
                key: String,
                span: AppletTileSpan,
                expandable: Boolean,
                detail: (@Composable ShellScope.(Modifier) -> Unit)?,
                content: @Composable AppletTileScope.(Modifier) -> Unit,
            ) {
                if (firstKey == null) firstKey = key
                if (expandable && firstExpandableKey == null) firstExpandableKey = key
            }
        },
    )
    return globalGridCellId(spec.id, firstExpandableKey ?: firstKey ?: "default")
}

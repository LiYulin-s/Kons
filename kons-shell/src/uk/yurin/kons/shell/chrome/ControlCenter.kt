package uk.yurin.kons.shell.chrome

import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.resources.ic_expand_less
import uk.yurin.kons.resources.ic_notifications
import uk.yurin.kons.resources.ic_notifications_off
import uk.yurin.kons.shell.interaction.shellInputGate
import uk.yurin.kons.shell.notification.NotificationCenterSection
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.TooltipIconToggleButton

@OptIn(ExperimentalLayoutApi::class)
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
    var expandedAppletId by remember(applets) { mutableStateOf<String?>(null) }
    val expandedKind = drawerApplets.firstOrNull { it.id == expandedAppletId }
    val visibleDetailId = expandedKind?.id
    LaunchedEffect(expandedAppletId, visibleDetailId) {
        if (expandedAppletId != null && visibleDetailId == null) expandedAppletId = null
    }
    var wasFullControlsReady by remember { mutableStateOf(fullControlsReady) }
    var wasAboveNotifications by remember { mutableStateOf(expansion > 0f) }
    LaunchedEffect(fullControlsReady, compactControlsReady) {
        // Spring overshoot is not a collapse command. Clear when leaving a settled
        // Controls stage, or when a reversed opening actually returns to Notifications.
        if ((wasFullControlsReady && !fullControlsReady) ||
            (wasAboveNotifications && compactControlsReady)
        ) expandedAppletId = null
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

    val detailTransition = updateTransition(visibleDetailId, label = "controlCenterDetail")
    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(fullControlsActive, visibleDetailId) {
        if (fullControlsActive) {
            withFrameNanos { }
            focusRequester.requestFocus()
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (fullControlsActive && event.type == KeyEventType.KeyDown &&
                    event.key == Key.Escape && visibleDetailId != null
                ) {
                    expandedAppletId = null
                    true
                } else {
                    false
                }
            }
            .focusRequester(focusRequester)
            .focusable(enabled = fullControlsActive)
            .verticalScroll(scrollState)
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("notification-shade-compact-controls"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (notifications != null) {
                TooltipIconToggleButton(
                    icon = if (notifications.doNotDisturb) {
                        Res.drawable.ic_notifications_off
                    } else {
                        Res.drawable.ic_notifications
                    },
                    label = "Do not disturb",
                    checked = notifications.doNotDisturb,
                    onCheckedChange = notifications::setDoNotDisturb,
                    modifier = Modifier.size(48.dp).testTag("dnd-toggle"),
                )
            }
            Box(Modifier.weight(1f)) {
                if (expansion < 1f) {
                    val compactExpansion = 1f - expansion
                    Row(
                        modifier = Modifier
                            .clipToBounds()
                            .layout { measurable, constraints ->
                                val content = measurable.measure(constraints.copy(minWidth = 0))
                                layout(
                                    (content.width * compactExpansion).roundToInt(),
                                    content.height,
                                ) {
                                    content.place(0, 0)
                                }
                            }
                            .graphicsLayer { alpha = compactExpansion }
                            .shellInputGate(compactControlsReady),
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
                                    IconButton(
                                        onClick = {
                                            expandedAppletId = kind.id
                                            onExpandControls()
                                        },
                                        enabled = compactControlsReady,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .semantics {
                                                contentDescription = "Open ${kind.label} controls"
                                            },
                                    ) {}
                                }
                            }
                        }
                    }
                }
            }
            Box(Modifier.size(48.dp)) {
                if (expansion < 1f) {
                    TooltipIconButton(
                        icon = Res.drawable.ic_expand_more,
                        label = "Expand controls",
                        onClick = onExpandControls,
                        enabled = compactControlsReady,
                        modifier = Modifier
                            .size(48.dp)
                            .graphicsLayer { alpha = 1f - expansion }
                            .shellInputGate(compactControlsReady),
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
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
                    modifier = Modifier.padding(top = 12.dp),
                )
            } else {
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    val density = LocalDensity.current
                    val halfWidth = with(density) {
                        ((constraints.maxWidth - 8.dp.roundToPx()).coerceAtLeast(0) / 2).toDp()
                    }
                    val narrow = maxWidth < 300.dp
                    val fullWidth = maxWidth
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().testTag("control-center-quick-controls"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        drawerApplets.forEach { kind ->
                            key(kind.id) {
                                if (kind.hasTile) {
                                    applets.RenderTile(
                                        spec = kind,
                                        onExpand = {
                                            expandedAppletId = if (expandedAppletId == kind.id) null else kind.id
                                        },
                                        modifier = Modifier.width(
                                            if (!narrow && kind.tileSpan == AppletTileSpan.Half) halfWidth else fullWidth,
                                        ),
                                    )
                                } else if (kind.id != visibleDetailId) {
                                    // A legacy full renderer moves into the selected detail card
                                    // rather than appearing twice with duplicate operation nodes.
                                    AppletControlCard(
                                        applets = applets,
                                        kind = kind,
                                        bodyHeight = 216.dp,
                                        modifier = Modifier.width(fullWidth).testTag("applet-control-${kind.id}"),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            detailTransition.AnimatedContent(
                modifier = Modifier.fillMaxWidth(),
                contentKey = { it },
                transitionSpec = {
                    // Visibility owns the height change; a size transform would animate it twice.
                    ContentTransform(
                        targetContentEnter = fadeIn(effectsSpec) + if (initialState == null) {
                            expandVertically(spatialSpec, expandFrom = Alignment.Top)
                        } else {
                            EnterTransition.None
                        },
                        initialContentExit = fadeOut(effectsSpec) + if (targetState == null) {
                            shrinkVertically(spatialSpec, shrinkTowards = Alignment.Top)
                        } else {
                            ExitTransition.None
                        },
                        sizeTransform = null,
                    )
                },
            ) { detailId ->
                val kind = applets.registeredApplets.firstOrNull { it.id == detailId }
                if (kind != null) {
                    val currentDetail = fullControlsActive && detailId == visibleDetailId
                    var broughtIntoView by remember(kind.id) { mutableStateOf(false) }
                    val bringIntoView = remember(kind.id) { BringIntoViewRequester() }
                    LaunchedEffect(kind.id, currentDetail) {
                        broughtIntoView = false
                        if (!currentDetail) return@LaunchedEffect
                        snapshotFlow {
                            !detailTransition.isRunning &&
                                detailTransition.currentState == kind.id &&
                                detailTransition.targetState == kind.id
                        }.first { it }
                        withFrameNanos { }
                        bringIntoView.bringIntoView()
                        broughtIntoView = true
                    }
                    Box(Modifier.padding(top = 12.dp)) {
                        AppletControlCard(
                            applets = applets,
                            kind = kind,
                            bodyHeight = 280.dp,
                            onCollapse = { expandedAppletId = null },
                            modifier = Modifier
                                .fillMaxWidth()
                                .bringIntoViewRequester(bringIntoView)
                                .testTag("applet-detail-${kind.id}")
                                .shellInputGate(currentDetail && broughtIntoView),
                        )
                    }
                }
            }
        }

        if (notifications != null) {
            NotificationCenterSection(
                host = notifications,
                iconLoader = iconLoader,
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@Composable
private fun AppletControlCard(
    applets: AppletHost,
    kind: AppletSpec<*>,
    bodyHeight: Dp,
    modifier: Modifier = Modifier,
    onCollapse: (() -> Unit)? = null,
) {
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
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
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
                        modifier = Modifier.size(48.dp),
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(bodyHeight)) {
                applets.RenderFull(kind, Modifier.fillMaxSize())
            }
        }
    }
}

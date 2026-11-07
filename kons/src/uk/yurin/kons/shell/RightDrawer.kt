package uk.yurin.kons.shell

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_widgets

private val RightDrawerWidth = 360.dp

/**
 * Right applet host: the selected applet's full view inside a `Box`, with a header that also
 * toggles whether the applet occupies a layout slot. Closed, a right-edge gesture strip and a 5dp
 * pill handle open it; open, a scrim and the close button dismiss it.
 */
@Composable
internal fun RightDrawer(
    open: Boolean,
    applet: Applet?,
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    onLaunch: (DesktopApp) -> Unit,
    onChange: (Applet) -> Unit,
    reduceTransparency: Boolean,
    placedInLayout: Boolean,
    onTogglePlacement: () -> Unit,
    onClose: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragTotal by remember { mutableFloatStateOf(0f) }
    val openThreshold = with(LocalDensity.current) { 32.dp.toPx() }
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (reduceTransparency) 1f else 0.94f

    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        val panelWidth = RightDrawerWidth.coerceAtMost((maxWidth - 24.dp).coerceAtLeast(0.dp))
        val offset by animateDpAsState(
            targetValue = if (open) (-12).dp else panelWidth + 24.dp,
            animationSpec = tween(220),
            label = "rightDrawerOffset",
        )
        if (open) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(interactionSource = scrimInteraction, indication = null, onClick = onClose),
            )
        }
        if (!open) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .width(12.dp)
                    .fillMaxHeight()
                    .onPressDragOrClick(
                        onDragStart = { dragTotal = 0f },
                        onDrag = { _, delta ->
                            dragTotal += delta.x
                            if (dragTotal < -openThreshold) {
                                dragTotal = 0f
                                onOpen()
                            }
                        },
                        onDragEnd = { dragTotal = 0f },
                        onDragCancel = { dragTotal = 0f },
                        onClick = onOpen,
                    ),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(
                    Modifier
                        .size(width = 5.dp, height = 64.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp),
                        ),
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha),
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 4.dp,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(vertical = 12.dp)
                .offset(x = offset)
                .width(panelWidth),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        applet?.label ?: "Applets",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (applet != null) {
                        TooltipIconButton(
                            icon = if (placedInLayout) Res.drawable.ic_close else Res.drawable.ic_widgets,
                            label = if (placedInLayout) "Remove from workspace" else "Place in workspace",
                            onClick = onTogglePlacement,
                        )
                    }
                    TooltipIconButton(Res.drawable.ic_close, "Close", onClose)
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (applet == null) {
                        Text(
                            "No applet",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    } else {
                        applet.FullView(
                            onChange = onChange,
                            catalog = catalog,
                            iconLoader = iconLoader,
                            onLaunch = onLaunch,
                            onDismissLauncher = {},
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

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
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close

private val RightDrawerWidth = 360.dp

/**
 * Right control center with two tabs: **Settings** (theme, wallpaper, palette, gap, exit and every
 * applet's enablement) and **Applets** (the enabled applets themselves, each with a layout
 * placement control).
 *
 * Closed, a right-edge gesture strip and a 5dp pill handle open it; open, a scrim and the close
 * button dismiss it.
 */
@Composable
internal fun RightDrawer(
    open: Boolean,
    tab: Int,
    onTab: (Int) -> Unit,
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    applets: AppletHost,
    onAppletChange: (Applet) -> Unit,
    onAppletConfig: (AppletKind, AppletConfig) -> Unit,
    isPlacedInLayout: (AppletKind) -> Boolean,
    onTogglePlacement: (AppletKind) -> Unit,
    windowGap: Dp,
    onWindowGapChange: (Dp) -> Unit,
    onExit: () -> Unit,
    reduceTransparency: Boolean,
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
                    Text("Control center", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TooltipIconButton(Res.drawable.ic_close, "Close", onClose)
                }
                TabRow(selectedTabIndex = tab.coerceIn(0, 1)) {
                    Tab(selected = tab == 0, onClick = { onTab(0) }, text = { Text("Settings") })
                    Tab(selected = tab == 1, onClick = { onTab(1) }, text = { Text("Applets") })
                }
                when (tab) {
                    1 -> AppletsTab(
                        applets = applets,
                        onAppletChange = onAppletChange,
                        isPlacedInLayout = isPlacedInLayout,
                        onTogglePlacement = onTogglePlacement,
                        modifier = Modifier.weight(1f),
                    )
                    else -> SettingsPanel(
                        settings = settings,
                        onSettingsChange = onSettingsChange,
                        applets = applets,
                        onAppletConfig = onAppletConfig,
                        windowGap = windowGap,
                        onWindowGapChange = onWindowGapChange,
                        onExit = onExit,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

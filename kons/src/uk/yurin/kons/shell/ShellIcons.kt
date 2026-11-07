package uk.yurin.kons.shell

import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.resources.ic_brightness_6
import uk.yurin.kons.resources.ic_dashboard
import uk.yurin.kons.resources.ic_filter_none
import uk.yurin.kons.resources.ic_grid_view
import uk.yurin.kons.resources.ic_palette
import uk.yurin.kons.resources.ic_vertical_split
import uk.yurin.kons.resources.ic_view_week

/** Material Symbols icon from the vendored Compose resources, tinted with the content colour. */
@Composable
internal fun ShellIcon(
    icon: DrawableResource,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    Icon(painterResource(icon), contentDescription, modifier, tint)
}

/** Standard icon button whose label is both its accessibility text and its hover tooltip. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TooltipIconButton(
    icon: DrawableResource,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    iconSize: Dp = 24.dp,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled, modifier = modifier) {
            ShellIcon(icon, label, Modifier.size(iconSize))
        }
    }
}

internal val LayoutKind.icon: DrawableResource
    get() = when (this) {
        LayoutKind.MainSub -> Res.drawable.ic_vertical_split
        LayoutKind.Bsp -> Res.drawable.ic_dashboard
        LayoutKind.Niri -> Res.drawable.ic_view_week
        LayoutKind.Grid -> Res.drawable.ic_grid_view
        LayoutKind.Float -> Res.drawable.ic_filter_none
    }

internal val AppletKind.icon: DrawableResource
    get() = when (this) {
        AppletKind.Theme -> Res.drawable.ic_palette
        AppletKind.Brightness -> Res.drawable.ic_brightness_6
        AppletKind.Apps -> Res.drawable.ic_apps
        AppletKind.Launcher -> Res.drawable.ic_apps
    }

package uk.yurin.kons.shell.layout

import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_dashboard
import uk.yurin.kons.resources.ic_grid_view
import uk.yurin.kons.resources.ic_vertical_split
import uk.yurin.kons.resources.ic_view_week

internal val LayoutKind.icon: DrawableResource
    get() = when (this) {
        LayoutKind.MainSub -> Res.drawable.ic_vertical_split
        LayoutKind.Bsp -> Res.drawable.ic_dashboard
        LayoutKind.Niri -> Res.drawable.ic_view_week
        LayoutKind.Grid -> Res.drawable.ic_grid_view
    }

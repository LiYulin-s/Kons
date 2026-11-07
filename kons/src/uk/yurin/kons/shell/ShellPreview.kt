package uk.yurin.kons.shell

internal enum class ActiveDrawer { None, Left, Top, Right }

/**
 * QA entry points for headed screenshots. The default state is [None]; the
 * environment variable only pre-opens surfaces the user can open by hand.
 */
internal enum class ShellPreview(
    val activeDrawer: ActiveDrawer = ActiveDrawer.None,
    val kind: AppletKind? = null,
    val openFirstWindowMenu: Boolean = false,
) {
    None,
    Windows(activeDrawer = ActiveDrawer.Left),
    Workspaces(activeDrawer = ActiveDrawer.Top),
    Apps(activeDrawer = ActiveDrawer.Right, kind = AppletKind.Apps),
    Theme(activeDrawer = ActiveDrawer.Right, kind = AppletKind.Theme),
    Brightness(activeDrawer = ActiveDrawer.Right, kind = AppletKind.Brightness),
    WindowMenu(openFirstWindowMenu = true);

    companion object {
        fun fromEnvironment(): ShellPreview = when (System.getenv("KONS_SHELL_PREVIEW")) {
            "left", "windows" -> Windows
            "workspaces", "top", "layout" -> Workspaces
            "apps", "launcher" -> Apps
            "theme", "settings" -> Theme
            "applets", "brightness" -> Brightness
            "menu" -> WindowMenu
            else -> None
        }
    }
}

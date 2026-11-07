package uk.yurin.kons.shell

internal enum class ActiveDrawer { None, Left, Top, Right }

/**
 * QA entry points for headed screenshots. The default state is [None]; the
 * environment variable only pre-opens surfaces the user can open by hand.
 */
internal enum class ShellPreview(
    val activeDrawer: ActiveDrawer = ActiveDrawer.None,
    val rightTab: Int = 0,
    val openFirstWindowMenu: Boolean = false,
) {
    None,
    Windows(activeDrawer = ActiveDrawer.Left),
    Workspaces(activeDrawer = ActiveDrawer.Top),
    Settings(activeDrawer = ActiveDrawer.Right, rightTab = 0),
    Applets(activeDrawer = ActiveDrawer.Right, rightTab = 1),
    WindowMenu(openFirstWindowMenu = true);

    companion object {
        fun fromEnvironment(): ShellPreview = when (System.getenv("KONS_SHELL_PREVIEW")) {
            "left", "windows" -> Windows
            "workspaces", "top", "layout" -> Workspaces
            "settings", "theme" -> Settings
            "apps", "launcher", "applets", "brightness" -> Applets
            "menu" -> WindowMenu
            else -> None
        }
    }
}

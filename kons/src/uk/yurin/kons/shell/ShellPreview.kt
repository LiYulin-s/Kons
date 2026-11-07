package uk.yurin.kons.shell

internal enum class ActiveDrawer { None, Left, Top, Right, Bottom }

/**
 * QA entry points for headed screenshots. The default state is [None]; the
 * environment variable only pre-opens surfaces the user can open by hand.
 */
internal enum class ShellPreview(
    val activeDrawer: ActiveDrawer = ActiveDrawer.None,
    val launcherStage: LauncherStage = LauncherStage.Hidden,
    val rightDrawerTab: Int = 0,
    val openFirstWindowMenu: Boolean = false,
) {
    None,
    Windows(activeDrawer = ActiveDrawer.Left),
    Dock(activeDrawer = ActiveDrawer.Bottom, launcherStage = LauncherStage.Dock),
    Launcher(activeDrawer = ActiveDrawer.Bottom, launcherStage = LauncherStage.All),
    DrawerSettings(activeDrawer = ActiveDrawer.Right, rightDrawerTab = 0),
    DrawerApplets(activeDrawer = ActiveDrawer.Right, rightDrawerTab = 1),
    Workspaces(activeDrawer = ActiveDrawer.Top),
    WindowMenu(openFirstWindowMenu = true);

    companion object {
        fun fromEnvironment(): ShellPreview = when (System.getenv("KONS_SHELL_PREVIEW")) {
            "left", "windows" -> Windows
            "dock" -> Dock
            "launcher", "apps" -> Launcher
            "drawer", "settings" -> DrawerSettings
            "applets" -> DrawerApplets
            "workspaces", "top", "layout" -> Workspaces
            "menu" -> WindowMenu
            else -> None
        }
    }
}

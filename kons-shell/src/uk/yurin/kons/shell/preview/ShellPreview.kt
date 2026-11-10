package uk.yurin.kons.shell.preview

import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.ShadeStage

/**
 * QA entry points for headed screenshots. The default state is [None]; the
 * environment variable only pre-opens surfaces the user can open by hand.
 */
internal enum class ShellPreview(
    val activeDrawer: ActiveDrawer = ActiveDrawer.None,
    val openSettings: Boolean = false,
    val openFirstWindowMenu: Boolean = false,
    val shadeStage: ShadeStage? = null,
) {
    None,
    Windows(activeDrawer = ActiveDrawer.Left),
    Workspaces(activeDrawer = ActiveDrawer.Top),
    Settings(activeDrawer = ActiveDrawer.Right, openSettings = true, shadeStage = ShadeStage.Controls),
    Applets(activeDrawer = ActiveDrawer.Right, shadeStage = ShadeStage.Controls),
    Notifications(activeDrawer = ActiveDrawer.Right, shadeStage = ShadeStage.Notifications),
    WindowMenu(openFirstWindowMenu = true);

    companion object {
        fun fromEnvironment(value: String? = System.getenv("KONS_SHELL_PREVIEW")): ShellPreview = when (value) {
            "left", "windows" -> Windows
            "workspaces", "top", "layout" -> Workspaces
            "settings", "theme" -> Settings
            "apps", "launcher", "applets", "brightness" -> Applets
            "notifications" -> Notifications
            "menu" -> WindowMenu
            else -> None
        }
    }
}

package uk.yurin.kons.shell.settings

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherState

/** Product appearance preferences and stable live handles for component commands. */
@Stable
internal class SettingsHost(private val store: ShellStateStore? = null) {
    var state: SettingsState by mutableStateOf(SettingsState())
        private set

    val launcherPreferences: ComponentPreferences<LauncherState> = object : ComponentPreferences<LauncherState> {
        override val value: LauncherState get() = state.launcher

        override fun update(transform: (LauncherState) -> LauncherState) {
            this@SettingsHost.update(state.copy(launcher = transform(state.launcher)))
        }
    }

    val wallpaperPreferences: ComponentPreferences<WallpaperKind> = object : ComponentPreferences<WallpaperKind> {
        override val value: WallpaperKind get() = state.wallpaperKind

        override fun update(transform: (WallpaperKind) -> WallpaperKind) {
            this@SettingsHost.update(state.copy(wallpaperKind = transform(state.wallpaperKind)))
        }
    }

    suspend fun hydrate() {
        store?.loadSettings()?.let { state = normalize(it) }
    }

    fun update(next: SettingsState) {
        val normalized = normalize(next)
        if (normalized == state) return
        state = normalized
        store?.persistSettings(normalized)
    }

    private fun normalize(state: SettingsState): SettingsState {
        val launcher = Launcher.normalizePreferences(state.launcher)
        val wallpaper = Wallpaper.normalizePreferences(state.wallpaperKind)
        return if (launcher == state.launcher && wallpaper == state.wallpaperKind) {
            state
        } else {
            state.copy(launcher = launcher, wallpaperKind = wallpaper)
        }
    }
}

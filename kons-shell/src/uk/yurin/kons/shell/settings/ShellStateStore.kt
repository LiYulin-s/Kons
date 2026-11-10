package uk.yurin.kons.shell.settings

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.preferences.PreferenceKey
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.launcher.Launcher

internal fun <S> WallpaperSpec<S>.preferencesKey(): PreferenceKey<S> = PreferenceKey(
    key = "wallpaper.$id",
    serializer = preferencesSerializer,
    default = defaultPreferences,
    normalize = normalizePreferences,
)

internal fun <S> LauncherSpec<S>.preferencesKey(): PreferenceKey<S> = PreferenceKey(
    key = "launcher.$id",
    serializer = preferencesSerializer,
    default = defaultPreferences,
    normalize = normalizePreferences,
)

private val SettingsPreferences = PreferenceKey(
    key = "settings",
    serializer = SettingsState.serializer(),
    default = { SettingsState() },
)

/**
 * Shell product preferences composed over the same store used by applets and
 * keybindings. The launcher/wallpaper keys retain their existing wire format.
 */
internal class ShellStateStore(
    scope: CoroutineScope,
    json: Json = Json {
        classDiscriminator = "class"
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
    file: File = XdgDirs().configHome.resolve("kons/state.preferences_pb").toFile(),
) {
    val preferences = PreferenceStore(scope = scope, file = file, json = json)

    suspend fun loadSettings(): SettingsState? {
        val base = preferences.loadOrNull(SettingsPreferences)
        val wallpaper = preferences.loadOrNull(Wallpaper.preferencesKey())
        val launcher = preferences.loadOrNull(Launcher.preferencesKey())
        if (base == null && wallpaper == null && launcher == null) return null
        val effective = base ?: SettingsState()
        return effective.copy(
            wallpaperKind = wallpaper ?: effective.wallpaperKind,
            launcher = Launcher.normalizePreferences(launcher ?: effective.launcher),
        )
    }

    fun persistSettings(state: SettingsState) {
        val normalized = state.copy(
            launcher = Launcher.normalizePreferences(state.launcher),
            wallpaperKind = Wallpaper.normalizePreferences(state.wallpaperKind),
        )
        preferences.persist(SettingsPreferences, normalized)
        preferences.persist(Wallpaper.preferencesKey(), normalized.wallpaperKind)
        preferences.persist(Launcher.preferencesKey(), normalized.launcher)
    }
}

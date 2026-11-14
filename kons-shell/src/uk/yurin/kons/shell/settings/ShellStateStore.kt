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


internal interface SettingsPersistence {
    suspend fun loadSettings(): SettingsState?
    suspend fun saveSettings(state: SettingsState)
}
/**
 * Shell product preferences composed over the same store used by applets and
 * keybindings. Historical launcher/wallpaper keys and their load priority stay stable.
 */
internal class ShellStateStore(
    val preferences: PreferenceStore,
    private val json: Json = settingsJson(),
) : SettingsPersistence {
    constructor(
        scope: CoroutineScope,
        json: Json = settingsJson(),
        file: File = XdgDirs().configHome.resolve("kons/state.preferences_pb").toFile(),
    ) : this(PreferenceStore(scope = scope, file = file, json = json), json)

    override suspend fun loadSettings(): SettingsState? {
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

    override suspend fun saveSettings(state: SettingsState) {
        val normalized = state.copy(
            launcher = Launcher.normalizePreferences(state.launcher),
            wallpaperKind = Wallpaper.normalizePreferences(state.wallpaperKind),
        )
        preferences.writeRaw(mapOf(
            SettingsPreferences.key to json.encodeToString(SettingsState.serializer(), normalized),
            Wallpaper.preferencesKey().key to json.encodeToString(Wallpaper.preferencesSerializer, normalized.wallpaperKind),
            Launcher.preferencesKey().key to json.encodeToString(Launcher.preferencesSerializer, normalized.launcher),
        ))
    }
}

private fun settingsJson() = Json {
    classDiscriminator = "class"
    encodeDefaults = true
    ignoreUnknownKeys = true
}

package uk.yurin.kons.wallpaper

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import kotlinx.serialization.builtins.serializer
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.preferences.PreferenceKey
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope

/**
 * Manages the built-in wallpaper alongside dynamically loaded plugin [WallpaperSpec]s.
 * Persists the selected wallpaper ID and each plugin wallpaper's preferences in [store].
 */
@Stable
class WallpaperHost<B : Any>(
    val builtIn: WallpaperSpec<B>,
    builtInPreferences: ComponentPreferences<B>? = null,
    private val store: PreferenceStore? = null,
) {
    private val builtInEntry = bind(builtIn, builtInPreferences)
    private var dynamicSpecs by mutableStateOf<List<WallpaperSpec<*>>>(emptyList())
    private var entriesById by mutableStateOf<Map<String, HostedWallpaper>>(mapOf(builtIn.id to builtInEntry))
    private var selectedId by mutableStateOf(builtIn.id)

    private val allWallpapers = derivedStateOf(structuralEqualityPolicy()) {
        listOf<WallpaperSpec<*>>(builtIn) + dynamicSpecs
    }

    val wallpapers: List<WallpaperSpec<*>> get() = allWallpapers.value

    val activeId: String
        get() = if (selectedId in entriesById) selectedId else builtIn.id

    val activeSpec: WallpaperSpec<*>
        get() = entriesById[activeId]?.spec ?: builtIn

    val activeStateKey: Any
        get() = entriesById[activeId]?.stateKey ?: builtInEntry.stateKey

    private val keybindsState = derivedStateOf {
        buildMap {
            entriesById.values.forEach { hosted ->
                hosted.keybinds.forEach { command ->
                    putIfAbsent(command.id, command)
                }
            }
        }
    }

    val keybinds: Map<String, KeybindSpec> get() = keybindsState.value

    fun boundKeybinds(spec: WallpaperSpec<*>): List<KeybindSpec> =
        entriesById[spec.id]?.keybinds.orEmpty()

    suspend fun hydrate() {
        val store = store ?: return
        store.loadOrNull(ActiveWallpaperKey)?.let { id ->
            if (id.isNotBlank()) selectedId = id
        }
        entriesById.values.toList().forEach { it.hydrate() }
    }

    suspend fun setDynamicWallpapers(specs: List<WallpaperSpec<*>>) {
        val seen = hashSetOf(builtIn.id)
        val accepted = ArrayList<WallpaperSpec<*>>(specs.size)
        for (spec in specs) {
            require(seen.add(spec.id)) { "Duplicate wallpaper id '${spec.id}'" }
            accepted += spec
        }

        val previousMap = entriesById
        val nextMap = LinkedHashMap<String, HostedWallpaper>(1 + accepted.size)
        nextMap[builtIn.id] = builtInEntry

        val newlyBound = ArrayList<HostedWallpaper>()
        for (spec in accepted) {
            val existing = previousMap[spec.id] as? BoundWallpaper<*>
            if (existing != null && existing.spec === spec) {
                nextMap[spec.id] = existing
            } else {
                val created = bindAny(spec)
                nextMap[spec.id] = created
                newlyBound += created
            }
        }
        for (entry in newlyBound) {
            entry.hydrate()
        }

        entriesById = nextMap
        dynamicSpecs = accepted
    }

    fun select(id: String) {
        if (id !in entriesById) return
        if (selectedId == id) return
        selectedId = id
        store?.persist(ActiveWallpaperKey, id)
    }

    @Composable
    fun RenderActiveContent(
        onThemeColor: (Color) -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        (entriesById[activeId] ?: builtInEntry).RenderContent(onThemeColor, modifier, scope)
    }

    @Composable
    fun RenderActiveConfigurator(
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        (entriesById[activeId] ?: builtInEntry).RenderConfigurator(modifier, scope)
    }

    private fun <S> bind(
        spec: WallpaperSpec<S>,
        externalPreferences: ComponentPreferences<S>? = null,
    ): HostedWallpaper = BoundWallpaper(spec, externalPreferences, store)

    private fun <S> bindAny(spec: WallpaperSpec<S>): HostedWallpaper = bind(spec, null)

    private companion object {
        val ActiveWallpaperKey = PreferenceKey(
            key = "plugins.active.wallpaper",
            serializer = String.serializer(),
            default = { "mesh" },
        )
    }
}

private interface HostedWallpaper {
    val spec: WallpaperSpec<*>
    val stateKey: Any
    val keybinds: List<KeybindSpec>
    suspend fun hydrate()

    @Composable
    fun RenderContent(onThemeColor: (Color) -> Unit, modifier: Modifier, scope: ShellScope)

    @Composable
    fun RenderConfigurator(modifier: Modifier, scope: ShellScope)
}

private class BoundWallpaper<S>(
    override val spec: WallpaperSpec<S>,
    private val externalPreferences: ComponentPreferences<S>?,
    private val store: PreferenceStore?,
) : HostedWallpaper {
    private val preferenceKey = PreferenceKey(
        key = "wallpaper.${spec.id}",
        serializer = spec.preferencesSerializer,
        default = spec.defaultPreferences,
        normalize = spec.normalizePreferences,
    )
    private var localValue by mutableStateOf(spec.normalizePreferences(spec.defaultPreferences()))

    val preferences: ComponentPreferences<S> = externalPreferences ?: object : ComponentPreferences<S> {
        override val value: S get() = localValue
        override fun update(transform: (S) -> S) {
            val next = spec.normalizePreferences(transform(localValue))
            if (next == localValue) return
            localValue = next
            store?.persist(preferenceKey, next)
        }
    }

    override val stateKey: Any get() = spec.id to (preferences.value ?: Unit)
    override val keybinds: List<KeybindSpec> = spec.bindKeybinds(preferences)

    override suspend fun hydrate() {
        if (externalPreferences != null) return
        val store = store ?: return
        store.loadOrNull(preferenceKey)?.let { localValue = it }
    }

    @Composable
    override fun RenderContent(onThemeColor: (Color) -> Unit, modifier: Modifier, scope: ShellScope) {
        spec.Content(preferences.value, onThemeColor, modifier, scope)
    }

    @Composable
    override fun RenderConfigurator(modifier: Modifier, scope: ShellScope) {
        spec.Configurator(
            state = preferences.value,
            onSet = { next -> preferences.update { next } },
            modifier = modifier,
            scope = scope,
        )
    }
}

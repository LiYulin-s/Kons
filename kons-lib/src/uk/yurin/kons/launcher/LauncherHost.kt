package uk.yurin.kons.launcher

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import kotlinx.serialization.builtins.serializer
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.preferences.PreferenceKey
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope

/**
 * Manages the built-in launcher alongside dynamically loaded plugin [LauncherSpec]s.
 * Persists the selected launcher ID and each plugin launcher's preferences in [store].
 */
@Stable
class LauncherHost<B : Any>(
    val builtIn: LauncherSpec<B>,
    builtInPreferences: ComponentPreferences<B>? = null,
    private val store: PreferenceStore? = null,
) {
    private val builtInEntry = bind(builtIn, builtInPreferences)
    private var dynamicSpecs by mutableStateOf<List<LauncherSpec<*>>>(emptyList())
    private var entriesById by mutableStateOf<Map<String, HostedLauncher>>(mapOf(builtIn.id to builtInEntry))
    private var selectedId by mutableStateOf(builtIn.id)

    private val allLaunchers = derivedStateOf(structuralEqualityPolicy()) {
        listOf<LauncherSpec<*>>(builtIn) + dynamicSpecs
    }

    val launchers: List<LauncherSpec<*>> get() = allLaunchers.value

    val activeId: String
        get() = if (selectedId in entriesById) selectedId else builtIn.id

    val activeSpec: LauncherSpec<*>
        get() = entriesById[activeId]?.spec ?: builtIn

    val activeLabel: String get() = activeSpec.label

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

    fun boundKeybinds(spec: LauncherSpec<*>): List<KeybindSpec> =
        entriesById[spec.id]?.keybinds.orEmpty()

    suspend fun hydrate() {
        val store = store ?: return
        store.loadOrNull(ActiveLauncherKey)?.let { id ->
            if (id.isNotBlank()) selectedId = id
        }
        entriesById.values.toList().forEach { it.hydrate() }
    }

    suspend fun setDynamicLaunchers(specs: List<LauncherSpec<*>>) {
        val seen = hashSetOf(builtIn.id)
        val accepted = ArrayList<LauncherSpec<*>>(specs.size)
        for (spec in specs) {
            require(seen.add(spec.id)) { "Duplicate launcher id '${spec.id}'" }
            accepted += spec
        }

        val previousMap = entriesById
        val nextMap = LinkedHashMap<String, HostedLauncher>(1 + accepted.size)
        nextMap[builtIn.id] = builtInEntry

        val newlyBound = ArrayList<HostedLauncher>()
        for (spec in accepted) {
            val existing = previousMap[spec.id] as? BoundLauncher<*>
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
        store?.persist(ActiveLauncherKey, id)
    }

    @Composable
    fun RenderActiveContent(
        context: LauncherContext,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        (entriesById[activeId] ?: builtInEntry).RenderContent(context, modifier, scope)
    }

    @Composable
    fun RenderActiveConfigurator(
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        (entriesById[activeId] ?: builtInEntry).RenderConfigurator(modifier, scope)
    }

    private fun <S> bind(
        spec: LauncherSpec<S>,
        externalPreferences: ComponentPreferences<S>? = null,
    ): HostedLauncher = BoundLauncher(spec, externalPreferences, store)

    private fun <S> bindAny(spec: LauncherSpec<S>): HostedLauncher = bind(spec, null)

    private companion object {
        val ActiveLauncherKey = PreferenceKey(
            key = "plugins.active.launcher",
            serializer = String.serializer(),
            default = { "default" },
        )
    }
}

private interface HostedLauncher {
    val spec: LauncherSpec<*>
    val keybinds: List<KeybindSpec>
    suspend fun hydrate()

    @Composable
    fun RenderContent(context: LauncherContext, modifier: Modifier, scope: ShellScope)

    @Composable
    fun RenderConfigurator(modifier: Modifier, scope: ShellScope)
}

private class BoundLauncher<S>(
    override val spec: LauncherSpec<S>,
    private val externalPreferences: ComponentPreferences<S>?,
    private val store: PreferenceStore?,
) : HostedLauncher {
    private val preferenceKey = PreferenceKey(
        key = "launcher.${spec.id}",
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

    override val keybinds: List<KeybindSpec> = spec.bindKeybinds(preferences)

    override suspend fun hydrate() {
        if (externalPreferences != null) return
        val store = store ?: return
        store.loadOrNull(preferenceKey)?.let { localValue = it }
    }

    @Composable
    override fun RenderContent(context: LauncherContext, modifier: Modifier, scope: ShellScope) {
        spec.Content(preferences.value, context, modifier, scope)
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

package uk.yurin.kons.applet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.preferences.PreferenceKey
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope

/**
 * Binds registered definitions to one live preference handle each. A null [store]
 * explicitly selects an in-memory host. Rendering and commands share the same
 * handle; only an explicit preference update is persisted.
 *
 * Built-in applets stay fixed; dynamic plugin applets can be added or removed at runtime
 * via [setDynamicApplets].
 */
@Stable
class AppletHost(
    registeredApplets: List<AppletSpec<*>>,
    private val store: PreferenceStore? = null,
) {
    private val builtInApplets: List<AppletSpec<*>> = registeredApplets.toList()
    private val builtInById: Map<String, HostedApplet> = run {
        val ids = HashSet<String>()
        builtInApplets.forEach { spec ->
            require(ids.add(spec.id)) { "Duplicate applet id '${spec.id}'" }
        }
        builtInApplets.associate { spec -> spec.id to bind(spec) }
    }

    private var dynamicSpecs by mutableStateOf<List<AppletSpec<*>>>(emptyList())
    private var appletsById by mutableStateOf<Map<String, HostedApplet>>(builtInById)

    private val allRegistered = derivedStateOf(structuralEqualityPolicy()) {
        builtInApplets + dynamicSpecs
    }

    val registeredApplets: List<AppletSpec<*>> get() = allRegistered.value

    private val keybindsState = derivedStateOf {
        buildMap {
            appletsById.values.forEach { applet ->
                applet.keybinds.forEach { command ->
                    require(put(command.id, command) == null) { "Duplicate action id '${command.id}'" }
                }
            }
        }
    }

    /** All registered commands, bound once per live applet; activation is determined separately. */
    val keybinds: Map<String, KeybindSpec> get() = keybindsState.value

    private val ordered = derivedStateOf(structuralEqualityPolicy()) {
        val currentMap = appletsById
        allRegistered.value.withIndex().sortedWith(
            compareBy<IndexedValue<AppletSpec<*>>> { currentMap[it.value.id]?.placement?.order ?: Int.MAX_VALUE }
                .thenBy { it.index },
        ).map { it.value }
    }
    private val enabled = derivedStateOf(structuralEqualityPolicy()) {
        val currentMap = appletsById
        ordered.value.filter { currentMap[it.id]?.placement?.enabled == true }
    }
    private val topbar = derivedStateOf(structuralEqualityPolicy()) {
        val currentMap = appletsById
        enabled.value.filter { currentMap[it.id]?.placement?.inTopbar == true }
    }
    private val drawer = derivedStateOf(structuralEqualityPolicy()) {
        val currentMap = appletsById
        enabled.value.filter { currentMap[it.id]?.placement?.inDrawer == true }
    }
    private val owners = derivedStateOf(structuralEqualityPolicy()) {
        enabled.value.mapTo(linkedSetOf()) { it.id }
    }

    val orderedApplets: List<AppletSpec<*>> get() = ordered.value
    val enabledApplets: List<AppletSpec<*>> get() = enabled.value
    val topbarApplets: List<AppletSpec<*>> get() = topbar.value
    val drawerApplets: List<AppletSpec<*>> get() = drawer.value
    val enabledOwnerIds: Set<String> get() = owners.value

    fun contains(id: String): Boolean = id in appletsById

    suspend fun hydrate() {
        appletsById.values.toList().forEach { it.hydrate() }
    }

    /**
     * Replaces the dynamic (plugin) applet set, hydrating newly added applets from [store]
     * while preserving persisted settings of unloaded applets on disk.
     * Returns the list of applets that were removed.
     */
    suspend fun setDynamicApplets(specs: List<AppletSpec<*>>): List<AppletSpec<*>> {
        val seen = HashSet<String>(builtInById.keys)
        val accepted = ArrayList<AppletSpec<*>>(specs.size)
        for (spec in specs) {
            require(seen.add(spec.id)) { "Duplicate applet id '${spec.id}'" }
            accepted += spec
        }

        val previousDynamic = dynamicSpecs
        val previousMap = appletsById
        val nextMap = LinkedHashMap<String, HostedApplet>(builtInById.size + accepted.size)
        nextMap.putAll(builtInById)

        val newlyBound = ArrayList<HostedApplet>()
        for (spec in accepted) {
            val existing = previousMap[spec.id] as? BoundApplet<*>
            if (existing != null && existing.spec === spec) {
                nextMap[spec.id] = existing
            } else {
                val created = bind(spec)
                nextMap[spec.id] = created
                newlyBound += created
            }
        }

        // Hydrate before publishing so newly loaded applets never flash default preferences.
        for (applet in newlyBound) {
            applet.hydrate()
        }

        appletsById = nextMap
        dynamicSpecs = accepted

        val nextIds = accepted.mapTo(HashSet()) { it.id }
        return previousDynamic.filter { it.id !in nextIds }
    }

    fun placement(spec: AppletSpec<*>): AppletPlacementConfig = registered(spec.id).placement

    fun boundKeybinds(spec: AppletSpec<*>): List<KeybindSpec> = registered(spec.id).keybinds

    @Suppress("UNCHECKED_CAST")
    fun <C : Any> preferences(spec: AppletSpec<C>): ComponentPreferences<C> {
        val bound = registered(spec.id) as BoundApplet<*>
        require(bound.spec === spec || bound.spec == spec) { "Mismatched applet spec for '${spec.id}'" }
        return bound.preferences as ComponentPreferences<C>
    }

    fun setPlacement(spec: AppletSpec<*>, placement: AppletPlacementConfig) {
        registered(spec.id).setPlacement(placement)
    }

    /** Moves a registered definition and persists normalized indices for the new order. */
    fun moveOrder(spec: AppletSpec<*>, delta: Int): Boolean {
        registered(spec.id)
        val current = orderedApplets.toMutableList()
        val index = current.indexOfFirst { it.id == spec.id }
        val target = (index + delta).coerceIn(0, current.lastIndex)
        if (target == index) return false
        val moved = current.removeAt(index)
        current.add(target, moved)
        current.forEachIndexed { order, item ->
            val placement = placement(item)
            if (placement.order != order) setPlacement(item, placement.copy(order = order))
        }
        return true
    }

    @Composable
    fun RenderCompact(
        spec: AppletSpec<*>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        appletsById[spec.id]?.RenderCompact(modifier, scope)
    }

    /** The live chip label; applets without a dynamic label return the catalog label. */
    @Composable
    fun RenderCompactLabel(
        spec: AppletSpec<*>,
        scope: ShellScope = LocalShellScope.current,
    ): String = appletsById[spec.id]?.RenderCompactLabel(scope) ?: spec.label

    @Composable
    fun RenderFull(
        spec: AppletSpec<*>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        appletsById[spec.id]?.RenderFull(modifier, scope)
    }

    /** Contributes [spec]'s grid items using its shared preference handle. */
    fun contributeGrid(spec: AppletSpec<*>, scope: AppletGridScope) {
        registered(spec.id).contributeGrid(scope)
    }

    /** Renders a quick-control tile using the applet's shared preference handle. */
    @Composable
    fun RenderTile(
        spec: AppletSpec<*>,
        onExpand: () -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
        expanded: Boolean = false,
    ) {
        CompositionLocalProvider(LocalAppletTileExpanded provides expanded) {
            appletsById[spec.id]?.RenderTile(onExpand, modifier, scope)
        }
    }

    @Composable
    fun RenderConfigurator(
        spec: AppletSpec<*>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        appletsById[spec.id]?.RenderConfigurator(modifier, scope)
    }

    private fun registered(id: String): HostedApplet =
        requireNotNull(appletsById[id]) { "Unknown applet id '$id'" }

    private fun <C : Any> bind(spec: AppletSpec<C>): HostedApplet = BoundApplet(spec, store)
}

private interface HostedApplet {
    val placement: AppletPlacementConfig
    val keybinds: List<KeybindSpec>
    suspend fun hydrate()
    fun setPlacement(placement: AppletPlacementConfig)
    fun contributeGrid(scope: AppletGridScope)

    @Composable
    fun RenderCompact(modifier: Modifier, scope: ShellScope)

    @Composable
    fun RenderCompactLabel(scope: ShellScope): String

    @Composable
    fun RenderFull(modifier: Modifier, scope: ShellScope)

    @Composable
    fun RenderTile(onExpand: () -> Unit, modifier: Modifier, scope: ShellScope)

    @Composable
    fun RenderConfigurator(modifier: Modifier, scope: ShellScope)
}

private class BoundApplet<C : Any>(
    val spec: AppletSpec<C>,
    private val store: PreferenceStore?,
) : HostedApplet {
    private val defaultPlacement = AppletPlacementConfig(
        inTopbar = spec.defaultInTopbar,
        inDrawer = spec.defaultInDrawer,
    )
    private val preferenceKey = spec.preferencesSerializer?.let { serializer ->
        PreferenceKey(
            key = "applet.state.${spec.id}",
            serializer = serializer,
            default = spec.defaultPreferences,
            normalize = spec.normalizePreferences,
        )
    }
    private val placementKey = PreferenceKey(
        key = "applet.config.${spec.id}",
        serializer = AppletPlacementConfig.serializer(),
        default = { defaultPlacement },
    )
    private var value by mutableStateOf(spec.normalizePreferences(spec.defaultPreferences()))
    private var currentPlacement by mutableStateOf(defaultPlacement)
    override val placement: AppletPlacementConfig get() = currentPlacement

    val preferences = object : ComponentPreferences<C> {
        override val value: C get() = this@BoundApplet.value

        override fun update(transform: (C) -> C) {
            val key = preferenceKey ?: throw UnsupportedOperationException("Applet has no preferences")
            val next = spec.normalizePreferences(transform(value))
            if (next == value) return
            this@BoundApplet.value = next
            store?.persist(key, next)
        }
    }
    override val keybinds: List<KeybindSpec> = spec.bindKeybinds(preferences)

    override suspend fun hydrate() {
        val store = store ?: return
        preferenceKey?.let { key -> store.loadOrNull(key)?.let { value = it } }
        store.loadOrNull(placementKey)?.let { currentPlacement = it }
    }

    override fun setPlacement(placement: AppletPlacementConfig) {
        if (this.placement == placement) return
        currentPlacement = placement
        store?.persist(placementKey, placement)
    }

    override fun contributeGrid(scope: AppletGridScope) {
        spec.contributeGrid(scope, preferences)
    }

    @Composable
    override fun RenderCompact(modifier: Modifier, scope: ShellScope) {
        spec.CompactView(preferences, modifier, scope)
    }

    @Composable
    override fun RenderCompactLabel(scope: ShellScope): String = spec.CompactLabel(preferences, scope)

    @Composable
    override fun RenderFull(modifier: Modifier, scope: ShellScope) {
        spec.FullView(preferences, modifier, scope)
    }

    @Composable
    override fun RenderTile(onExpand: () -> Unit, modifier: Modifier, scope: ShellScope) {
        spec.TileView(preferences, onExpand, modifier, scope)
    }

    @Composable
    override fun RenderConfigurator(modifier: Modifier, scope: ShellScope) {
        spec.Configurator(preferences, modifier, scope)
    }
}

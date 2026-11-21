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
 */
@Stable
class AppletHost(
    registeredApplets: List<AppletSpec<*>>,
    private val store: PreferenceStore? = null,
) {
    val registeredApplets: List<AppletSpec<*>> = registeredApplets.toList()

    private val applets: Map<String, HostedApplet> = run {
        val ids = HashSet<String>()
        this.registeredApplets.forEach { spec ->
            require(ids.add(spec.id)) { "Duplicate applet id '${spec.id}'" }
        }
        this.registeredApplets.associate { spec -> spec.id to bind(spec) }
    }

    /** All registered commands, bound once; activation is determined separately. */
    val keybinds: Map<String, KeybindSpec> = buildMap {
        applets.values.forEach { applet ->
            applet.keybinds.forEach { command ->
                require(put(command.id, command) == null) { "Duplicate action id '${command.id}'" }
            }
        }
    }

    private val ordered = derivedStateOf(structuralEqualityPolicy()) {
        this.registeredApplets.withIndex().sortedWith(
            compareBy<IndexedValue<AppletSpec<*>>> { registered(it.value.id).placement.order }
                .thenBy { it.index },
        ).map { it.value }
    }
    private val enabled = derivedStateOf(structuralEqualityPolicy()) {
        ordered.value.filter { registered(it.id).placement.enabled }
    }
    private val topbar = derivedStateOf(structuralEqualityPolicy()) {
        enabled.value.filter { registered(it.id).placement.inTopbar }
    }
    private val drawer = derivedStateOf(structuralEqualityPolicy()) {
        enabled.value.filter { registered(it.id).placement.inDrawer }
    }
    private val owners = derivedStateOf(structuralEqualityPolicy()) {
        enabled.value.mapTo(linkedSetOf()) { it.id }
    }

    val orderedApplets: List<AppletSpec<*>> get() = ordered.value
    val enabledApplets: List<AppletSpec<*>> get() = enabled.value
    val topbarApplets: List<AppletSpec<*>> get() = topbar.value
    val drawerApplets: List<AppletSpec<*>> get() = drawer.value
    val enabledOwnerIds: Set<String> get() = owners.value

    suspend fun hydrate() {
        applets.values.forEach { it.hydrate() }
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
        registered(spec.id).RenderCompact(modifier, scope)
    }

    /** The live chip label; applets without a dynamic label return the catalog label. */
    @Composable
    fun RenderCompactLabel(
        spec: AppletSpec<*>,
        scope: ShellScope = LocalShellScope.current,
    ): String = registered(spec.id).RenderCompactLabel(scope)

    @Composable
    fun RenderFull(
        spec: AppletSpec<*>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        registered(spec.id).RenderFull(modifier, scope)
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
            registered(spec.id).RenderTile(onExpand, modifier, scope)
        }
    }

    @Composable
    fun RenderConfigurator(
        spec: AppletSpec<*>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        registered(spec.id).RenderConfigurator(modifier, scope)
    }

    private fun registered(id: String): HostedApplet =
        requireNotNull(applets[id]) { "Unknown applet id '$id'" }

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

package uk.yurin.kons.applet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.keybind.KeybindActivation
import uk.yurin.kons.keybind.KeybindBindings
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.keybind.KeybindsBuilder
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope

@DslMarker
annotation class KonsComponentDsl

/** Preferred width of an applet's optional quick-control tile. */
enum class AppletTileSpan { Half, Full }

/** Composition local exposing whether an applet tile's detail panel is currently expanded. */
val LocalAppletTileExpanded = compositionLocalOf { false }

/**
 * Capability and expansion context inside a tile rendered in a Control Center grid.
 * Inherits [ShellScope] so tiles directly access session capabilities.
 */
@Stable
interface AppletTileScope : ShellScope {
    val expanded: Boolean
    val canExpand: Boolean
    fun toggleExpanded()
}

/** One tile contributed to the Control Center grid by an applet's [AppletBuilder.grid] block. */
@Immutable
class AppletGridItem internal constructor(
    val key: String,
    val span: AppletTileSpan,
    val expandable: Boolean,
    val detail: (@Composable ShellScope.(Modifier) -> Unit)?,
    val content: @Composable AppletTileScope.(Modifier) -> Unit,
)

/** DSL scope inside [AppletBuilder.grid] for declaring one or more quick-control grid items. */
@KonsComponentDsl
interface AppletGridScope {
    val columns: Int

    fun item(
        key: String = "default",
        span: AppletTileSpan = AppletTileSpan.Half,
        expandable: Boolean = true,
        detail: (@Composable ShellScope.(Modifier) -> Unit)? = null,
        content: @Composable AppletTileScope.(Modifier) -> Unit,
    )
}

/**
 * A placeable component defined via [applet]. [C] describes only its optional
 * persistent preferences; runtime operations use the host's [ShellScope].
 */
class AppletSpec<C : Any> internal constructor(
    val id: String,
    val label: String,
    val defaultPreferences: () -> C,
    val preferencesSerializer: KSerializer<C>?,
    val normalizePreferences: (C) -> C,
    private val keybindBinding: (ComponentPreferences<C>) -> List<KeybindSpec>,
    private val compactRenderer: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit,
    private val compactLabelRenderer: @Composable ShellScope.(preferences: ComponentPreferences<C>) -> String,
    private val fullRenderer: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit,
    val tileSpan: AppletTileSpan,
    private val gridContributor: (AppletGridScope.(preferences: ComponentPreferences<C>) -> Unit)?,
    private val configuratorRenderer: (@Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit)?,
    val preservesEditorFocus: Boolean,
    val defaultInTopbar: Boolean,
    val defaultInDrawer: Boolean,
    val popoverWidth: Dp,
    val popoverHeight: Dp,
    val wrapPopoverHeight: Boolean = false,
    val flexibleCompactWidth: Boolean = false,
) {
    val hasConfigurator: Boolean get() = configuratorRenderer != null
    val hasGrid: Boolean get() = gridContributor != null
    val hasTile: Boolean get() = hasGrid

    /** Resolves a local action name to the component's stable action ID. */
    fun actionId(localId: String): String =
        if (localId.startsWith("$id.")) localId else "$id.$localId"

    fun bindKeybinds(preferences: ComponentPreferences<C>): List<KeybindSpec> = keybindBinding(preferences)

    /** Contributes this applet's grid items into [scope], validating unique non-blank keys. */
    fun contributeGrid(scope: AppletGridScope, preferences: ComponentPreferences<C>) {
        val contributor = gridContributor ?: return
        val validating = object : AppletGridScope {
            override val columns: Int get() = scope.columns
            private val keys = HashSet<String>()
            override fun item(
                key: String,
                span: AppletTileSpan,
                expandable: Boolean,
                detail: (@Composable ShellScope.(Modifier) -> Unit)?,
                content: @Composable AppletTileScope.(Modifier) -> Unit,
            ) {
                require(key.isNotBlank()) { "Grid item key for applet '$id' must not be blank" }
                require(keys.add(key)) { "Duplicate grid item key '$key' in applet '$id'" }
                scope.item(key, span, expandable, detail, content)
            }
        }
        validating.contributor(preferences)
    }

    @Composable
    fun CompactView(
        preferences: ComponentPreferences<C>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.compactRenderer(preferences, modifier)
    }
    /** The chip label shown next to the compact view; defaults to the static catalog [label]. */
    @Composable
    fun CompactLabel(
        preferences: ComponentPreferences<C>,
        scope: ShellScope = LocalShellScope.current,
    ): String = scope.compactLabelRenderer(preferences)

    @Composable
    fun FullView(
        preferences: ComponentPreferences<C>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.fullRenderer(preferences, modifier)
    }

    /** Renders the optional quick-control tile(s), or fails if [hasTile] is false. */
    @Composable
    fun TileView(
        preferences: ComponentPreferences<C>,
        onExpand: () -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        check(hasGrid) { "Applet '$id' has no tile or grid renderer" }
        val items = mutableListOf<AppletGridItem>()
        contributeGrid(
            scope = object : AppletGridScope {
                override val columns: Int = 2
                override fun item(
                    key: String,
                    span: AppletTileSpan,
                    expandable: Boolean,
                    detail: (@Composable ShellScope.(Modifier) -> Unit)?,
                    content: @Composable AppletTileScope.(Modifier) -> Unit,
                ) {
                    items += AppletGridItem(key, span, expandable, detail, content)
                }
            },
            preferences = preferences,
        )
        val expandedState = LocalAppletTileExpanded.current
        if (items.size == 1) {
            val item = items[0]
            val tileScope = rememberTileScope(scope, expandedState, item.expandable, onExpand)
            item.content(tileScope, modifier)
        } else if (items.isNotEmpty()) {
            Layout(
                modifier = modifier,
                content = {
                    items.forEach { item ->
                        key(item.key) {
                            val tileScope = rememberTileScope(scope, expandedState, item.expandable, onExpand)
                            item.content(tileScope, Modifier)
                        }
                    }
                },
            ) { measurables, constraints ->
                val childConstraints = constraints.copy(minHeight = 0)
                val placeables = measurables.map { it.measure(childConstraints) }
                val height = placeables.sumOf { it.height }.coerceIn(constraints.minHeight, constraints.maxHeight)
                val width = (placeables.maxOfOrNull { it.width } ?: 0)
                    .coerceIn(constraints.minWidth, constraints.maxWidth)
                layout(width, height) {
                    var y = 0
                    placeables.forEach { placeable ->
                        placeable.placeRelative(0, y)
                        y += placeable.height
                    }
                }
            }
        }
    }

    @Composable
    fun Configurator(
        preferences: ComponentPreferences<C>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        configuratorRenderer?.invoke(scope, preferences, modifier)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is AppletSpec<*> && id == other.id)

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = "AppletSpec(id=$id, label=$label)"
}

/** Creates an [AppletGridItem] for host grid implementations outside `:kons-api`. */
fun createAppletGridItem(
    key: String,
    span: AppletTileSpan,
    expandable: Boolean,
    detail: (@Composable ShellScope.(Modifier) -> Unit)?,
    content: @Composable AppletTileScope.(Modifier) -> Unit,
): AppletGridItem = AppletGridItem(key, span, expandable, detail, content)

/** Creates an [AppletTileScope] backed by [shellScope] for host grid implementations. */
@Composable
fun rememberAppletTileScope(
    shellScope: ShellScope,
    expanded: Boolean,
    canExpand: Boolean,
    onToggleExpanded: () -> Unit,
): AppletTileScope = rememberTileScope(shellScope, expanded, canExpand, onToggleExpanded)

@Composable
private fun rememberTileScope(
    delegate: ShellScope,
    expanded: Boolean,
    canExpand: Boolean,
    onToggle: () -> Unit,
): AppletTileScope {
    val holder = remember(delegate, canExpand) {
        AppletTileScopeImpl(delegate, expanded, canExpand, onToggle)
    }
    holder.currentExpanded = expanded
    holder.currentOnToggle = onToggle
    return holder
}

@Stable
private class AppletTileScopeImpl(
    private val delegate: ShellScope,
    expanded: Boolean,
    override val canExpand: Boolean,
    onToggle: () -> Unit,
) : AppletTileScope, ShellScope by delegate {
    var currentExpanded by mutableStateOf(expanded)
    var currentOnToggle by mutableStateOf(onToggle)
    override val expanded: Boolean get() = currentExpanded
    override fun toggleExpanded() {
        if (canExpand) currentOnToggle()
    }
}

@KonsComponentDsl
class AppletBuilder<C : Any> internal constructor(
    val id: String,
    val label: String,
    val preferencesSerializer: KSerializer<C>?,
    private var defaultPreferences: () -> C,
) {
    private var normalizeBlock: (C) -> C = { it }
    private var compactBlock: (@Composable ShellScope.(ComponentPreferences<C>, Modifier) -> Unit)? = null
    private var compactLabelBlock: (@Composable ShellScope.(ComponentPreferences<C>) -> String)? = null
    private var fullBlock: (@Composable ShellScope.(ComponentPreferences<C>, Modifier) -> Unit)? = null
    private var tileSpan = AppletTileSpan.Half
    private var gridBlock: (AppletGridScope.(ComponentPreferences<C>) -> Unit)? = null
    private var configuratorBlock: (@Composable ShellScope.(ComponentPreferences<C>, Modifier) -> Unit)? = null
    private var preserveEditorFocus = false
    private var defaultInTopbar = true
    private var defaultInDrawer = true
    private var preferredPopoverWidth = 280.dp
    private var preferredPopoverHeight = 280.dp
    private var wrapPopoverHeight = false
    private var flexibleCompactWidth = false
    private val keybindBindings = KeybindBindings<ComponentPreferences<C>>(id, KeybindActivation.GlobalWhenEnabled)

    fun defaultPreferences(provider: () -> C) {
        defaultPreferences = provider
    }

    fun normalize(block: (C) -> C) {
        normalizeBlock = block
    }

    fun compact(block: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit) {
        compactBlock = block
    }
    /**
     * Supplies the live label next to the compact view in the top bar chip;
     * without this the static catalog label is used.
     */
    fun compactLabel(block: @Composable ShellScope.(preferences: ComponentPreferences<C>) -> String) {
        compactLabelBlock = block
    }

    fun full(block: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit) {
        fullBlock = block
    }

    /** Declares one or more quick-control grid tiles and optional per-tile inline details. */
    fun grid(block: AppletGridScope.(preferences: ComponentPreferences<C>) -> Unit) {
        gridBlock = block
    }

    /** Defines a single quick-control tile shorthand backed by [grid]. */
    fun tile(
        span: AppletTileSpan = AppletTileSpan.Half,
        block: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier, onExpand: () -> Unit) -> Unit,
    ) {
        tileSpan = span
        gridBlock = { preferences ->
            item(key = "default", span = span, expandable = true) { modifier ->
                block(this, preferences, modifier, ::toggleExpanded)
            }
        }
    }

    fun configurator(block: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit) {
        configuratorBlock = block
    }
    /**
     * Declares that this applet never takes keyboard focus away from the active
     * text editor: its chip and compact popover stay unfocusable, never request
     * focus, and an open popover is not an overlay focus owner.
     */
    fun preservesEditorFocus() {
        preserveEditorFocus = true
    }

    /** Declares the host's initial placement defaults when no stored placement exists yet. */
    fun defaultPlacement(
        inTopbar: Boolean = true,
        inDrawer: Boolean = true,
    ) {
        defaultInTopbar = inTopbar
        defaultInDrawer = inDrawer
    }

    /** Declares the preferred dimensions for the top-bar compact popover and detail card height. */
    fun popoverSize(
        width: Dp = 280.dp,
        height: Dp = 280.dp,
        wrapHeight: Boolean = false,
    ) {
        require(width > 0.dp && height > 0.dp) { "Popover dimensions must be positive" }
        preferredPopoverWidth = width
        preferredPopoverHeight = height
        wrapPopoverHeight = wrapHeight
    }

    /**
     * Allows the top-bar compact view to size its width dynamically (for example
     * a multi-icon system tray strip) instead of being fixed to a single square icon.
     */
    fun flexibleCompactWidth(enabled: Boolean = true) {
        flexibleCompactWidth = enabled
    }

    fun keybinds(group: String = "Applets", block: KeybindsBuilder.(ComponentPreferences<C>) -> Unit) {
        keybindBindings.add(group, block)
    }

    internal fun build(): AppletSpec<C> {
        require(id.isNotBlank()) { "Applet id must not be blank" }
        val compact = requireNotNull(compactBlock) { "Applet '$id' must declare a compact { ... } block" }
        val full = requireNotNull(fullBlock) { "Applet '$id' must declare a full { ... } block" }
        return AppletSpec(
            id = id,
            label = label,
            defaultPreferences = defaultPreferences,
            preferencesSerializer = preferencesSerializer,
            normalizePreferences = normalizeBlock,
            keybindBinding = keybindBindings.build(),
            compactRenderer = compact,
            compactLabelRenderer = compactLabelBlock ?: { label },
            fullRenderer = full,
            tileSpan = tileSpan,
            gridContributor = gridBlock,
            configuratorRenderer = configuratorBlock,
            preservesEditorFocus = preserveEditorFocus,
            defaultInTopbar = defaultInTopbar,
            defaultInDrawer = defaultInDrawer,
            popoverWidth = preferredPopoverWidth,
            popoverHeight = preferredPopoverHeight,
            wrapPopoverHeight = wrapPopoverHeight,
            flexibleCompactWidth = flexibleCompactWidth,
        )
    }
}

/** Defines an applet without persistent preferences. */
fun applet(
    label: String,
    id: String? = null,
    block: AppletBuilder<Unit>.() -> Unit,
): AppletSpec<Unit> = AppletBuilder(appletId(id, block), label, null, { Unit }).apply(block).build()

fun <C : Any> applet(
    label: String,
    serializer: KSerializer<C>,
    defaultPreferences: () -> C,
    id: String? = null,
    block: AppletBuilder<C>.() -> Unit,
): AppletSpec<C> = AppletBuilder(appletId(id, block), label, serializer, defaultPreferences).apply(block).build()

inline fun <reified C : Any> applet(
    label: String,
    noinline defaultPreferences: () -> C,
    id: String? = null,
    noinline block: AppletBuilder<C>.() -> Unit,
): AppletSpec<C> = applet(label, serializer<C>(), defaultPreferences, id, block)

private fun appletId(id: String?, block: Any): String = id ?: block.javaClass.packageName.also {
    require(it.isNotBlank()) { "Applet definitions without a package must declare an explicit id" }
}

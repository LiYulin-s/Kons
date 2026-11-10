package uk.yurin.kons.applet

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
    private val fullRenderer: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit,
    val tileSpan: AppletTileSpan,
    private val tileRenderer: (@Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier, onExpand: () -> Unit) -> Unit)?,
    private val configuratorRenderer: (@Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit)?,
) {
    val hasConfigurator: Boolean get() = configuratorRenderer != null
    val hasTile: Boolean get() = tileRenderer != null

    /** Resolves a local action name to the component's stable action ID. */
    fun actionId(localId: String): String =
        if (localId.startsWith("$id.")) localId else "$id.$localId"

    fun bindKeybinds(preferences: ComponentPreferences<C>): List<KeybindSpec> = keybindBinding(preferences)

    @Composable
    fun CompactView(
        preferences: ComponentPreferences<C>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.compactRenderer(preferences, modifier)
    }

    @Composable
    fun FullView(
        preferences: ComponentPreferences<C>,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.fullRenderer(preferences, modifier)
    }

    /** Renders the optional quick-control tile, or fails if [hasTile] is false. */
    @Composable
    fun TileView(
        preferences: ComponentPreferences<C>,
        onExpand: () -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        checkNotNull(tileRenderer) { "Applet '$id' has no tile renderer" }
            .invoke(scope, preferences, modifier, onExpand)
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

@KonsComponentDsl
class AppletBuilder<C : Any> internal constructor(
    val id: String,
    val label: String,
    val preferencesSerializer: KSerializer<C>?,
    private var defaultPreferences: () -> C,
) {
    private var normalizeBlock: (C) -> C = { it }
    private var compactBlock: (@Composable ShellScope.(ComponentPreferences<C>, Modifier) -> Unit)? = null
    private var fullBlock: (@Composable ShellScope.(ComponentPreferences<C>, Modifier) -> Unit)? = null
    private var tileSpan = AppletTileSpan.Half
    private var tileBlock: (@Composable ShellScope.(ComponentPreferences<C>, Modifier, onExpand: () -> Unit) -> Unit)? = null
    private var configuratorBlock: (@Composable ShellScope.(ComponentPreferences<C>, Modifier) -> Unit)? = null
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

    fun full(block: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit) {
        fullBlock = block
    }

    /** Defines an optional quick-control tile; compact and full views remain required. */
    fun tile(
        span: AppletTileSpan = AppletTileSpan.Half,
        block: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier, onExpand: () -> Unit) -> Unit,
    ) {
        tileSpan = span
        tileBlock = block
    }

    fun configurator(block: @Composable ShellScope.(preferences: ComponentPreferences<C>, modifier: Modifier) -> Unit) {
        configuratorBlock = block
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
            fullRenderer = full,
            tileSpan = tileSpan,
            tileRenderer = tileBlock,
            configuratorRenderer = configuratorBlock,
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

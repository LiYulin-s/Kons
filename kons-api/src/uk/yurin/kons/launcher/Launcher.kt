package uk.yurin.kons.launcher

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import uk.yurin.kons.applet.KonsComponentDsl
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.keybind.KeybindActivation
import uk.yurin.kons.keybind.KeybindBindings
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.keybind.KeybindsBuilder
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope

/** A launcher whose per-slot selection actions are supplied through [LauncherContext]. */
class LauncherSpec<S> internal constructor(
    val id: String,
    val label: String,
    val preferencesSerializer: KSerializer<S>,
    val defaultPreferences: () -> S,
    val normalizePreferences: (S) -> S,
    private val keybindBinding: (ComponentPreferences<S>) -> List<KeybindSpec>,
    private val contentRenderer: @Composable ShellScope.(state: S, context: LauncherContext, modifier: Modifier) -> Unit,
    private val configuratorRenderer: @Composable ShellScope.(state: S, onSet: (S) -> Unit, modifier: Modifier) -> Unit,
) {
    fun bindKeybinds(preferences: ComponentPreferences<S>): List<KeybindSpec> = keybindBinding(preferences)

    @Composable
    fun Content(
        state: S,
        context: LauncherContext,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.contentRenderer(normalizePreferences(state), context, modifier)
    }

    @Composable
    fun Configurator(
        state: S,
        onSet: (S) -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.configuratorRenderer(normalizePreferences(state), { onSet(normalizePreferences(it)) }, modifier)
    }
}

@KonsComponentDsl
class LauncherBuilder<S> internal constructor(
    val id: String,
    val label: String,
    val preferencesSerializer: KSerializer<S>,
    private var defaultPreferences: () -> S,
) {
    private var normalizeBlock: (S) -> S = { it }
    private var contentBlock: (@Composable ShellScope.(S, LauncherContext, Modifier) -> Unit)? = null
    private var configuratorBlock: @Composable ShellScope.(S, (S) -> Unit, Modifier) -> Unit = { _, _, _ -> }
    private val keybindBindings = KeybindBindings<ComponentPreferences<S>>(
        if (id.startsWith("launcher.")) id else "launcher.$id",
        KeybindActivation.GlobalWhenEnabled,
    )

    fun defaultPreferences(provider: () -> S) {
        defaultPreferences = provider
    }

    fun normalize(block: (S) -> S) {
        normalizeBlock = block
    }

    fun content(block: @Composable ShellScope.(state: S, context: LauncherContext, modifier: Modifier) -> Unit) {
        contentBlock = block
    }

    fun configurator(block: @Composable ShellScope.(state: S, onSet: (S) -> Unit, modifier: Modifier) -> Unit) {
        configuratorBlock = block
    }

    fun keybinds(group: String = "Launcher & drawers", block: KeybindsBuilder.(ComponentPreferences<S>) -> Unit) {
        keybindBindings.add(group, block)
    }

    internal fun build(): LauncherSpec<S> {
        require(id.isNotBlank()) { "Launcher id must not be blank" }
        val content = requireNotNull(contentBlock) { "Launcher '$id' must declare a content { ... } block" }
        return LauncherSpec(
            id = id,
            label = label,
            preferencesSerializer = preferencesSerializer,
            defaultPreferences = defaultPreferences,
            normalizePreferences = normalizeBlock,
            keybindBinding = keybindBindings.build(),
            contentRenderer = content,
            configuratorRenderer = configuratorBlock,
        )
    }
}

fun <S> launcher(
    id: String,
    label: String,
    serializer: KSerializer<S>,
    defaultPreferences: () -> S,
    block: LauncherBuilder<S>.() -> Unit,
): LauncherSpec<S> = LauncherBuilder(id, label, serializer, defaultPreferences).apply(block).build()

inline fun <reified S> launcher(
    id: String,
    label: String,
    noinline defaultPreferences: () -> S,
    noinline block: LauncherBuilder<S>.() -> Unit,
): LauncherSpec<S> = launcher(id, label, serializer<S>(), defaultPreferences, block)

package uk.yurin.kons.wallpaper

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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

/** A wallpaper with persistent preferences and explicitly bound commands. */
@Immutable
class WallpaperSpec<S> internal constructor(
    val id: String,
    val label: String,
    val preferencesSerializer: KSerializer<S>,
    val defaultPreferences: () -> S,
    val normalizePreferences: (S) -> S,
    private val keybindBinding: (ComponentPreferences<S>) -> List<KeybindSpec>,
    private val contentRenderer: @Composable ShellScope.(state: S, onThemeColor: (Color) -> Unit, modifier: Modifier) -> Unit,
    private val configuratorRenderer: @Composable ShellScope.(state: S, onSet: (S) -> Unit, modifier: Modifier) -> Unit,
) {
    fun bindKeybinds(preferences: ComponentPreferences<S>): List<KeybindSpec> = keybindBinding(preferences)

    @Composable
    fun Content(
        state: S,
        onThemeColor: (Color) -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.contentRenderer(normalizePreferences(state), onThemeColor, modifier)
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
class WallpaperBuilder<S> internal constructor(
    val id: String,
    val label: String,
    val preferencesSerializer: KSerializer<S>,
    private var defaultPreferences: () -> S,
) {
    private var normalizeBlock: (S) -> S = { it }
    private var contentBlock: (@Composable ShellScope.(S, (Color) -> Unit, Modifier) -> Unit)? = null
    private var configuratorBlock: @Composable ShellScope.(S, (S) -> Unit, Modifier) -> Unit = { _, _, _ -> }
    private val keybindBindings = KeybindBindings<ComponentPreferences<S>>(
        if (id.startsWith("wallpaper.")) id else "wallpaper.$id",
        KeybindActivation.GlobalWhenEnabled,
    )

    fun defaultPreferences(provider: () -> S) {
        defaultPreferences = provider
    }

    fun normalize(block: (S) -> S) {
        normalizeBlock = block
    }

    fun content(block: @Composable ShellScope.(state: S, onThemeColor: (Color) -> Unit, modifier: Modifier) -> Unit) {
        contentBlock = block
    }

    fun configurator(block: @Composable ShellScope.(state: S, onSet: (S) -> Unit, modifier: Modifier) -> Unit) {
        configuratorBlock = block
    }

    fun keybinds(group: String = "Theme & Wallpaper", block: KeybindsBuilder.(ComponentPreferences<S>) -> Unit) {
        keybindBindings.add(group, block)
    }

    internal fun build(): WallpaperSpec<S> {
        require(id.isNotBlank()) { "Wallpaper id must not be blank" }
        val content = requireNotNull(contentBlock) { "Wallpaper '$id' must declare a content { ... } block" }
        return WallpaperSpec(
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

fun <S> wallpaper(
    id: String,
    label: String,
    serializer: KSerializer<S>,
    defaultPreferences: () -> S,
    block: WallpaperBuilder<S>.() -> Unit,
): WallpaperSpec<S> = WallpaperBuilder(id, label, serializer, defaultPreferences).apply(block).build()

inline fun <reified S> wallpaper(
    id: String,
    label: String,
    noinline defaultPreferences: () -> S,
    noinline block: WallpaperBuilder<S>.() -> Unit,
): WallpaperSpec<S> = wallpaper(id, label, serializer<S>(), defaultPreferences, block)

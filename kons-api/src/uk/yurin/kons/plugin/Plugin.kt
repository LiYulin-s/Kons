package uk.yurin.kons.plugin

import androidx.compose.runtime.Immutable
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.KonsComponentDsl
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.layout.LayoutSpec
import uk.yurin.kons.wallpaper.WallpaperSpec

/** Current binary/behavioral plugin SPI version supported by this SDK. */
const val KONS_PLUGIN_API_VERSION: Int = 1

/** Standard JAR manifest attribute names read before untrusted bytecode is ever loaded. */
object PluginManifestAttributes {
    const val PluginId = "Kons-Plugin-Id"
    const val PluginName = "Kons-Plugin-Name"
    const val PluginVersion = "Kons-Plugin-Version"
    const val PluginDescription = "Kons-Plugin-Description"
    const val PluginAuthor = "Kons-Plugin-Author"
    const val ApiVersion = "Kons-Plugin-Api-Version"
}

/** Static identity and version metadata declared by a [KonsPlugin]. */
@Immutable
data class PluginMetadata(
    val id: String,
    val name: String,
    val version: String,
    val description: String = "",
    val author: String = "",
    val apiVersion: Int = KONS_PLUGIN_API_VERSION,
) {
    init {
        require(id.isNotBlank()) { "Plugin id must not be blank" }
        require(name.isNotBlank()) { "Plugin name must not be blank" }
        require(version.isNotBlank()) { "Plugin version must not be blank" }
        require(apiVersion >= 1) { "Plugin apiVersion must be positive" }
    }
}

/**
 * Runtime resources owned by one loaded plugin instance.
 * [coroutineScope] is cancelled automatically when the plugin unloads.
 */
interface PluginContext {
    val pluginId: String
    val coroutineScope: CoroutineScope
    val dataDir: Path
    val configDir: Path
}

/** Immutable set of extensions and cleanup callbacks contributed by one [KonsPlugin]. */
class PluginContributions internal constructor(
    val applets: List<AppletSpec<*>>,
    val layouts: List<LayoutSpec<*>>,
    val launchers: List<LauncherSpec<*>>,
    val wallpapers: List<WallpaperSpec<*>>,
    val keybinds: List<KeybindSpec>,
    val unloadHooks: List<() -> Unit>,
)

@KonsComponentDsl
class PluginContributionsBuilder internal constructor() {
    private val applets = mutableListOf<AppletSpec<*>>()
    private val layouts = mutableListOf<LayoutSpec<*>>()
    private val launchers = mutableListOf<LauncherSpec<*>>()
    private val wallpapers = mutableListOf<WallpaperSpec<*>>()
    private val keybinds = mutableListOf<KeybindSpec>()
    private val unloadHooks = mutableListOf<() -> Unit>()

    fun applet(spec: AppletSpec<*>) {
        applets += spec
    }

    fun layout(spec: LayoutSpec<*>) {
        layouts += spec
    }

    fun launcher(spec: LauncherSpec<*>) {
        launchers += spec
    }

    fun wallpaper(spec: WallpaperSpec<*>) {
        wallpapers += spec
    }

    fun keybind(spec: KeybindSpec) {
        keybinds += spec
    }

    fun keybinds(specs: List<KeybindSpec>) {
        keybinds += specs
    }

    /** Registers a cleanup hook invoked when this plugin is unloaded or the session ends. */
    fun onUnload(action: () -> Unit) {
        unloadHooks += action
    }

    /** Registers an [AutoCloseable] closed automatically when this plugin is unloaded. */
    fun onClose(resource: AutoCloseable) {
        unloadHooks += { resource.close() }
    }

    internal fun build(): PluginContributions = PluginContributions(
        applets = applets.toList(),
        layouts = layouts.toList(),
        launchers = launchers.toList(),
        wallpapers = wallpapers.toList(),
        keybinds = keybinds.toList(),
        unloadHooks = unloadHooks.toList(),
    )
}

/**
 * Service provider interface discovered via `META-INF/services/uk.yurin.kons.plugin.KonsPlugin`
 * inside trusted plugin JARs.
 */
interface KonsPlugin {
    val metadata: PluginMetadata

    fun PluginContributionsBuilder.register(context: PluginContext)

    fun onUnload() {}
}

/** Invokes [plugin]'s registration block and returns its immutable contributions. */
fun collectPluginContributions(plugin: KonsPlugin, context: PluginContext): PluginContributions {
    val builder = PluginContributionsBuilder()
    with(plugin) { builder.register(context) }
    return builder.build()
}

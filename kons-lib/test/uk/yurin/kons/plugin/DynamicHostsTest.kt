package uk.yurin.kons.plugin

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.applet.applet
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeyModifiers
import uk.yurin.kons.keybind.KeybindActivation
import uk.yurin.kons.keybind.KeybindEntry
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.launcher.launcher
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.layout.LayoutRegistry
import uk.yurin.kons.layout.SlotPlan
import uk.yurin.kons.layout.layout
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.wallpaper.WallpaperHost
import uk.yurin.kons.wallpaper.wallpaper

class DynamicHostsTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun dynamicAppletHydratesPersistedPlacementAndPreservesDataAcrossReload() = runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.IO + job)
        val store = PreferenceStore(scope, tempDir.resolve("applets.preferences_pb").toFile())
        try {
            val builtIn = applet("BuiltIn", id = "builtin") {
                compact { _, _ -> }
                full { _, _ -> }
            }
            val pluginApplet = applet("Plugin", id = "plugin.tray") {
                compact { _, _ -> }
                full { _, _ -> }
            }

            val host = AppletHost(listOf(builtIn), store)
            host.hydrate()
            host.setDynamicApplets(listOf(pluginApplet))
            assertEquals(listOf("builtin", "plugin.tray"), host.registeredApplets.map { it.id })

            host.setPlacement(pluginApplet, AppletPlacementConfig(enabled = true, inTopbar = false, inDrawer = true, order = 0))
            // Wait for the async DataStore write to commit before unloading.
            withTimeout(5_000) {
                while (store.raw("applet.config.plugin.tray") == null) {
                    yield()
                }
            }

            // Unload plugin applet.
            val removed = host.setDynamicApplets(emptyList())
            assertEquals(listOf("plugin.tray"), removed.map { it.id })
            assertEquals(listOf("builtin"), host.registeredApplets.map { it.id })

            // Reload fresh spec instance -> persisted placement is restored automatically!
            val reloadedSpec = applet("Plugin", id = "plugin.tray") {
                compact { _, _ -> }
                full { _, _ -> }
            }
            host.setDynamicApplets(listOf(reloadedSpec))
            assertEquals(false, host.placement(reloadedSpec).inTopbar)
            assertEquals(true, host.placement(reloadedSpec).inDrawer)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun dynamicLauncherAndWallpaperFallBackToBuiltInOnUnload() = runBlocking {
        val builtInLauncher = launcher("default", "Default", String.serializer(), { "a" }) { content { _, _, _ -> } }
        val pluginLauncher = launcher("extra.compact", "Compact", String.serializer(), { "b" }) { content { _, _, _ -> } }
        val launcherHost = LauncherHost(builtInLauncher)

        launcherHost.setDynamicLaunchers(listOf(pluginLauncher))
        launcherHost.select("extra.compact")
        assertEquals("extra.compact", launcherHost.activeId)

        launcherHost.setDynamicLaunchers(emptyList())
        assertEquals("default", launcherHost.activeId)

        val builtInWallpaper = wallpaper("mesh", "Mesh", String.serializer(), { "aurora" }) { content { _, _, _ -> } }
        val pluginWallpaper = wallpaper("extra.gradient", "Gradient", String.serializer(), { "ocean" }) { content { _, _, _ -> } }
        val wallpaperHost = WallpaperHost(builtInWallpaper)

        wallpaperHost.setDynamicWallpapers(listOf(pluginWallpaper))
        wallpaperHost.select("extra.gradient")
        assertEquals("extra.gradient", wallpaperHost.activeId)

        wallpaperHost.setDynamicWallpapers(emptyList())
        assertEquals("mesh", wallpaperHost.activeId)
    }

    @Test
    fun layoutRegistryCyclesAcrossBuiltInAndDynamicLayouts() {
        val base = layout("mainsub", "Main/Sub", Int.serializer(), { 0 }) {
            focusTransition { _, _, _, _ -> FocusTransition.Instant }
            suggestedSlotRects { _, count, area, _ -> List(count) { DpRect(0.dp, 0.dp, area.width, area.height) } }
            planSlots { _, children, _, _, _ -> SlotPlan.Ready(List(children.size) { IntRect(0, 0, 10, 10) }) }
        }
        val extra = layout("extra.monocle", "Monocle", Int.serializer(), { 0 }) {
            focusTransition { _, _, _, _ -> FocusTransition.Instant }
            suggestedSlotRects { _, count, area, _ -> List(count) { DpRect(0.dp, 0.dp, area.width, area.height) } }
            planSlots { _, children, _, _, _ -> SlotPlan.Ready(List(children.size) { IntRect(0, 0, 10, 10) }) }
        }
        val registry = LayoutRegistry(listOf(base))
        assertEquals("mainsub", registry.nextId("mainsub", 1))

        registry.setDynamicLayouts(listOf(extra))
        assertEquals("extra.monocle", registry.nextId("mainsub", 1))
        assertEquals("mainsub", registry.nextId("extra.monocle", 1))
    }

    @Test
    fun keybindHostHandlesConflictingDynamicChordsGracefullyAndRetainsDeferredOverrides() = runBlocking {
        val coreChord = KeyChord(BindingKey.Q, KeyModifiers.Super)
        val coreEntry = KeybindEntry("window.close", "Close slot", "Slots", listOf(coreChord), KeybindActivation.GlobalWhenEnabled)
        val host = KeybindHost(listOf(coreEntry), store = null)
        host.hydrate()

        val conflictingPluginEntry = KeybindEntry(
            id = "plugin.conflict",
            label = "Conflicting Action",
            group = "Plugins",
            defaultChords = listOf(coreChord),
            activation = KeybindActivation.GlobalWhenEnabled,
            ownerId = "plugin.demo",
        )
        val cleanPluginEntry = KeybindEntry(
            id = "plugin.clean",
            label = "Clean Action",
            group = "Plugins",
            defaultChords = listOf(KeyChord(BindingKey.F12, KeyModifiers.Super)),
            activation = KeybindActivation.GlobalWhenEnabled,
            ownerId = "plugin.demo",
        )

        val warnings = host.setDynamicEntries(listOf(conflictingPluginEntry, cleanPluginEntry))
        assertEquals(1, warnings.size)
        assertEquals(listOf(coreChord), host.chords("window.close"))
        assertTrue(host.chords("plugin.conflict").isEmpty())
        assertEquals(listOf(KeyChord(BindingKey.F12, KeyModifiers.Super)), host.chords("plugin.clean"))

        // User overrides plugin.clean, then plugin unloads and reloads -> override is preserved!
        val customChord = KeyChord(BindingKey.F11, KeyModifiers.Super)
        assertTrue(host.replace("plugin.clean", listOf(customChord)))
        host.setDynamicEntries(emptyList())
        host.setDynamicEntries(listOf(cleanPluginEntry))
        assertEquals(listOf(customChord), host.chords("plugin.clean"))
    }
}

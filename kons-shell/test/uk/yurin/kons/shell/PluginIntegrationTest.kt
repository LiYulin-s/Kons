package uk.yurin.kons.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.plugin.PluginHost
import uk.yurin.kons.plugin.PluginLoadState
import uk.yurin.kons.plugin.ReservedComponentIds
import uk.yurin.kons.plugin.TrustDecision
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.shell.appearance.KonsTheme
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.builtInLayoutRegistry
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.SettingsPanel
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.wallpaper.WallpaperHost

@OptIn(ExperimentalComposeUiApi::class)
class PluginIntegrationTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun loadsAllFourSignedExtraPluginsHotWiresShellHostsAndFallsBackOnRevoke() = runBlocking {
        val stagedDir = Path.of(
            requireNotNull(System.getProperty("kons.extra.plugins.dir")) { "Missing kons.extra.plugins.dir" },
        )
        val devCert = Path.of(
            requireNotNull(System.getProperty("kons.extra.plugins.cert")) { "Missing kons.extra.plugins.cert" },
        )
        assertTrue(Files.isDirectory(stagedDir), "Expected staged plugins dir at $stagedDir")
        assertTrue(Files.isRegularFile(devCert), "Expected dev signing cert at $devCert")

        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + job)
        val store = PreferenceStore(scope, tempDir.resolve("shell-plugins.preferences_pb").toFile())
        val dirs = XdgDirs(
            mapOf(
                "HOME" to tempDir.toString(),
                "XDG_DATA_HOME" to tempDir.resolve("data").toString(),
                "XDG_CONFIG_HOME" to tempDir.resolve("config").toString(),
                "XDG_DATA_DIRS" to tempDir.resolve("sysdata").toString(),
            ),
        )
        val layoutRegistry = builtInLayoutRegistry()
        val wm = WindowManagerState(initialWorkspaceCount = 2, layoutRegistry = layoutRegistry)
        val settings = SettingsHost()
        val applets = AppletHost(BuiltInApplets, store)
        val launcherHost = LauncherHost(Launcher, settings.launcherPreferences, store)
        val wallpaperHost = WallpaperHost(Wallpaper, settings.wallpaperPreferences, store)
        val plugins = PluginHost(
            parentScope = scope,
            store = store,
            dirs = dirs,
            searchDirs = listOf(stagedDir),
            trustedCertDirs = emptyList(),
            reservedIds = ReservedComponentIds(
                applets = BuiltInApplets.mapTo(HashSet()) { it.id },
                layouts = LayoutKind.entries.mapTo(HashSet()) { it.id },
                launchers = setOf(Launcher.id),
                wallpapers = setOf(Wallpaper.id),
                keybinds = ShellAction.entries.mapTo(HashSet()) { it.id },
            ),
        )
        val keybinds = ShellKeybinds(
            wm = wm,
            windows = { emptyList() },
            toggleDrawer = {},
            launcher = {},
            closeDrawers = {},
            onCloseSlot = {},
            onMoveSlotToWorkspace = { _, _ -> false },
            toggleInputMethod = {},
            nextInputMethod = {},
            toggleOnScreenKeyboard = {},
            applets = applets,
            settings = settings,
            store = store,
            launcherHost = launcherHost,
            wallpaperHost = wallpaperHost,
            pluginHost = plugins,
        )

        try {
            keybinds.host.hydrate()
            plugins.hydrateAndScan()

            // Before trusting the signing cert, all 4 signed :extra JARs are blocked.
            assertEquals(4, plugins.records.size)
            assertTrue(plugins.records.all { it.state is PluginLoadState.BlockedByTrust })
            assertTrue(plugins.records.all { it.trustDecision is TrustDecision.UntrustedSigner })

            // Import the exported dev certificate -> all 4 plugins hot-load immediately.
            val imported = plugins.importTrustedCertificate(devCert).getOrThrow()
            assertTrue(plugins.records.all { it.state is PluginLoadState.Loaded })

            // Sync all 5 extension hosts just as ShellBindings does.
            applets.setDynamicApplets(plugins.activeApplets)
            layoutRegistry.setDynamicLayouts(plugins.activeLayouts)
            launcherHost.setDynamicLaunchers(plugins.activeLaunchers)
            wallpaperHost.setDynamicWallpapers(plugins.activeWallpapers)
            keybinds.syncDynamicCatalog()

            // Verify every extension point from :extra is active.
            val appIndicator = applets.registeredApplets.first { it.id == "extra.appindicator" }
            assertTrue(appIndicator.flexibleCompactWidth)
            assertTrue(layoutRegistry.contains("extra.monocle"))
            assertTrue(layoutRegistry.contains("extra.centered-master"))
            assertTrue(launcherHost.launchers.any { it.id == "extra.compact-launcher" })
            assertTrue(wallpaperHost.wallpapers.any { it.id == "extra.gradient" })
            assertTrue(wallpaperHost.wallpapers.any { it.id == "extra.slideshow" })
            assertTrue(keybinds.host.entries.any { it.id == "extra.launcher.reset_gap" })

            // Select plugin layout, launcher, and wallpaper; dispatch standalone plugin keybind.
            wm.selectLayout("extra.monocle")
            assertEquals("extra.monocle", wm.activeLayout.id)
            launcherHost.select("extra.compact-launcher")
            assertEquals("extra.compact-launcher", launcherHost.activeId)
            wallpaperHost.select("extra.slideshow")
            assertEquals("extra.slideshow", wallpaperHost.activeId)
            wallpaperHost.select("extra.gradient")
            assertEquals("extra.gradient", wallpaperHost.activeId)

            wm.setWindowGap(16.dp)
            val testScope = TestShellScope(scope, wm = wm)
            assertTrue(keybinds.dispatchMatched("extra.launcher.reset_gap", testScope))
            // Standalone keybind launches on testScope.coroutineScope; wait briefly for coroutine completion.
            var waited = 0
            while (wm.windowGap != 8.dp && waited < 50) {
                kotlinx.coroutines.delay(10)
                waited++
            }
            assertEquals(8.dp, wm.windowGap)

            // Render SettingsPanel -> Plugins route offscreen to verify UI composition.
            SceneDispatcher.reset()
            val scene = ImageComposeScene(width = 480, height = 800, coroutineContext = SceneDispatcher) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    KonsTheme(wallpaperHost, SettingsState()) {
                        SettingsPanel(
                            settings = SettingsState(),
                            onSettingsChange = {},
                            applets = applets,
                            onAppletPlacement = { _, _ -> },
                            keybinds = keybinds.host,
                            windowGap = wm.windowGap,
                            onWindowGapChange = wm::setWindowGap,
                            onExit = {},
                            launcherConfigurator = {},
                            backStack = NavBackStack(SettingsRoute.Home, SettingsRoute.Plugins),
                            plugins = plugins,
                            launcherHost = launcherHost,
                            wallpaperHost = wallpaperHost,
                        )
                    }
                }
            }
            try {
                scene.render(0L).close()
                SceneDispatcher.advanceTo(50L)
                scene.render(50_000_000L).close()
            } finally {
                scene.close()
                SceneDispatcher.reset()
            }

            // Revoke the trusted signer -> hot-unloads all 4 plugins and gracefully falls back!
            plugins.revokeSigner(imported.sha256Fingerprint)
            assertTrue(plugins.records.all { it.state is PluginLoadState.BlockedByTrust })

            applets.setDynamicApplets(plugins.activeApplets)
            layoutRegistry.setDynamicLayouts(plugins.activeLayouts)
            wm.reconcileAvailableLayouts()
            launcherHost.setDynamicLaunchers(plugins.activeLaunchers)
            wallpaperHost.setDynamicWallpapers(plugins.activeWallpapers)
            keybinds.syncDynamicCatalog()

            assertEquals("mainsub", wm.activeLayout.id)
            assertEquals("default", launcherHost.activeId)
            assertEquals("mesh", wallpaperHost.activeId)
            assertTrue(applets.registeredApplets.none { it.id == "extra.appindicator" })
            assertTrue(keybinds.host.entries.none { it.id == "extra.launcher.reset_gap" })
        } finally {
            plugins.close()
            plugins.awaitClosed()
            job.cancelAndJoin()
        }
    }
}

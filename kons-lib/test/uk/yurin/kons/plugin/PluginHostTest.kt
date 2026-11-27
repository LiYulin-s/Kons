package uk.yurin.kons.plugin

import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.applet.applet
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.keybind.keybinds
import uk.yurin.kons.launcher.launcher
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.layout.SlotPlan
import uk.yurin.kons.layout.layout
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.wallpaper.wallpaper

/** Test fixture plugin packaged dynamically into temporary JARs by [PluginHostTest]. */
class SampleFixturePlugin : KonsPlugin {
    override val metadata: PluginMetadata = PluginMetadata(
        id = "test.sample.plugin",
        name = "Sample Fixture Plugin",
        version = "1.0.0",
        description = "Contributes all 5 extension points.",
        author = "QA",
    )

    override fun PluginContributionsBuilder.register(context: PluginContext) {
        registerCount.incrementAndGet()
        lastContextScope = context.coroutineScope
        applet(
            applet(label = "Sample Applet", id = "test.sample.applet") {
                compact { _, _ -> }
                full { _, _ -> }
            },
        )
        layout(
            layout(
                id = "test.sample.layout",
                label = "Sample Layout",
                serializer = Int.serializer(),
                defaultState = { 0 },
            ) {
                focusTransition { _, _, _, _ -> FocusTransition.Instant }
                suggestedSlotRects { _, count, area, _ -> List(count) { DpRect(0.dp, 0.dp, area.width, area.height) } }
                planSlots { _, children, _, _, _ -> SlotPlan.Ready(List(children.size) { IntRect(0, 0, 100, 100) }) }
            },
        )
        launcher(
            launcher(
                id = "test.sample.launcher",
                label = "Sample Launcher",
                serializer = String.serializer(),
                defaultPreferences = { "" },
            ) {
                content { _, _, _ -> }
            },
        )
        wallpaper(
            wallpaper(
                id = "test.sample.wallpaper",
                label = "Sample Wallpaper",
                serializer = String.serializer(),
                defaultPreferences = { "blue" },
            ) {
                content { _, _, _ -> }
            },
        )
        keybinds(
            keybinds(namespace = "test.sample", group = "Sample") {
                action(id = "ping", label = "Sample Ping", defaultChords = emptyList()) {}
            },
        )
        onUnload { unloadHookCount.incrementAndGet() }
    }

    override fun onUnload() {
        onUnloadMethodCount.incrementAndGet()
    }

    companion object {
        val registerCount = AtomicInteger(0)
        val unloadHookCount = AtomicInteger(0)
        val onUnloadMethodCount = AtomicInteger(0)
        @Volatile
        var lastContextScope: CoroutineScope? = null

        fun resetCounters() {
            registerCount.set(0)
            unloadHookCount.set(0)
            onUnloadMethodCount.set(0)
            lastContextScope = null
        }
    }
}

class PluginHostTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun strictTrustBlocksUntrustedSignedJarThenHotLoadsAndHotUnloadsOnSignerTrustAndRevoke() = runBlocking {
        SampleFixturePlugin.resetCounters()
        val pluginsDir = tempDir.resolve("plugins").also { Files.createDirectories(it) }
        val key = TestJarSignerTool.createKeystore(tempDir, cn = "Fixture Cert")
        val jar = buildFixturePluginJar(pluginsDir.resolve("sample.jar"))
        TestJarSignerTool.signJar(jar, key)

        val scopeJob = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + scopeJob)
        val store = PreferenceStore(scope, tempDir.resolve("prefs.preferences_pb").toFile())
        val host = PluginHost(
            parentScope = scope,
            store = store,
            dirs = testXdgDirs(),
            searchDirs = listOf(pluginsDir),
            trustedCertDirs = emptyList(),
        )

        try {
            host.hydrateAndScan()
            assertEquals(1, host.records.size)
            val untrusted = host.records.single()
            assertIs<TrustDecision.UntrustedSigner>(untrusted.trustDecision)
            assertIs<PluginLoadState.BlockedByTrust>(untrusted.state)
            assertEquals("Sample Fixture Plugin", untrusted.displayName)
            assertEquals(0, SampleFixturePlugin.registerCount.get(), "Untrusted plugin bytecode must never execute")
            assertTrue(host.activeApplets.isEmpty())

            // Trust signer -> immediately hot-loads all 5 extension points.
            val signer = assertIs<TrustDecision.UntrustedSigner>(untrusted.trustDecision).signers.single()
            host.trustSigner(signer)

            val loaded = host.records.single()
            assertIs<PluginLoadState.Loaded>(loaded.state)
            assertEquals(1, SampleFixturePlugin.registerCount.get())
            assertEquals(listOf("test.sample.applet"), host.activeApplets.map { it.id })
            assertEquals(listOf("test.sample.layout"), host.activeLayouts.map { it.id })
            assertEquals(listOf("test.sample.launcher"), host.activeLaunchers.map { it.id })
            assertEquals(listOf("test.sample.wallpaper"), host.activeWallpapers.map { it.id })
            assertEquals(listOf("test.sample.ping"), host.activeKeybinds.map { it.spec.id })
            assertTrue(SampleFixturePlugin.lastContextScope?.isActive == true)

            // Disable -> hot-unloads without revoking trust.
            host.setPluginEnabled("test.sample.plugin", enabled = false)
            assertIs<PluginLoadState.Disabled>(host.records.single().state)
            assertTrue(host.activeApplets.isEmpty())
            assertEquals(1, SampleFixturePlugin.unloadHookCount.get())
            assertEquals(1, SampleFixturePlugin.onUnloadMethodCount.get())
            assertFalse(SampleFixturePlugin.lastContextScope?.isActive == true)

            // Re-enable -> hot-loads again.
            host.setPluginEnabled("test.sample.plugin", enabled = true)
            assertIs<PluginLoadState.Loaded>(host.records.single().state)
            assertEquals(2, SampleFixturePlugin.registerCount.get())

            // Revoke signer -> hot-unloads immediately.
            host.revokeSigner(signer.sha256Fingerprint)
            assertIs<PluginLoadState.BlockedByTrust>(host.records.single().state)
            assertTrue(host.activeApplets.isEmpty())
            assertEquals(2, SampleFixturePlugin.unloadHookCount.get())
        } finally {
            host.close()
            host.awaitClosed()
            scopeJob.cancelAndJoin()
        }
    }

    @Test
    fun unsignedJarRequiresOptInAndSha256PinInvalidatesWhenFileChanges() = runBlocking {
        SampleFixturePlugin.resetCounters()
        val pluginsDir = tempDir.resolve("plugins").also { Files.createDirectories(it) }
        val jar = buildFixturePluginJar(pluginsDir.resolve("unsigned-sample.jar"))

        val scopeJob = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + scopeJob)
        val store = PreferenceStore(scope, tempDir.resolve("unsigned.preferences_pb").toFile())
        val host = PluginHost(
            parentScope = scope,
            store = store,
            dirs = testXdgDirs(),
            searchDirs = listOf(pluginsDir),
            trustedCertDirs = emptyList(),
        )

        try {
            host.hydrateAndScan()
            assertIs<TrustDecision.UnsignedDisallowed>(host.records.single().trustDecision)
            assertFalse(host.trustUnsignedJar(host.records.single()))
            assertEquals(0, SampleFixturePlugin.registerCount.get())

            host.setAllowUnsignedByHash(true)
            assertIs<TrustDecision.UntrustedHash>(host.records.single().trustDecision)

            assertTrue(host.trustUnsignedJar(host.records.single()))
            assertIs<PluginLoadState.Loaded>(host.records.single().state)
            assertEquals(1, SampleFixturePlugin.registerCount.get())

            // Modify the unsigned JAR on disk -> SHA-256 changes -> rescan hot-unloads and blocks!
            buildFixturePluginJar(jar, extraResource = "modified" to "changed".toByteArray())
            host.rescan()
            assertIs<TrustDecision.UntrustedHash>(host.records.single().trustDecision)
            assertIs<PluginLoadState.BlockedByTrust>(host.records.single().state)
            assertTrue(host.activeApplets.isEmpty())
            assertEquals(1, SampleFixturePlugin.unloadHookCount.get())
        } finally {
            host.close()
            host.awaitClosed()
            scopeJob.cancelAndJoin()
        }
    }

    @Test
    fun pluginClassLoaderBlocksInternalHostPackages() {
        val jar = buildFixturePluginJar(tempDir.resolve("boundary.jar"))
        PluginClassLoader(jar).use { loader ->
            assertFailsWith<ClassNotFoundException> {
                loader.loadClass("uk.yurin.kons.shell.KonsShell")
            }
            assertFailsWith<ClassNotFoundException> {
                loader.loadClass("uk.yurin.wlroots.Wlroots")
            }
            // Public SDK classes remain accessible via parent-first delegation.
            assertEquals(KonsPlugin::class.java, loader.loadClass(KonsPlugin::class.java.name))
        }
    }

    @Test
    fun malformedStoredTrustPreferencesAreNotOverwrittenOnHydrate() = runBlocking {
        val scopeJob = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + scopeJob)
        val store = PreferenceStore(scope, tempDir.resolve("corrupt-trust.preferences_pb").toFile())
        store.writeRaw(PluginTrustPreferenceKey.key, "{not valid json")

        val host = PluginHost(
            parentScope = scope,
            store = store,
            dirs = testXdgDirs(),
            searchDirs = listOf(tempDir.resolve("empty-plugins")),
            trustedCertDirs = emptyList(),
        )
        try {
            host.hydrateAndScan()
            assertFalse(host.trustConfig.allowUnsignedByHash)
            assertEquals("{not valid json", store.raw(PluginTrustPreferenceKey.key))
        } finally {
            host.close()
            host.awaitClosed()
            scopeJob.cancelAndJoin()
        }
    }

    private fun testXdgDirs(): XdgDirs = XdgDirs(
        mapOf(
            "HOME" to tempDir.toString(),
            "XDG_DATA_HOME" to tempDir.resolve("data").toString(),
            "XDG_CONFIG_HOME" to tempDir.resolve("config").toString(),
            "XDG_DATA_DIRS" to tempDir.resolve("sysdata").toString(),
        ),
    )

    private fun buildFixturePluginJar(
        target: Path,
        extraResource: Pair<String, ByteArray>? = null,
    ): Path {
        val entries = linkedMapOf<String, ByteArray>(
            "META-INF/services/${KonsPlugin::class.java.name}" to "${SampleFixturePlugin::class.java.name}\n".toByteArray(),
            "marker.txt" to "fixture".toByteArray(),
        )
        if (extraResource != null) {
            entries[extraResource.first] = extraResource.second
        }
        TestJarSignerTool.writeJar(
            target = target,
            manifestAttrs = mapOf(
                PluginManifestAttributes.PluginId to "test.sample.plugin",
                PluginManifestAttributes.PluginName to "Sample Fixture Plugin",
                PluginManifestAttributes.PluginVersion to "1.0.0",
                PluginManifestAttributes.ApiVersion to KONS_PLUGIN_API_VERSION.toString(),
            ),
            entries = entries,
        )
        return target
    }
}

package uk.yurin.kons.applet

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import org.jetbrains.skia.Image
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.display.DisplayEffectsHost
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.preferences.PreferenceKey
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.Applications
import uk.yurin.kons.scope.InputMethods
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.NotificationLevel
import uk.yurin.kons.scope.Notifications
import uk.yurin.kons.scope.ScreenCapture
import uk.yurin.kons.scope.ShellChrome
import uk.yurin.kons.scope.ShellNotificationAction
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.scope.Shortcuts
import uk.yurin.kons.scope.WindowManagement

class AppletHostTest {
    @TempDir
    lateinit var tmp: Path

    @AfterEach
    fun resetSceneDispatcher() {
        SceneDispatcher.reset()
    }

    @Test
    fun independentCommandsUseLiveCapabilitiesWithoutPersistingRuntimeState() = runBlocking {
        val writer = Writer(tmp.resolve("commands.preferences_pb"))
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            writer.store.writeRaw("unrelated", "preserved")
            lateinit var noPreferences: ComponentPreferences<Unit>
            var observedPreference: Boolean? = null
            val transient = applet("Transient control", id = "example.transient") {
                compact { _, _ -> remember { LocalViewState() } }
                full { _, _ -> remember { LocalViewState() } }
                keybinds { preferences ->
                    noPreferences = preferences
                    action("activate", "Activate", listOf(KeyChord(BindingKey.F9))) {
                        yield()
                        chrome.toggleLauncher()
                        displayEffects.setBrightness(0.5f)
                        displayEffects.setNightLight(true)
                    }
                }
            }
            val configured = configuredApplet("example.configured") { preferences ->
                action("read", "Read preference", listOf(KeyChord(BindingKey.F10))) {
                    observedPreference = preferences.value.notifyOnCapture
                }
            }
            val host = AppletHost(listOf(transient, configured), writer.store)
            host.hydrate()
            val originalPayloads = writer.store.strings()
            val originalBytes = Files.readAllBytes(writer.file)
            val writes = writer.updates.get()
            val scope = TestScope(owner, ScreenCaptureHost(outputDir = tmp.resolve("unused")))

            host.keybinds.getValue(transient.actionId("activate")).perform(scope)
            host.keybinds.getValue(configured.actionId("read")).perform(scope)
            writer.settle()

            assertEquals(1, scope.launcherToggles)
            assertEquals(0.5f, scope.displayEffects.brightness)
            assertTrue(scope.displayEffects.nightLight)
            assertEquals(true, observedPreference)
            assertEquals(originalPayloads, writer.store.strings())
            assertContentEquals(originalBytes, Files.readAllBytes(writer.file))
            assertEquals(writes, writer.updates.get())
            assertNull(writer.store.raw("applet.state.${transient.id}"))
            assertNull(writer.store.raw("applet.state.${configured.id}"))
            assertEquals(
                "Applet has no preferences",
                assertFailsWith<UnsupportedOperationException> { noPreferences.update { Unit } }.message,
            )
            writer.settle()
            assertEquals(writes, writer.updates.get())
        } finally {
            owner.cancel()
            writer.close()
        }
    }

    @Test
    fun explicitPreferencesReloadAndEqualUpdatesDoNotEnqueueWrites() = runBlocking {
        val file = tmp.resolve("reload.preferences_pb")
        val writer = Writer(file)
        lateinit var preferences: ComponentPreferences<TestPreferences>
        try {
            val definition = configuredApplet("example.reload", onBind = { preferences = it })
            val host = AppletHost(listOf(definition), writer.store)
            host.hydrate()
            assertTrue(preferences.value.notifyOnCapture)

            preferences.update { it.copy(notifyOnCapture = false) }
            writer.awaitRaw("applet.state.${definition.id}", """{"notifyOnCapture":false}""")
            val committedWrites = writer.updates.get()
            val committedBytes = Files.readAllBytes(file)

            preferences.update { it }
            preferences.update { it.copy(notifyOnCapture = false) }
            writer.settle()
            assertEquals(committedWrites, writer.updates.get())
            assertContentEquals(committedBytes, Files.readAllBytes(file))
            assertEquals(setOf("applet.state.${definition.id}"), writer.store.strings().keys)
        } finally {
            writer.close()
        }

        val reader = Writer(file)
        try {
            lateinit var reloaded: ComponentPreferences<TestPreferences>
            val definition = configuredApplet("example.reload", onBind = { reloaded = it })
            val host = AppletHost(listOf(definition), reader.store)
            host.hydrate()
            assertFalse(reloaded.value.notifyOnCapture)
            assertEquals(0, reader.updates.get(), "hydrating must not rewrite loaded preferences")
            val freshEffects = DisplayEffectsHost()
            assertEquals(1f, freshEffects.brightness)
            assertFalse(freshEffects.nightLight)
            assertNull(ScreenCaptureHost(outputDir = tmp.resolve("fresh-capture")).lastCapture)
        } finally {
            reader.close()
        }
    }

    @Test
    fun moveOrderThenToggleConfigPreservesNewOrder() = runBlocking {
        val file = tmp.resolve("placement.preferences_pb")
        val first = configuredApplet("example.first")
        val screenshot = configuredApplet("example.screenshot")
        val writer = Writer(file)
        try {
            val host = AppletHost(listOf(first, screenshot), writer.store)
            assertEquals(listOf(first, screenshot), host.orderedApplets)
            assertSame(host.orderedApplets, host.orderedApplets)
            assertSame(host.enabledOwnerIds, host.enabledOwnerIds)
            assertSame(host.boundKeybinds(first), host.boundKeybinds(first))

            assertTrue(host.moveOrder(screenshot, -1))
            host.setPlacement(screenshot, host.placement(screenshot).copy(inTopbar = false))
            writer.awaitRaw(
                "applet.config.${screenshot.id}",
                """{"enabled":true,"inTopbar":false,"inDrawer":true,"order":0}""",
            )
            writer.awaitRaw(
                "applet.config.${first.id}",
                """{"enabled":true,"inTopbar":true,"inDrawer":true,"order":1}""",
            )
            assertEquals(listOf(screenshot, first), host.orderedApplets)
            assertEquals(listOf(first), host.topbarApplets)
            assertEquals(listOf(screenshot, first), host.drawerApplets)

            host.setPlacement(screenshot, host.placement(screenshot).copy(enabled = false))
            assertEquals(setOf(first.id), host.enabledOwnerIds, "owners change before any recomposition")
            assertEquals(listOf(first), host.enabledApplets)
            writer.awaitRaw(
                "applet.config.${screenshot.id}",
                """{"enabled":false,"inTopbar":false,"inDrawer":true,"order":0}""",
            )
            host.setPlacement(screenshot, host.placement(screenshot).copy(enabled = true))
            writer.awaitRaw(
                "applet.config.${screenshot.id}",
                """{"enabled":true,"inTopbar":false,"inDrawer":true,"order":0}""",
            )
        } finally {
            writer.close()
        }

        val reader = Writer(file)
        try {
            val host = AppletHost(listOf(first, screenshot), reader.store)
            host.hydrate()
            assertEquals(listOf(screenshot, first), host.orderedApplets)
            assertEquals(listOf(first), host.topbarApplets)
            assertEquals(listOf(screenshot, first), host.drawerApplets)
            assertEquals(0, reader.updates.get())
        } finally {
            reader.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderersShareLoadedPreferencesButViewLocalStateDoesNotPersist() = runBlocking {
        val writer = Writer(tmp.resolve("render.preferences_pb"))
        val owner = CoroutineScope(SupervisorJob() + SceneDispatcher)
        try {
            lateinit var bound: ComponentPreferences<TestPreferences>
            var compactPreferences: ComponentPreferences<TestPreferences>? = null
            var fullPreferences: ComponentPreferences<TestPreferences>? = null
            var configuratorPreferences: ComponentPreferences<TestPreferences>? = null
            var compactLocal: LocalViewState? = null
            var renderedPreference: Boolean? = null
            var unexpectedFullRenders = 0
            val definition = applet(
                label = "Shared renderers",
                serializer = TestPreferences.serializer(),
                defaultPreferences = { TestPreferences() },
                id = "example.renderers",
            ) {
                compact { preferences, _ ->
                    compactPreferences = preferences
                    compactLocal = remember { LocalViewState() }
                    renderedPreference = preferences.value.notifyOnCapture
                }
                full { preferences, _ -> fullPreferences = preferences }
                configurator { preferences, _ -> configuratorPreferences = preferences }
                keybinds { preferences -> bound = preferences }
            }
            val withoutConfigurator = applet("No configurator", id = "example.no-configurator") {
                compact { _, _ -> }
                full { _, _ -> unexpectedFullRenders++ }
            }
            writer.store.writeRaw("applet.state.${definition.id}", """{"notifyOnCapture":false}""")
            val host = AppletHost(listOf(definition, withoutConfigurator), writer.store)
            host.hydrate()
            val scope = TestScope(owner, ScreenCaptureHost(outputDir = tmp.resolve("unused-render-capture")))
            val writes = writer.updates.get()
            fun createScene() = ImageComposeScene(40, 40) {
                host.RenderCompact(definition, scope = scope)
                host.RenderFull(definition, scope = scope)
                host.RenderConfigurator(definition, scope = scope)
                host.RenderConfigurator(withoutConfigurator, scope = scope)
            }

            val firstScene = createScene()
            val firstView: LocalViewState
            try {
                firstScene.render(0).close()
                assertSame(bound, compactPreferences)
                assertSame(bound, fullPreferences)
                assertSame(bound, configuratorPreferences)
                assertEquals(false, renderedPreference)
                firstView = assertNotNull(compactLocal)
                firstView.clicks = 12
                assertFalse(withoutConfigurator.hasConfigurator)
                assertEquals(0, unexpectedFullRenders, "missing configurators never fall back to full")
            } finally {
                firstScene.close()
            }
            val secondScene = createScene()
            try {
                secondScene.render(16_000_000).close()
                val newView = assertNotNull(compactLocal)
                assertNotSame(firstView, newView)
                assertEquals(0, newView.clicks)
                assertSame(bound, compactPreferences)
                assertEquals(false, renderedPreference)
            } finally {
                secondScene.close()
            }
            writer.settle()
            assertEquals(writes, writer.updates.get())
            assertEquals(setOf("applet.state.${definition.id}"), writer.store.strings().keys)
        } finally {
            owner.cancel()
            writer.close()
        }
    }

    @Test
    fun duplicateAndUnknownAppletIdsAreRejected() {
        var bindings = 0
        val registered = configuredApplet("example.registered", onBind = { bindings++ })
        val duplicate = configuredApplet("example.registered", onBind = { bindings++ })
        assertFailsWith<IllegalArgumentException> { AppletHost(listOf(registered, duplicate)) }
        assertEquals(0, bindings, "duplicate IDs are rejected before any session is bound")

        val host = AppletHost(listOf(registered))
        val unknown = configuredApplet("example.unknown")
        assertFailsWith<IllegalArgumentException> { host.placement(unknown) }
        assertFailsWith<IllegalArgumentException> { host.setPlacement(unknown, AppletPlacementConfig()) }
        assertFailsWith<IllegalArgumentException> { host.moveOrder(unknown, 1) }
        assertFailsWith<IllegalArgumentException> { host.boundKeybinds(unknown) }
    }

    @Test
    fun hydrationIgnoresMalformedAndUnregisteredPayloadsWithoutRewritingThem() = runBlocking {
        val writer = Writer(tmp.resolve("invalid.preferences_pb"))
        try {
            lateinit var preferences: ComponentPreferences<TestPreferences>
            val definition = configuredApplet("example.exact-id", onBind = { preferences = it })
            writer.store.writeRaw("applet.state.${definition.id}", "{invalid")
            writer.store.writeRaw("applet.config.${definition.id}", "{invalid")
            writer.store.writeRaw("applet.${definition.id}", """{"notifyOnCapture":false}""")
            writer.store.writeRaw("applet.config.Preferences", """{"enabled":false}""")
            writer.store.writeRaw("applet.state.example.unregistered", """{"notifyOnCapture":false}""")
            val stored = writer.store.strings()
            val writes = writer.updates.get()
            val host = AppletHost(listOf(definition), writer.store)

            host.hydrate()
            writer.settle()

            assertTrue(preferences.value.notifyOnCapture)
            assertTrue(host.placement(definition).enabled)
            assertEquals(stored, writer.store.strings())
            assertEquals(writes, writer.updates.get())
        } finally {
            writer.close()
        }
    }

    @Test
    fun captureRuntimeDoesNotPersistAndInFlightPreferenceEditsAreNotOverwritten() = runBlocking {
        val writer = Writer(tmp.resolve("capture.preferences_pb"))
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            lateinit var preferences: ComponentPreferences<TestPreferences>
            val definition = configuredApplet("example.capture", onBind = { preferences = it }) { live ->
                action("capture", "Capture", listOf(KeyChord(BindingKey.PrintScreen))) {
                    screenCapture.capture(notify = live.value.notifyOnCapture).getOrThrow()
                }
            }
            val historicalPayload = """{"notifyOnCapture":true,"lastSavedPath":"/old.png","lastCaptureEpochMillis":42}"""
            writer.store.writeRaw("applet.state.${definition.id}", historicalPayload)
            val host = AppletHost(listOf(definition), writer.store)
            host.hydrate()
            assertTrue(preferences.value.notifyOnCapture)
            val notifications = NotificationsAdapter(NotificationHost(owner))
            var editDuringCapture = false
            lateinit var capture: ScreenCaptureHost
            val editingNotifications = object : Notifications by notifications {
                override fun post(
                    summary: String,
                    body: String,
                    appName: String,
                    appIcon: String,
                    urgency: NotificationLevel,
                    actions: List<ShellNotificationAction>,
                    expireTimeoutMs: Int,
                ): UInt {
                    if (editDuringCapture) {
                        assertTrue(capture.isCapturing)
                        assertNotNull(capture.lastCapture)
                        preferences.update { it.copy(notifyOnCapture = false) }
                    }
                    return notifications.post(summary, body, appName, appIcon, urgency, actions, expireTimeoutMs)
                }
            }
            var timestamp = 1_700_000_000_000L
            capture = ScreenCaptureHost(
                outputDir = tmp.resolve("screenshots"),
                captureFrame = { ImageBitmap(24, 16) },
                notifications = editingNotifications,
                clock = { timestamp++ },
            )
            val scope = TestScope(owner, capture, editingNotifications)
            val command = host.keybinds.getValue(definition.actionId("capture"))
            val writes = writer.updates.get()
            assertNull(capture.lastCapture)

            command.perform(scope)
            writer.settle()

            assertFalse(capture.isCapturing)
            val first = assertNotNull(capture.lastCapture)
            Image.makeFromEncoded(Files.readAllBytes(first.path)).use { image ->
                assertEquals(24, image.width)
                assertEquals(16, image.height)
            }
            assertEquals(historicalPayload, writer.store.raw("applet.state.${definition.id}"))
            assertEquals(writes, writer.updates.get(), "capturing only changes session state")
            assertEquals(1, notifications.items.size)

            // The real host posts after the file is committed but before capture returns.
            // Editing here deterministically exercises an in-flight preference change.
            editDuringCapture = true
            command.perform(scope)
            writer.awaitRaw("applet.state.${definition.id}", """{"notifyOnCapture":false}""")
            assertFalse(preferences.value.notifyOnCapture)
            assertFalse(capture.isCapturing)
            assertEquals(2, notifications.items.size)
            assertTrue(assertNotNull(capture.lastCapture).path != first.path)
            val committedWrites = writer.updates.get()

            command.perform(scope)
            writer.settle()
            assertEquals(2, notifications.items.size, "the command reads the latest preference on each trigger")
            assertEquals(committedWrites, writer.updates.get())
            assertEquals(setOf("applet.state.${definition.id}"), writer.store.strings().keys)
        } finally {
            owner.cancel()
            writer.close()
        }
    }

    @Test
    fun preferenceKeysNormalizeAndMalformedReadsNeverWriteDefaults() = runBlocking {
        val writer = Writer(tmp.resolve("keys.preferences_pb"))
        try {
            val key = PreferenceKey(
                key = "component.preferences",
                serializer = TestPreferences.serializer(),
                default = { TestPreferences(notifyOnCapture = false) },
                normalize = { it.copy(notifyOnCapture = false) },
            )
            assertEquals(TestPreferences(false), writer.store.load(key))
            assertNull(writer.store.raw(key.key))
            assertEquals(0, writer.updates.get())
            writer.store.save(key, TestPreferences(true))
            writer.awaitRaw(key.key, """{"notifyOnCapture":false}""")
            assertEquals(TestPreferences(false), writer.store.load(key))

            writer.store.writeRaw(key.key, "malformed")
            val writes = writer.updates.get()
            assertNull(writer.store.loadOrNull(key))
            assertEquals(TestPreferences(false), writer.store.load(key))
            assertEquals("malformed", writer.store.raw(key.key))
            assertEquals(writes, writer.updates.get())
        } finally {
            writer.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun gridDslContributesMultipleItemsValidatesKeysAndBindsTileScope() {
        val multi = applet(
            label = "Multi",
            serializer = TestPreferences.serializer(),
            defaultPreferences = { TestPreferences() },
            id = "example.multi-grid",
        ) {
            popoverSize(width = 312.dp, height = 220.dp, wrapHeight = true)
            compact { _, _ -> }
            full { _, _ -> }
            grid { preferences ->
                item(
                    key = "alpha",
                    span = AppletTileSpan.Half,
                    expandable = true,
                    detail = { _ -> BasicText("Custom detail") },
                ) { _ ->
                    BasicText("Alpha:${preferences.value.notifyOnCapture}")
                }
                item(
                    key = "beta",
                    span = AppletTileSpan.Half,
                    expandable = false,
                ) { _ ->
                    BasicText("Beta:$canExpand:$expanded")
                }
            }
        }
        assertTrue(multi.hasGrid)
        assertTrue(multi.hasTile)
        assertTrue(multi.wrapPopoverHeight)
        assertEquals(312.dp, multi.popoverWidth)
        assertEquals(220.dp, multi.popoverHeight)

        val host = AppletHost(listOf(multi))
        val collected = mutableListOf<AppletGridItem>()
        host.contributeGrid(
            multi,
            object : AppletGridScope {
                override val columns: Int = 2
                override fun item(
                    key: String,
                    span: AppletTileSpan,
                    expandable: Boolean,
                    detail: (@androidx.compose.runtime.Composable ShellScope.(Modifier) -> Unit)?,
                    content: @androidx.compose.runtime.Composable AppletTileScope.(Modifier) -> Unit,
                ) {
                    collected += createAppletGridItem(key, span, expandable, detail, content)
                }
            },
        )
        assertEquals(listOf("alpha", "beta"), collected.map { it.key })
        assertEquals(listOf(true, false), collected.map { it.expandable })
        assertNotNull(collected[0].detail)
        assertNull(collected[1].detail)

        val duplicate = applet("Dup", id = "example.dup-grid") {
            compact { _, _ -> }
            full { _, _ -> }
            grid { _ ->
                item(key = "same") { _ -> }
                item(key = "same") { _ -> }
            }
        }
        val dupHost = AppletHost(listOf(duplicate))
        assertFailsWith<IllegalArgumentException> {
            dupHost.contributeGrid(
                duplicate,
                object : AppletGridScope {
                    override val columns: Int = 2
                    override fun item(
                        key: String,
                        span: AppletTileSpan,
                        expandable: Boolean,
                        detail: (@androidx.compose.runtime.Composable ShellScope.(Modifier) -> Unit)?,
                        content: @androidx.compose.runtime.Composable AppletTileScope.(Modifier) -> Unit,
                    ) = Unit
                },
            )
        }

        val blank = applet("Blank", id = "example.blank-grid") {
            compact { _, _ -> }
            full { _, _ -> }
            grid { _ -> item(key = "  ") { _ -> } }
        }
        val blankHost = AppletHost(listOf(blank))
        assertFailsWith<IllegalArgumentException> {
            blankHost.contributeGrid(
                blank,
                object : AppletGridScope {
                    override val columns: Int = 2
                    override fun item(
                        key: String,
                        span: AppletTileSpan,
                        expandable: Boolean,
                        detail: (@androidx.compose.runtime.Composable ShellScope.(Modifier) -> Unit)?,
                        content: @androidx.compose.runtime.Composable AppletTileScope.(Modifier) -> Unit,
                    ) = Unit
                },
            )
        }

        val owner = CoroutineScope(SupervisorJob() + SceneDispatcher)
        val scope = TestScope(owner, ScreenCaptureHost(tmp.resolve("shots"), { null }))
        var expandToggles = 0
        var expandedState by mutableStateOf(false)
        lateinit var expandableScope: AppletTileScope
        lateinit var fixedScope: AppletTileScope
        val scene = ImageComposeScene(300, 200) {
            CompositionLocalProvider(LocalShellScope provides scope) {
                Box {
                    expandableScope = rememberAppletTileScope(scope, expandedState, canExpand = true) {
                        expandToggles++
                    }
                    fixedScope = rememberAppletTileScope(scope, expandedState, canExpand = false) {
                        expandToggles++
                    }
                    host.RenderTile(multi, onExpand = {}, expanded = expandedState)
                }
            }
        }
        try {
            scene.render(1L).close()
            assertFalse(expandableScope.expanded)
            fixedScope.toggleExpanded()
            assertEquals(0, expandToggles, "non-expandable tile scopes ignore toggleExpanded()")
            expandableScope.toggleExpanded()
            assertEquals(1, expandToggles)
            expandedState = true
            scene.render(17_000_000L).close()
            assertTrue(expandableScope.expanded)
        } finally {
            scene.close()
            owner.cancel()
        }
    }

    private fun configuredApplet(
        id: String,
        onBind: (ComponentPreferences<TestPreferences>) -> Unit = {},
        commands: uk.yurin.kons.keybind.KeybindsBuilder.(ComponentPreferences<TestPreferences>) -> Unit = {},
    ): AppletSpec<TestPreferences> = applet(
        label = "Preferences",
        serializer = TestPreferences.serializer(),
        defaultPreferences = { TestPreferences() },
        id = id,
    ) {
        compact { _, _ -> }
        full { _, _ -> }
        configurator { _, _ -> }
        keybinds { preferences ->
            onBind(preferences)
            commands(preferences)
        }
    }

    private class LocalViewState {
        var clicks: Int = 0
    }

    @Serializable
    private data class TestPreferences(val notifyOnCapture: Boolean = true)

    /** A real DataStore with a counted write boundary and flow-based commit barriers. */
    private class Writer(val file: Path) {
        private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val job = SupervisorJob()
        private val scope = CoroutineScope(job + dispatcher)
        private val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file.toFile() })
        val updates = AtomicInteger()
        val store = PreferenceStore(scope, object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = dataStore.data

            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                updates.incrementAndGet()
                return dataStore.updateData(transform)
            }
        })

        suspend fun awaitRaw(key: String, value: String) {
            withTimeout(5_000) {
                dataStore.data.first { it[stringPreferencesKey(key)] == value }
            }
        }

        suspend fun settle() {
            withContext(dispatcher) { }
        }

        suspend fun close() {
            job.cancelAndJoin()
            dispatcher.close()
        }
    }

    /** Only non-exercised WM/application capabilities fail; session services are real. */
    private class TestScope(
        override val coroutineScope: CoroutineScope,
        override val screenCapture: ScreenCapture,
        override val notifications: Notifications = NotificationsAdapter(NotificationHost(coroutineScope)),
    ) : ShellScope {
        var launcherToggles: Int = 0
            private set
        override val wm: WindowManagement get() = error("WM is not used by this fixture")
        override val applications: Applications get() = error("Applications are not used by this fixture")
        override val displayEffects = DisplayEffectsHost()
        override val chrome: ShellChrome = object : ShellChrome {
            override fun toggleLauncher() { launcherToggles++ }
            override fun closePanels() = error("Panels are not used by this fixture")
        }
        override val shortcuts: Shortcuts = object : Shortcuts {
            override fun hint(actionId: String): String? = null
        }
        override val inputMethod: InputMethods get() = error("Input methods are not used by this fixture")
        override val media: uk.yurin.kons.scope.MediaControls get() = error("Media is not used by this fixture")
        override val system: uk.yurin.kons.scope.SystemControls get() = error("System is not used by this fixture")
        override val clipboard: uk.yurin.kons.scope.ClipboardControls get() = error("Clipboard is not used by this fixture")
    }
}

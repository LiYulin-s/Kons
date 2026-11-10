package uk.yurin.kons.keybind

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.display.DisplayEffectsHost
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.scope.Applications
import uk.yurin.kons.scope.ShellChrome
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.scope.Shortcuts
import uk.yurin.kons.scope.WindowManagement

@OptIn(InternalComposeUiApi::class)
class KeybindHostTest {
    @TempDir
    lateinit var tmp: Path
    private var lastActionId: String? = null
    private val handlers = LinkedHashMap<String, KeybindSpec>()
    private val commandOwner = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    private val commandScope = object : ShellScope {
        override val coroutineScope = commandOwner
        override val wm: WindowManagement get() = error("Host commands do not use window management")
        override val applications: Applications get() = error("Host commands do not use applications")
        override val notifications = NotificationsAdapter(NotificationHost(commandOwner))
        override val screenCapture = ScreenCaptureHost(captureFrame = { null }, notifications = notifications)
        override val displayEffects = DisplayEffectsHost()
        override val chrome: ShellChrome get() = error("Host commands do not use shell chrome")
        override val shortcuts: Shortcuts get() = error("Host commands do not query hints")
    }

    @AfterEach
    fun closeCommands() = runBlocking {
        commandOwner.coroutineContext[Job]!!.cancelAndJoin()
    }

    private fun List<KeybindSpec>.registeredEntries(ownerId: String? = null): List<KeybindEntry> = map {
        handlers[it.id] = it
        it.toEntry(ownerId)
    }

    private val entries = buildList {
        addAll(keybinds(group = "Core") {
            action("launcher.toggle", "Toggle launcher", modChords(BindingKey.Spacebar)) { lastActionId = "launcher.toggle" }
            action("window.close", "Close slot", modChords(BindingKey.Q)) { lastActionId = "window.close" }
            action("drawer.windows.toggle", "Toggle window list", modChords(BindingKey.W)) { lastActionId = "drawer.windows.toggle" }
        }.registeredEntries())
        for (owner in listOf("mainsub", "niri")) {
            addAll(keybinds(namespace = "layout.$owner", group = "Layouts", activation = KeybindActivation.ActiveLayout) {
                action("shrink", "Shrink $owner", modChords(BindingKey.Minus)) { lastActionId = "layout.$owner.shrink" }
                action("grow", "Grow $owner", modChords(BindingKey.Equals)) { lastActionId = "layout.$owner.grow" }
            }.registeredEntries(ownerId = owner))
        }
        addAll(keybinds(namespace = "test.brightness", group = "Applets") {
            action("up", "Brightness up", listOf(KeyChord(BindingKey.BrightnessUp))) { lastActionId = "test.brightness.up" }
        }.registeredEntries(ownerId = "test.brightness"))
        addAll(keybinds(namespace = "test.screenshot", group = "Applets") {
            action("capture", "Capture screen", listOf(KeyChord(BindingKey.PrintScreen))) { lastActionId = "test.screenshot.capture" }
        }.registeredEntries(ownerId = "test.screenshot"))
    }

    private fun event(
        key: Key,
        ctrl: Boolean = false,
        alt: Boolean = false,
        superKey: Boolean = false,
        shift: Boolean = false,
        type: KeyEventType = KeyEventType.KeyDown,
    ) = KeyEvent(
        key = key,
        type = type,
        isCtrlPressed = ctrl,
        isAltPressed = alt,
        isMetaPressed = superKey,
        isShiftPressed = shift,
    )

    private fun store(scope: CoroutineScope) =
        PreferenceStore(scope = scope, file = tmp.resolve("state.preferences_pb").toFile())

    private fun KeybindHost.match(
        event: KeyEvent,
        owners: Set<String> = emptySet(),
        layout: String? = null,
    ): String? {
        lastActionId = null
        val dispatcher = KeybindDispatcher(this, commandScope) { handlers }
        return if (dispatcher.handle(event, owners, layout)) lastActionId else null
    }

    private suspend fun CoroutineScope.close() = coroutineContext[Job]!!.cancelAndJoin()

    private fun reload(file: Path): KeybindHost = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            KeybindHost(entries, PreferenceStore(scope, file.toFile())).also { it.hydrate() }
        } finally {
            scope.close()
        }
    }

    @Test
    fun rebindingAndDisablingApplyImmediatelyAndPersist() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val host = KeybindHost(entries, store(scope))
            assertFalse(host.replace("launcher.toggle", listOf(KeyChord(BindingKey.F11))), "edits wait for hydration")
            host.hydrate()
            assertTrue(host.ready)
            assertEquals("launcher.toggle", host.match(event(Key.Spacebar, superKey = true)))
            assertEquals("launcher.toggle", host.match(event(Key.Spacebar, alt = true)))
            assertEquals("launcher.toggle", host.match(event(Key.Spacebar, alt = true, superKey = true)))

            val custom = KeyChord(BindingKey.F11, KeyModifiers.Ctrl or KeyModifiers.Shift)
            assertTrue(host.replace("launcher.toggle", listOf(custom)))
            assertEquals("launcher.toggle", host.match(event(Key.F11, ctrl = true, shift = true)))
            assertNull(host.match(event(Key.Spacebar, superKey = true)))
            assertNull(host.match(event(Key.Spacebar, alt = true)))
            assertTrue(host.replace("window.close", emptyList()))
            assertNull(host.match(event(Key.Q, superKey = true)))
            assertEquals(emptyList(), host.chords("window.close"))
        } finally {
            scope.close()
        }
        val reloaded = reload(tmp.resolve("state.preferences_pb"))
        assertEquals("launcher.toggle", reloaded.match(event(Key.F11, ctrl = true, shift = true)))
        assertNull(reloaded.match(event(Key.Spacebar, superKey = true)))
        assertNull(reloaded.match(event(Key.Q, superKey = true)))
    }

    @Test
    fun missingEntryUsesDefaultsWhileAnEmptyListDisables() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = store(scope)
            store.writeRaw("keybindings", """{"window.close":[],"launcher.toggle":[{"key":"F11","modifiers":9}],"unknown.action":[{"key":"Z"}]}""")
            val host = KeybindHost(entries, store)
            host.hydrate()
            assertNull(host.match(event(Key.Q, superKey = true)), "an explicit empty list disables")
            assertEquals("launcher.toggle", host.match(event(Key.F11, ctrl = true, shift = true)))
            assertEquals("drawer.windows.toggle", host.match(event(Key.W, superKey = true)))
        } finally {
            scope.close()
        }
    }

    @Test
    fun conflictsAreRejectedWithoutChangingTheAcceptedTable() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = store(scope)
            val host = KeybindHost(entries, store)
            host.hydrate()
            val before = host.actionOverrides
            assertFalse(host.replace("window.close", listOf(KeyChord(BindingKey.Spacebar, KeyModifiers.Super))))
            assertTrue(host.message?.contains("Toggle launcher") == true, host.message)
            assertEquals(before, host.actionOverrides)
            assertNull(store.raw("keybindings"), "a rejected edit writes nothing")
            assertEquals("window.close", host.match(event(Key.Q, superKey = true)))
            assertTrue(host.replace("launcher.toggle", listOf(KeyChord(BindingKey.F11))))
            assertTrue(host.replace("window.close", listOf(KeyChord(BindingKey.Spacebar, KeyModifiers.Super))))
            assertFalse(host.reset("launcher.toggle"), "a reset cannot collide with an override")
            assertTrue(host.resetAll())
            assertEquals("launcher.toggle", host.match(event(Key.Spacebar, superKey = true)))
            assertEquals("window.close", host.match(event(Key.Q, superKey = true)))
        } finally {
            scope.close()
        }
    }

    @Test
    fun invalidPayloadFallsBackAndASecondaryConflictUsesAllDefaults() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = store(scope)
            store.writeRaw("keybindings", """{"launcher.toggle":[{"key":"NotAKey","modifiers":4}],"window.close":[{"key":"Spacebar","modifiers":4}]}""")
            val host = KeybindHost(entries, store)
            host.hydrate()
            assertTrue(host.ready)
            assertTrue(host.message?.isNotEmpty() == true)
            assertEquals("launcher.toggle", host.match(event(Key.Spacebar, superKey = true)))
            assertEquals("window.close", host.match(event(Key.Q, superKey = true)))
            assertFalse(host.actionOverrides.containsKey("window.close"))
        } finally {
            scope.close()
        }
    }

    @Test
    fun brokenJsonUsesDefaultsAndDoesNotOverwriteTheStoredPayload() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = store(scope)
            store.writeRaw("keybindings", "{not json")
            val host = KeybindHost(entries, store)
            host.hydrate()
            assertTrue(host.message?.isNotEmpty() == true)
            assertEquals("launcher.toggle", host.match(event(Key.Spacebar, superKey = true)))
            assertEquals("{not json", store.raw("keybindings"))
        } finally {
            scope.close()
        }
        assertTrue(tmp.resolve("state.preferences_pb").toFile().exists())
    }

    @Test
    fun layoutSharingAndOwnerActivationAreExplicitAndConflictsRemainRejected() = runBlocking {
        val host = KeybindHost(entries, null)
        host.hydrate()
        assertEquals("layout.mainsub.shrink", host.match(event(Key.Minus, superKey = true), layout = "mainsub"))
        assertEquals("layout.niri.shrink", host.match(event(Key.Minus, superKey = true), layout = "niri"))
        assertNull(host.match(event(Key.Minus, superKey = true), layout = "grid"))
        assertNull(host.match(event(Key.Minus, superKey = true)))
        assertEquals("test.brightness.up", host.match(event(Key.BrightnessUp), owners = setOf("test.brightness")))
        assertNull(host.match(event(Key.BrightnessUp)))
        assertEquals("test.screenshot.capture", host.match(event(Key.PrintScreen), owners = setOf("test.screenshot")))
        assertFalse(host.replace("layout.mainsub.shrink", listOf(KeyChord(BindingKey.Spacebar, KeyModifiers.Super))))
        assertFalse(host.replace("layout.mainsub.grow", listOf(KeyChord(BindingKey.Minus, KeyModifiers.Super))))
    }

    @Test
    fun exactModifiersAndPressOnlyMatchingArePreserved() {
        val host = KeybindHost(entries, null)
        assertNull(host.match(event(Key.Spacebar)))
        assertNull(host.match(event(Key.Spacebar, ctrl = true, superKey = true)))
        assertNull(host.match(event(Key.Spacebar, superKey = true, shift = true)))
        assertNull(host.match(event(Key.Spacebar, superKey = true, type = KeyEventType.KeyUp)))
        assertEquals("launcher.toggle", host.match(event(Key.Spacebar, superKey = true, alt = true)))
    }

    @Test
    fun duplicateCatalogIdsAreRejectedBeforeAssociation() {
        assertFailsWith<IllegalArgumentException> { KeybindHost(entries + entries.first(), null) }
    }

    @Test
    fun hintUsesEffectiveOverridesAndDisabledCommandsHaveNoHint() = runBlocking {
        val host = KeybindHost(entries, null)
        host.hydrate()
        assertEquals("Mod+Space", host.hint("launcher.toggle"))
        assertTrue(host.replace("launcher.toggle", listOf(KeyChord(BindingKey.F11, KeyModifiers.Ctrl or KeyModifiers.Shift))))
        assertEquals("Ctrl+Shift+F11", host.primaryHint("launcher.toggle"))
        assertTrue(host.replace("launcher.toggle", emptyList()))
        assertNull(host.hint("launcher.toggle"))
        assertNull(host.hint("unknown.action"))
    }
}

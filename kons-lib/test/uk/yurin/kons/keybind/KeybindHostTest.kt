package uk.yurin.kons.keybind

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.display.DisplayEffectsHost
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.scope.Applications
import uk.yurin.kons.scope.InputMethods
import uk.yurin.kons.scope.ShellChrome
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.scope.MediaControls
import uk.yurin.kons.scope.Shortcuts
import uk.yurin.kons.scope.SystemControls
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
        override val inputMethod: InputMethods get() = error("Host commands do not use input methods")
        override val media: MediaControls get() = error("Host commands do not use media")
        override val system: SystemControls get() = error("Host commands do not use system")
        override val clipboard: uk.yurin.kons.scope.ClipboardControls get() = error("Host commands do not use clipboard")
    }
    private val dispatcher = KeybindDispatcher(commandScope) { handlers }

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
        val actionId = matchActionId(event, owners, layout) ?: return null
        return if (dispatcher.dispatchMatched(actionId)) lastActionId else null
    }

    private fun externalEntry(id: String, key: BindingKey = BindingKey.F12) = KeybindEntry(
        id = id,
        label = id,
        group = "External",
        defaultChords = listOf(KeyChord(key)),
        activation = KeybindActivation.GlobalWhenEnabled,
    )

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
        assertFalse(host.replace("launcher.toggle", listOf(KeyChord(BindingKey.Minus, KeyModifiers.Super))))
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

    @Test
    fun dispatcherOnlyExecutesMatchedIdsWithLiveHandlers() {
        assertFalse(dispatcher.dispatchMatched("unknown.action"))
        assertNull(lastActionId)
        assertTrue(dispatcher.dispatchMatched("launcher.toggle"))
        assertEquals("launcher.toggle", lastActionId)
        handlers.remove("window.close")
        assertFalse(dispatcher.dispatchMatched("window.close"))
        assertEquals("launcher.toggle", lastActionId)
    }

    @Test
    fun externalActionsAreLiveOnlyForTheirLeaseAndNeverBecomeStaticSettings() = runBlocking {
        val host = KeybindHost(entries, null)
        host.hydrate()
        val entry = externalEntry("portal.application.session.capture")
        val chords = mapOf(entry.id to entry.defaultChords)
        val lease = host.registerExternal("test.brightness", listOf(entry), chords).getOrThrow()
        assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), "niri"))
        assertNull(host.matchActionId(event(Key.BrightnessUp), emptySet(), null))
        assertEquals(entries, host.entries)
        assertTrue(host.actionOverrides.isEmpty())
        assertFalse(host.replace(entry.id, listOf(KeyChord(BindingKey.F11))))
        assertFalse(host.reset(entry.id))
        assertEquals(entry.defaultChords, host.chords(entry.id))

        lease.close()
        lease.close()
        assertNull(host.matchActionId(event(Key.F12), emptySet(), null))
        assertEquals(emptyList(), host.chords(entry.id))
        assertTrue(host.replaceExternal("test.brightness", chords).isFailure)
        val renewed = host.registerExternal("test.brightness", listOf(entry), chords).getOrThrow()
        lease.close()
        assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), null))
        renewed.close()
    }

    @Test
    fun externalValidationChecksDisabledAppletsEveryLayoutAndOtherExternalOwnersWithoutPublishing() {
        val host = KeybindHost(entries, null)
        val entry = externalEntry("portal.application.session.capture")
        val reserved = listOf(
            KeyChord(BindingKey.Spacebar, KeyModifiers.Super),
            KeyChord(BindingKey.Minus, KeyModifiers.Super),
            KeyChord(BindingKey.BrightnessUp),
        )
        for (chord in reserved) {
            val candidate = mapOf(entry.id to listOf(chord))
            assertTrue(host.validateExternal("application:session", listOf(entry), candidate).isFailure)
            assertTrue(host.registerExternal("application:session", listOf(entry), candidate).isFailure)
        }
        assertEquals("layout.niri.shrink", host.matchActionId(event(Key.Minus, superKey = true), emptySet(), "niri"))
        assertNull(host.matchActionId(event(Key.BrightnessUp), emptySet(), null))

        val chords = mapOf(entry.id to entry.defaultChords)
        assertTrue(host.validateExternal("application:session", listOf(entry), chords).isSuccess)
        assertNull(host.matchActionId(event(Key.F12), emptySet(), null), "validation does not reserve a chord")
        host.registerExternal("application:session", listOf(entry), chords).getOrThrow().use {
            val other = externalEntry("portal.application.other.capture")
            assertTrue(
                host.validateExternal("application:other", listOf(other), mapOf(other.id to other.defaultChords)).isFailure,
            )
            assertTrue(
                host.registerExternal("application:other", listOf(other), mapOf(other.id to other.defaultChords)).isFailure,
            )
            assertTrue(host.validateExternal("application:session", listOf(entry), chords).isSuccess)
            val proposed = mapOf(entry.id to listOf(KeyChord(BindingKey.F10)))
            assertTrue(host.validateExternal("application:session", listOf(entry), proposed).isSuccess)
            assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), null))
            assertNull(host.matchActionId(event(Key.F10), emptySet(), null))
            assertNull(host.message)
        }
    }

    @Test
    fun actionIdsAreExclusiveEvenWhenDisabledAndLiveOwnersCannotRegisterTwice() {
        val host = KeybindHost(entries, null)
        val staticId = externalEntry("launcher.toggle")
        assertTrue(
            host.registerExternal("application:one", listOf(staticId), mapOf(staticId.id to emptyList())).isFailure,
        )
        val entry = externalEntry("portal.application.one.capture")
        val disabled = mapOf(entry.id to emptyList<KeyChord>())
        host.registerExternal("application:one", listOf(entry), disabled).getOrThrow().use {
            assertTrue(host.registerExternal("application:two", listOf(entry), disabled).isFailure)
            assertTrue(host.validateExternal("application:two", listOf(entry), disabled).isFailure)
            val other = externalEntry("portal.application.two.capture", BindingKey.F10)
            assertTrue(
                host.registerExternal("application:one", listOf(other), mapOf(other.id to other.defaultChords)).isFailure,
            )
            assertTrue(host.registerExternal("application:two", listOf(entry, entry), disabled).isFailure)
            assertTrue(host.registerExternal("application:two", listOf(other), emptyMap()).isFailure)
            assertTrue(
                host.registerExternal(
                    "application:two",
                    listOf(other.copy(activation = KeybindActivation.ActiveLayout)),
                    mapOf(other.id to other.defaultChords),
                ).isFailure,
            )
        }
    }

    @Test
    fun sessionsOfOneApplicationReserveAndReleaseChordsIndependently() {
        val host = KeybindHost(entries, null)
        val first = externalEntry("portal.application.session-one.capture", BindingKey.F10)
        val second = externalEntry("portal.application.session-two.capture", BindingKey.F11)
        val firstLease = host.registerExternal(
            "application:session-one", listOf(first), mapOf(first.id to first.defaultChords),
        ).getOrThrow()
        host.registerExternal(
            "application:session-two", listOf(second), mapOf(second.id to second.defaultChords),
        ).getOrThrow().use {
            assertEquals(first.id, host.matchActionId(event(Key.F10), emptySet(), null))
            assertEquals(second.id, host.matchActionId(event(Key.F11), emptySet(), null))
            val releasedChord = mapOf(second.id to first.defaultChords)
            assertTrue(host.replaceExternal("application:session-two", releasedChord).isFailure)
            firstLease.close()
            assertTrue(host.replaceExternal("application:session-two", releasedChord).isSuccess)
            assertEquals(second.id, host.matchActionId(event(Key.F10), emptySet(), null))
            assertNull(host.matchActionId(event(Key.F11), emptySet(), null))
        }
        firstLease.close()
        assertNull(host.matchActionId(event(Key.F10), emptySet(), null))
    }

    @Test
    fun rejectedExternalReplacementRetainsItsCatalogAndTableWhileAcceptedReplacementReleasesOldChords() = runBlocking {
        val host = KeybindHost(entries, null)
        host.hydrate()
        val entry = externalEntry("portal.application.session.capture")
        host.registerExternal(
            "application:session", listOf(entry), mapOf(entry.id to entry.defaultChords),
        ).getOrThrow().use {
            val conflicting = mapOf(entry.id to listOf(KeyChord(BindingKey.Q, KeyModifiers.Super)))
            assertTrue(host.replaceExternal("application:session", conflicting).isFailure)
            assertTrue(host.replaceExternal("application:session", emptyMap()).isFailure)
            assertTrue(
                host.replaceExternal(
                    "application:session",
                    mapOf(entry.id to entry.defaultChords, "unowned.action" to emptyList()),
                ).isFailure,
            )
            assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), null))
            assertEquals(entry.defaultChords, host.chords(entry.id))
            assertEquals("window.close", host.match(event(Key.Q, superKey = true)))
            val replacement = mapOf(entry.id to listOf(KeyChord(BindingKey.F11)))
            assertTrue(host.replaceExternal("application:session", replacement).isSuccess)
            assertNull(host.matchActionId(event(Key.F12), emptySet(), null))
            assertEquals(entry.id, host.matchActionId(event(Key.F11), emptySet(), null))
            assertTrue(host.replace("window.close", listOf(KeyChord(BindingKey.F12))))
        }
        assertNull(host.matchActionId(event(Key.F11), emptySet(), null))
        assertEquals("window.close", host.match(event(Key.F12)))
    }

    @Test
    fun externalCatalogAndChordInputsAreSnapshottedAtRegistrationAndReplacement() {
        val host = KeybindHost(entries, null)
        val entry = externalEntry("portal.application.session.capture")
        val catalog = mutableListOf(entry)
        val initial = mutableListOf(KeyChord(BindingKey.F12))
        val chords = mutableMapOf<String, List<KeyChord>>(entry.id to initial)
        host.registerExternal("application:session", catalog, chords).getOrThrow().use {
            catalog.clear()
            initial.clear()
            chords.clear()
            assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), null))
            assertEquals(entry.defaultChords, host.chords(entry.id))
            val next = mutableListOf(KeyChord(BindingKey.F11))
            val replacement = mutableMapOf<String, List<KeyChord>>(entry.id to next)
            assertTrue(host.replaceExternal("application:session", replacement).isSuccess)
            next.clear()
            replacement.clear()
            assertEquals(entry.id, host.matchActionId(event(Key.F11), emptySet(), null))
            assertEquals(listOf(KeyChord(BindingKey.F11)), host.chords(entry.id))
        }
    }

    @Test
    fun staticGlobalAppletAndLayoutEditsRespectExternalReservations() = runBlocking {
        val host = KeybindHost(entries, null)
        host.hydrate()
        val entry = externalEntry("portal.application.session.capture")
        host.registerExternal(
            "application:session", listOf(entry), mapOf(entry.id to entry.defaultChords),
        ).getOrThrow().use {
            for (id in listOf("launcher.toggle", "test.brightness.up", "layout.niri.grow")) {
                assertFalse(host.replace(id, entry.defaultChords))
            }
            assertTrue(host.actionOverrides.isEmpty())
            assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), null))
            assertEquals("launcher.toggle", host.match(event(Key.Spacebar, superKey = true)))
        }
        assertTrue(host.replace("launcher.toggle", entry.defaultChords))
        assertEquals("launcher.toggle", host.match(event(Key.F12)))
    }

    @Test
    fun staticResetAndRehydrationCannotClobberAnExternalReservationOfAFormerDefault() = runBlocking {
        val host = KeybindHost(entries, null)
        host.hydrate()
        assertTrue(host.replace("launcher.toggle", listOf(KeyChord(BindingKey.F11))))
        val entry = externalEntry("portal.application.session.capture")
        val reserved = mapOf(entry.id to listOf(KeyChord(BindingKey.Spacebar, KeyModifiers.Super)))
        host.registerExternal("application:session", listOf(entry), reserved).getOrThrow().use {
            assertFalse(host.reset("launcher.toggle"))
            assertFalse(host.resetAll())
            host.hydrate()
            assertEquals("launcher.toggle", host.match(event(Key.F11)))
            assertEquals(entry.id, host.matchActionId(event(Key.Spacebar, superKey = true), emptySet(), null))
            assertEquals(mapOf("launcher.toggle" to listOf(KeyChord(BindingKey.F11))), host.actionOverrides)
        }
        assertTrue(host.resetAll())
        assertEquals("launcher.toggle", host.match(event(Key.Spacebar, superKey = true)))
    }

    @Test
    fun hydrationAndStaticPersistenceKeepExternalRoutingButNeverPersistExternalActions() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = store(scope)
            val entry = externalEntry("portal.application.session.capture")
            store.writeRaw(
                "keybindings",
                """{"launcher.toggle":[{"key":"F11"}],"${entry.id}":[{"key":"F9"}]}""",
            )
            val host = KeybindHost(entries, store)
            host.registerExternal(
                "application:session", listOf(entry), mapOf(entry.id to entry.defaultChords),
            ).getOrThrow().use {
                host.hydrate()
                assertEquals("launcher.toggle", host.match(event(Key.F11)))
                assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), null))
                assertNull(host.matchActionId(event(Key.F9), emptySet(), null))
                assertEquals(setOf("launcher.toggle"), host.actionOverrides.keys)
                assertTrue(
                    host.replaceExternal(
                        "application:session", mapOf(entry.id to listOf(KeyChord(BindingKey.F10))),
                    ).isSuccess,
                )
                assertTrue(host.replace("window.close", listOf(KeyChord(BindingKey.F8))))
                val raw = assertNotNull(store.raw("keybindings"))
                val persisted = Json.parseToJsonElement(raw) as JsonObject
                assertEquals(setOf("launcher.toggle", "window.close"), persisted.keys)
                assertEquals(entries, host.entries)
                assertEquals(entry.id, host.matchActionId(event(Key.F10), emptySet(), null))
                assertTrue(host.resetAll())
                assertEquals("{}", store.raw("keybindings"))
                assertEquals(entry.id, host.matchActionId(event(Key.F10), emptySet(), null))
                host.hydrate()
                assertEquals(entry.id, host.matchActionId(event(Key.F10), emptySet(), null))
            }
            assertEquals("{}", store.raw("keybindings"))
            assertNull(host.matchActionId(event(Key.F10), emptySet(), null))
        } finally {
            scope.close()
        }
    }

    @Test
    fun suspendedStaticPersistenceCannotRestoreReplacedRemovedOrMissingExternalRegistrations() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope, produceFile = { tmp.resolve("gated-write.preferences_pb").toFile() },
        )
        val store = PreferenceStore(scope, object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = dataStore.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                entered.complete(Unit)
                resume.await()
                return dataStore.updateData(transform)
            }
        })
        try {
            val host = KeybindHost(entries, store)
            host.hydrate()
            val removed = externalEntry("portal.application.removed.capture", BindingKey.F8)
            val replaced = externalEntry("portal.application.replaced.capture", BindingKey.F9)
            val added = externalEntry("portal.application.added.capture", BindingKey.F10)
            val removedLease = host.registerExternal(
                "application:removed", listOf(removed), mapOf(removed.id to removed.defaultChords),
            ).getOrThrow()
            host.registerExternal(
                "application:replaced", listOf(replaced), mapOf(replaced.id to replaced.defaultChords),
            ).getOrThrow().use {
                val commit = async(start = CoroutineStart.UNDISPATCHED) {
                    host.replace("launcher.toggle", listOf(KeyChord(BindingKey.F11)))
                }
                withTimeout(5_000) { entered.await() }
                assertTrue(host.saving)
                assertEquals("launcher.toggle", host.match(event(Key.F11)))
                removedLease.close()
                assertTrue(
                    host.replaceExternal(
                        "application:replaced", mapOf(replaced.id to listOf(KeyChord(BindingKey.F12))),
                    ).isSuccess,
                )
                host.registerExternal(
                    "application:added", listOf(added), mapOf(added.id to added.defaultChords),
                ).getOrThrow().use {
                    resume.complete(Unit)
                    assertTrue(withTimeout(5_000) { commit.await() })
                    assertFalse(host.saving)
                    assertNull(host.matchActionId(event(Key.F8), emptySet(), null))
                    assertNull(host.matchActionId(event(Key.F9), emptySet(), null))
                    assertEquals(replaced.id, host.matchActionId(event(Key.F12), emptySet(), null))
                    assertEquals(added.id, host.matchActionId(event(Key.F10), emptySet(), null))
                    assertEquals("launcher.toggle", host.match(event(Key.F11)))
                }
            }
        } finally {
            resume.complete(Unit)
            scope.close()
        }
    }

    @Test
    fun suspendedHydrationCompilesExternalRegistrationsCreatedAfterItsReadStarted() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope, produceFile = { tmp.resolve("gated-read.preferences_pb").toFile() },
        )
        val store = PreferenceStore(scope, object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow {
                entered.complete(Unit)
                resume.await()
                emitAll(dataStore.data)
            }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                dataStore.updateData(transform)
        })
        try {
            store.writeRaw("keybindings", """{"launcher.toggle":[{"key":"F11"}]}""")
            val host = KeybindHost(entries, store)
            val hydration = async(start = CoroutineStart.UNDISPATCHED) { host.hydrate() }
            withTimeout(5_000) { entered.await() }
            val entry = externalEntry("portal.application.session.capture")
            host.registerExternal(
                "application:session", listOf(entry), mapOf(entry.id to entry.defaultChords),
            ).getOrThrow().use {
                resume.complete(Unit)
                withTimeout(5_000) { hydration.await() }
                assertEquals("launcher.toggle", host.match(event(Key.F11)))
                assertEquals(entry.id, host.matchActionId(event(Key.F12), emptySet(), null))
            }
        } finally {
            resume.complete(Unit)
            scope.close()
        }
    }

    @Test
    fun primaryHintChordCollapsesSuperAltPairsToTypedModKeycap() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val host = KeybindHost(entries, store(scope))
            host.hydrate()
            val expectedModSpace = KeycapChord(
                listOf(Keycap.Special(SpecialKey.Mod), Keycap.Special(SpecialKey.Space)),
            )
            assertEquals(expectedModSpace, host.primaryHintChord("launcher.toggle"))
            assertEquals(expectedModSpace, host.chord("launcher.toggle"))
            assertEquals("Mod+Space", host.primaryHint("launcher.toggle"))
            assertEquals(
                KeycapChord(listOf(Keycap.Special(SpecialKey.PrintScreen))),
                host.primaryHintChord("test.screenshot.capture"),
            )
            assertTrue(host.replace("launcher.toggle", emptyList()))
            assertNull(host.primaryHintChord("launcher.toggle"))
            assertNull(host.chord("launcher.toggle"))
        } finally {
            scope.close()
        }
    }
}

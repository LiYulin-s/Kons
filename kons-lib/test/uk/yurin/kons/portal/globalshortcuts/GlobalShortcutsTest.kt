package uk.yurin.kons.portal.globalshortcuts

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.io.IOException
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeyModifiers
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.runtime.KeyBindingEvent
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.support.PrivatePortalBus

class GlobalShortcutsTest {
    @TempDir lateinit var temporary: Path

    @Test
    fun explicitApprovalSeparatesPriorAndCurrentListsAndSurvivesARealStoreRestart() = runBlocking {
        withTimeout(45_000) {
            val file = temporary.resolve("approved.preferences_pb")
            withShortcutWireFixture(file) {
                val original = """{"org.example.Shortcuts":{"prior":{"description":"Earlier shortcut","chords":[{"key":"F8","modifiers":0}]},"capture":{"description":"Earlier capture","chords":[{"key":"F9","modifiers":0}]}}}"""
                preferences.writeRaw(mapOf(ShortcutPreferencesKey to original, "unrelated.setting" to "untouched"))
                val session = create("org.example.Shortcuts")
                assertEquals(
                    listOf(row("prior", "Earlier shortcut", "F8"), row("capture", "Earlier capture", "F9")),
                    list(session),
                )
                assertNull(onOwner { dialogs.prompt.value })
                assertNull(matched(chord(BindingKey.F9)), "saved preferences alone do not install a runtime route")

                val request = bind(session, definition("capture", "Current capture", "CTRL+F10"))
                val prompt = prompt(request.handle)
                assertEquals(session.handle, prompt.identity.sessionHandle)
                assertEquals(session.appId, prompt.identity.appId)
                assertEquals("wayland:shortcut-parent", prompt.identity.parentWindow)
                assertFalse(prompt.configuring)
                assertEquals(listOf(chord(BindingKey.F9)), onOwner { prompt.model.state.value.shortcuts.single().chords })
                assertFalse(request.reply.isCompleted, "an application-supplied suggestion is not consent")
                assertEquals(emptyList(), list(session), "after Bind starts, List reports this session rather than unrelated saved definitions")
                assertEquals(original, preferences.raw(ShortcutPreferencesKey))
                assertNull(matched(chord(BindingKey.F9)))
                assertTrue(tokenRequests.isEmpty())

                onOwner { prompt.model.setChords("capture", listOf(chord(BindingKey.F11, KeyModifiers.Ctrl))) }
                approve(prompt)
                assertShortcutReply(request.reply.await(), listOf(row("capture", "Current capture", "Ctrl+F11")))
                assertRequestGone(request.handle)
                assertEquals(listOf(row("capture", "Current capture", "Ctrl+F11")), list(session))
                assertEquals(action(session, "capture"), matched(chord(BindingKey.F11, KeyModifiers.Ctrl)))
                assertNull(matched(chord(BindingKey.F9)))
                assertEquals("untouched", preferences.raw("unrelated.setting"))

                val duplicate = bind(session, definition("replacement", "Must not bind twice", "F12"))
                assertEquals(InvalidArgument, assertFailsWith<DbusFailure> { duplicate.reply.await() }.name)
                assertRequestGone(duplicate.handle)
                assertNull(onOwner { dialogs.prompt.value })

                val other = create(session.appId)
                assertEquals(
                    listOf(row("prior", "Earlier shortcut", "F8"), row("capture", "Current capture", "Ctrl+F11")),
                    list(other),
                )
                val saved = savedApplication(session.appId)
                assertEquals(setOf("prior", "capture"), saved.keys)
                assertStored(saved.getValue("capture"), "Current capture", "F11", KeyModifiers.Ctrl)
                assertTrue(tokenRequests.isEmpty(), "Create, List, drafts and approval must not create native tokens")
                assertNoShortcutSignals(frontend)
                assertNoShortcutSignals(stranger)
            }
            withShortcutWireFixture(file) {
                val session = create("org.example.Shortcuts")
                assertEquals(
                    listOf(row("prior", "Earlier shortcut", "F8"), row("capture", "Current capture", "Ctrl+F11")),
                    list(session),
                )
                assertEquals("untouched", preferences.raw("unrelated.setting"))
                assertNull(matched(chord(BindingKey.F11, KeyModifiers.Ctrl)), "reopening the store does not bypass a new session's approval")
            }
        }
    }

    @Test
    fun explicitCancelAndRequestCloseConsumeTheOnlyBindWithoutWritingOrInstallingRoutes() = wireTest("cancelled") {
        for (closeThroughBus in listOf(false, true)) {
            val session = create("org.example.Cancelled")
            val request = bind(session, definition("capture", "Cancelled capture", "F9"))
            val prompt = prompt(request.handle)
            assertFalse(request.reply.isCompleted)
            assertEquals(emptyList(), list(session))
            assertNull(matched(chord(BindingKey.F9)))
            assertEquals(AccessDenied, assertFailsWith<DbusFailure> {
                closeRequest(request.handle, stranger)
            }.name)
            assertFalse(request.reply.isCompleted, "another connection cannot cancel the frontend's request")
            if (closeThroughBus) closeRequest(request.handle)
            else onOwner { dialogs.complete(prompt.identity.handle, PortalDecision.Cancelled) }
            assertResponse(request.reply.await(), 1u)
            assertRequestGone(request.handle)
            assertNull(onOwner { dialogs.prompt.value })
            assertEquals(emptyList(), list(session))
            assertNull(matched(chord(BindingKey.F9)))
            assertNull(preferences.raw(ShortcutPreferencesKey))
            val retry = bind(session, definition("capture", "Retry", "F10"))
            assertEquals(InvalidArgument, assertFailsWith<DbusFailure> { retry.reply.await() }.name)
            assertRequestGone(retry.handle)
            closeSession(session)
            assertSessionClosed(frontend, session)
        }
        assertTrue(tokenRequests.isEmpty())
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
    }

    @Test
    fun unsupportedPreferredTriggersRemainEditableOrCanBeExplicitlyDisabled() = wireTest("unsupported") {
        val session = create("org.example.Unsupported")
        val request = bind(
            session,
            definition("editable", "Choose a supported key", "NUM+F9"),
            definition("disabled", "Unavailable key", "CTRL+NoSuchKeysym"),
        )
        val prompt = prompt(request.handle)
        onOwner {
            val initial = prompt.model.state.value
            assertFalse(initial.canConfirm)
            assertTrue(initial.shortcuts.all { it.enabled && it.needsKeySelection && it.chords.isEmpty() })
            assertEquals(listOf("NUM+F9", "CTRL+NoSuchKeysym"), initial.shortcuts.map { it.preferredTrigger })
            assertNull(prompt.model.approvedChords())
            prompt.model.setChords("editable", listOf(chord(BindingKey.F10, KeyModifiers.Ctrl)))
            assertFalse(prompt.model.state.value.canConfirm)
            prompt.model.setEnabled("disabled", false)
            assertTrue(prompt.model.state.value.canConfirm)
            assertEquals(emptyList(), assertNotNull(prompt.model.approvedChords())["disabled"])
        }
        assertNull(preferences.raw(ShortcutPreferencesKey))
        assertNull(matched(chord(BindingKey.F10, KeyModifiers.Ctrl)))
        approve(prompt)
        assertShortcutReply(request.reply.await(), listOf(row("editable", "Choose a supported key", "Ctrl+F10")))
        assertEquals(listOf(row("editable", "Choose a supported key", "Ctrl+F10")), list(session))
        val saved = savedApplication(session.appId)
        assertEquals(JsonArray(emptyList()), saved.getValue("disabled").jsonObject.getValue("chords"))
        assertEquals(action(session, "editable"), matched(chord(BindingKey.F10, KeyModifiers.Ctrl)))
        assertNull(onOwner { controller.activate(action(session, "disabled"), KeyBindingEvent(1L, 67, 10uL)) })
        assertTrue(tokenRequests.isEmpty())
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
    }

    @Test
    fun twoSessionsForTheSameAppCannotStealAChordAndClosingTheOwnerFreesIt() = wireTest("conflict") {
        val first = create("org.example.SharedApp")
        bindAndApprove(first, "capture", "First capture", "F9", "F9")
        val savedBefore = preferences.raw(ShortcutPreferencesKey)
        val second = create(first.appId)
        assertEquals(listOf(row("capture", "First capture", "F9")), list(second))
        val request = bind(second, definition("capture", "Second capture", "F9"))
        val prompt = prompt(request.handle)
        onOwner {
            assertFalse(prompt.model.state.value.canConfirm)
            assertNotNull(prompt.model.state.value.error)
            assertNull(prompt.model.approvedChords())
            // The protocol must also validate a forged approval that bypasses the editor's disabled button.
            dialogs.complete(request.handle, PortalDecision.GlobalShortcuts(mapOf("capture" to listOf(chord(BindingKey.F9)))))
        }
        assertResponse(request.reply.await(), 2u)
        assertRequestGone(request.handle)
        assertEquals(savedBefore, preferences.raw(ShortcutPreferencesKey))
        assertEquals(action(first, "capture"), matched(chord(BindingKey.F9)))
        assertEquals(emptyList(), list(second))

        val configure = configure(second)
        val edit = prompt(second.handle)
        onOwner { edit.model.setChords("capture", listOf(chord(BindingKey.F10))) }
        approve(edit)
        assertEmptyReply(configure.await())
        assertChanged(frontend, second, listOf(row("capture", "Second capture", "F10")))
        assertEquals(action(first, "capture"), matched(chord(BindingKey.F9)))
        assertEquals(action(second, "capture"), matched(chord(BindingKey.F10)))

        closeSession(first)
        assertSessionClosed(frontend, first)
        val reuse = configure(second)
        val reusePrompt = prompt(second.handle)
        onOwner { reusePrompt.model.setChords("capture", listOf(chord(BindingKey.F9))) }
        approve(reusePrompt)
        assertEmptyReply(reuse.await())
        assertChanged(frontend, second, listOf(row("capture", "Second capture", "F9")))
        assertEquals(action(second, "capture"), matched(chord(BindingKey.F9)))
        assertNull(matched(chord(BindingKey.F10)))
        assertTrue(tokenRequests.isEmpty())
        assertNoShortcutSignals(stranger)
    }

    @Test
    fun corruptRawPreferencesStayUntouchedUntilExplicitCommitAndAnonymousSessionsStayInMemory() = wireTest("corrupt") {
        val corrupt = "  {\"org.example.Broken\": {\"capture\": {\"description\":\"broken\",\"chords\":[{\"key\":\"NotAKey\",\"modifiers\":0}]}}}  "
        preferences.writeRaw(mapOf(ShortcutPreferencesKey to corrupt, "other.slice" to "keep this byte-for-byte"))
        val cancelled = create("org.example.Broken")
        assertEquals(emptyList(), list(cancelled))
        assertNotNull(onOwner { controller.preferenceMessage })
        val rejected = bind(cancelled, definition("capture", "Repair only with consent", "F9"))
        val rejectedPrompt = prompt(rejected.handle)
        assertEquals(corrupt, preferences.raw(ShortcutPreferencesKey))
        onOwner { dialogs.complete(rejectedPrompt.identity.handle, PortalDecision.Cancelled) }
        assertResponse(rejected.reply.await(), 1u)
        assertEquals(corrupt, preferences.raw(ShortcutPreferencesKey))

        val anonymous = create("")
        bindAndApprove(anonymous, "capture", "Anonymous capture", "F10", "F10")
        assertEquals(listOf(row("capture", "Anonymous capture", "F10")), list(anonymous))
        assertEquals(corrupt, preferences.raw(ShortcutPreferencesKey))
        val configure = configure(anonymous)
        val anonymousEdit = prompt(anonymous.handle)
        onOwner { anonymousEdit.model.setChords("capture", listOf(chord(BindingKey.F11))) }
        approve(anonymousEdit)
        assertEmptyReply(configure.await())
        assertChanged(frontend, anonymous, listOf(row("capture", "Anonymous capture", "F11")))
        assertEquals(corrupt, preferences.raw(ShortcutPreferencesKey), "anonymous approval must not repair or rewrite another app's corrupt payload")
        closeSession(anonymous)
        assertSessionClosed(frontend, anonymous)
        assertNull(matched(chord(BindingKey.F11)))
        val freshAnonymous = create("")
        assertEquals(emptyList(), list(freshAnonymous))

        val repaired = create("org.example.Broken")
        val accepted = bind(repaired, definition("capture", "Explicit repair", "F9"))
        val repairPrompt = prompt(accepted.handle)
        assertEquals(corrupt, preferences.raw(ShortcutPreferencesKey))
        approve(repairPrompt)
        assertShortcutReply(accepted.reply.await(), listOf(row("capture", "Explicit repair", "F9")))
        assertStored(savedApplication(repaired.appId).getValue("capture"), "Explicit repair", "F9", 0)
        assertEquals(setOf(repaired.appId), Json.parseToJsonElement(assertNotNull(preferences.raw(ShortcutPreferencesKey))).jsonObject.keys)
        assertEquals("keep this byte-for-byte", preferences.raw("other.slice"))
        assertNull(onOwner { controller.preferenceMessage })
        assertTrue(tokenRequests.isEmpty())
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
    }

    @Test
    fun configureUsesOnlyTheSessionAndPublishesChangedAfterCommitButNotOnCancel() = wireTest("configure") {
        val session = create("org.example.Configure")
        bindAndApprove(session, "capture", "Configurable capture", "F9", "F9")
        val original = preferences.raw(ShortcutPreferencesKey)
        val cancelled = configure(session)
        val prompt = prompt(session.handle)
        assertTrue(prompt.configuring)
        assertEquals(session.handle, prompt.identity.handle)
        assertEquals(session.handle, prompt.identity.sessionHandle)
        assertEquals(session.appId, prompt.identity.appId)
        assertEquals(UnknownInterface, assertFailsWith<DbusFailure> { closeRequest(session.handle) }.name)
        assertEquals(AccessDenied, assertFailsWith<DbusFailure> { closeSession(session, stranger) }.name)
        onOwner { prompt.model.setChords("capture", listOf(chord(BindingKey.F10))) }
        assertFalse(cancelled.isCompleted)
        assertEquals(original, preferences.raw(ShortcutPreferencesKey))
        assertEquals(action(session, "capture"), matched(chord(BindingKey.F9)))
        assertNull(matched(chord(BindingKey.F10)))
        assertTrue(tokenRequests.isEmpty())
        onOwner { dialogs.complete(session.handle, PortalDecision.Cancelled) }
        assertEmptyReply(cancelled.await())
        assertEquals(original, preferences.raw(ShortcutPreferencesKey))
        assertEquals(listOf(row("capture", "Configurable capture", "F9")), list(session))
        // A subsequent real press is an ordered signal barrier: a cancelled Configure cannot hide a Changed before it.
        val lease = assertNotNull(press(chord(BindingKey.F9), 30uL))
        assertActivation(frontend, session, "capture", 30uL, "native-token-1")
        onOwner { lease.deactivate(31uL) }
        assertDeactivation(frontend, session, "capture", 31uL)

        val accepted = configure(session)
        val edit = prompt(session.handle)
        onOwner { edit.model.setChords("capture", listOf(chord(BindingKey.F11))) }
        approve(edit)
        assertEmptyReply(accepted.await())
        assertChanged(frontend, session, listOf(row("capture", "Configurable capture", "F11")))
        assertEquals(listOf(row("capture", "Configurable capture", "F11")), list(session))
        assertStored(savedApplication(session.appId).getValue("capture"), "Configurable capture", "F11", 0)
        assertNull(matched(chord(BindingKey.F9)))
        assertEquals(action(session, "capture"), matched(chord(BindingKey.F11)))
        assertEquals(listOf(session.appId), tokenRequests)
        onOwner {
            assertEquals(listOf(session.handle, session.handle), preparedDialogs.map { it.handle })
            assertEquals(2, closedDialogParents)
        }
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
    }

    @Test
    fun realActivationSignalsTargetTheFrontendAndKeepExactIdentityUnsignedTimeAndPressOnlyTokens() = wireTest("activation") {
        val first = create("org.example.Activation:α")
        val id = "capture:/画面"
        bindAndApprove(first, id, "Capture one", "CTRL+F9", "Ctrl+F9")
        val second = create("org.example.Other")
        bindAndApprove(second, "capture", "Capture two", "F10", "F10")
        val expectedAction = "portal:" + listOf(first.appId, id, first.handle).joinToString(":") {
            Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray(Charsets.UTF_8))
        }
        assertEquals(expectedAction, action(first, id))
        assertEquals(expectedAction, matched(chord(BindingKey.F9, KeyModifiers.Ctrl)))
        assertTrue(tokenRequests.isEmpty())
        val pressedAt = 0x8000_0000_0000_0040uL
        val releasedAt = pressedAt + 11uL
        val lease = assertNotNull(press(chord(BindingKey.F9, KeyModifiers.Ctrl), pressedAt))
        assertEquals(first.handle, lease.sessionHandle)
        assertEquals(id, lease.shortcutId)
        assertActivation(frontend, first, id, pressedAt, "native-token-1")
        assertNoShortcutSignals(stranger)
        onOwner {
            lease.deactivate(releasedAt)
            lease.deactivate(releasedAt + 1uL)
        }
        assertDeactivation(frontend, first, id, releasedAt)
        assertTrue(lease.deactivated)
        assertEquals(listOf(first.appId), tokenRequests)

        val other = assertNotNull(press(chord(BindingKey.F10), releasedAt + 20uL, deviceId = 9L))
        assertActivation(frontend, second, "capture", releasedAt + 20uL, "native-token-2")
        onOwner { other.deactivate(releasedAt + 25uL) }
        assertDeactivation(frontend, second, "capture", releasedAt + 25uL)
        assertEquals(listOf(first.appId, second.appId), tokenRequests)
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
    }

    @Test
    fun reconfigureAndSessionCloseEndOriginalLeasesOnceAndRejectStaleActionRoutes() = wireTest("leases") {
        val session = create("org.example.Leases")
        val request = bind(
            session,
            definition("old", "Original held shortcut", "F9"),
            definition("next", "Replacement shortcut", "NUM+F10"),
        )
        val initial = prompt(request.handle)
        onOwner { initial.model.setEnabled("next", false) }
        approve(initial)
        assertShortcutReply(request.reply.await(), listOf(row("old", "Original held shortcut", "F9")))
        val oldAction = action(session, "old")
        val original = assertNotNull(press(chord(BindingKey.F9), 100uL))
        assertActivation(frontend, session, "old", 100uL, "native-token-1")
        val configure = configure(session)
        val edit = prompt(session.handle)
        onOwner {
            nativeTime = 110uL
            edit.model.setEnabled("old", false)
            edit.model.setChords("next", listOf(chord(BindingKey.F11)))
        }
        approve(edit)
        assertEmptyReply(configure.await())
        assertDeactivation(frontend, session, "old", 110uL)
        assertChanged(frontend, session, listOf(row("next", "Replacement shortcut", "F11")))
        assertTrue(original.deactivated)
        assertNull(matched(chord(BindingKey.F9)))
        onOwner {
            original.deactivate(120uL)
            assertNull(controller.activate(oldAction, KeyBindingEvent(1L, 67, 121uL)), "a cached route to a newly disabled shortcut is stale")
        }
        val replacement = assertNotNull(press(chord(BindingKey.F11), 130uL))
        assertActivation(frontend, session, "next", 130uL, "native-token-2")
        onOwner { nativeTime = 140uL }
        closeSession(session)
        assertDeactivation(frontend, session, "next", 140uL)
        assertSessionClosed(frontend, session)
        assertTrue(replacement.deactivated)
        onOwner {
            original.deactivate(150uL)
            replacement.deactivate(151uL)
            assertNull(controller.activate(action(session, "next"), KeyBindingEvent(1L, 87, 152uL)))
            assertFalse(controller.containsAction(oldAction))
        }
        assertNull(matched(chord(BindingKey.F11)))
        assertEquals(UnknownObject, assertFailsWith<DbusFailure> { closeSession(session) }.name)
        assertEquals(InvalidArgument, assertFailsWith<DbusFailure> { list(session) }.name)
        assertEquals(listOf(session.appId, session.appId), tokenRequests)
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
        assertNoClosedSignals(frontend)
    }

    @Test
    fun backendShutdownDrainsTheTerminalReleaseBeforeClosedWhenTheSignalAttachmentIsAlreadySealed() = wireTest("shutdown-order") {
        val session = create("org.example.Shutdown")
        bindAndApprove(session, "capture", "Held through shutdown", "F9", "F9")
        val lease = assertNotNull(press(chord(BindingKey.F9), 100uL))
        assertActivation(frontend, session, "capture", 100uL, "native-token-1")
        onOwner { nativeTime = 110uL }
        closeBackend()
        assertDeactivation(frontend, session, "capture", 110uL)
        assertSessionClosed(frontend, session)
        assertEquals(listOf("Activated", "Deactivated", "Closed"), List(3) { frontend.ordered.receive().member },
            "The original wire order, not reads from separate signal channels, must put Deactivated before Closed")
        assertTrue(lease.deactivated)
        assertNull(matched(chord(BindingKey.F9)))
        onOwner { lease.deactivate(120uL) }
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
        assertNoClosedSignals(frontend)
    }

    @Test
    fun failedCommitKeepsTheOriginalTableAndDiskAndNeverPublishesChangedOrTokensForReservations() = wireTest("failed-commit") {
        val session = create("org.example.FailedCommit")
        bindAndApprove(session, "capture", "Durable capture", "F9", "F9")
        val before = preferences.raw(ShortcutPreferencesKey)
        val lease = assertNotNull(press(chord(BindingKey.F9), 10uL))
        assertActivation(frontend, session, "capture", 10uL, "native-token-1")
        val gate = writes.arm()
        try {
            val configure = configure(session)
            val edit = prompt(session.handle)
            onOwner {
                nativeTime = 20uL
                edit.model.setChords("capture", listOf(chord(BindingKey.F10)))
            }
            approve(edit)
            gate.entered.await()
            assertDeactivation(frontend, session, "capture", 20uL)
            assertTrue(lease.deactivated)
            assertFalse(configure.isCompleted, "a UI decision is not a successful DataStore commit")
            assertEquals(before, preferences.raw(ShortcutPreferencesKey))
            assertEquals(listOf(row("capture", "Durable capture", "F9")), list(session))
            assertNull(press(chord(BindingKey.F9), 21uL), "the old reservation is swallowed during IO, not activated")
            assertNull(press(chord(BindingKey.F10), 22uL), "the candidate reservation must not create a native token before commit")
            assertEquals(listOf(session.appId), tokenRequests)
            gate.release.complete(IOException("intentional shortcut preference write failure"))
            assertEmptyReply(configure.await())
            assertEquals(before, preferences.raw(ShortcutPreferencesKey))
            assertEquals(listOf(row("capture", "Durable capture", "F9")), list(session))
            assertEquals(action(session, "capture"), matched(chord(BindingKey.F9)))
            assertNull(matched(chord(BindingKey.F10)))
            val restored = assertNotNull(press(chord(BindingKey.F9), 30uL))
            assertActivation(frontend, session, "capture", 30uL, "native-token-2")
            onOwner {
                lease.deactivate(31uL)
                restored.deactivate(32uL)
            }
            assertDeactivation(frontend, session, "capture", 32uL)
            assertNoShortcutSignals(frontend)
            assertNoShortcutSignals(stranger)
        } finally {
            gate.release.complete(null)
        }
    }

    @Test
    fun closingARequestDuringSuspendedPersistenceCancelsItsCommitAndRemovesReservedRoutes() = wireTest("cancel-commit") {
        preferences.writeRaw("unrelated.setting", "preserved")
        val session = create("org.example.CancelCommit")
        val gate = writes.arm()
        try {
            val request = bind(session, definition("capture", "Never committed", "F12"))
            approve(prompt(request.handle))
            gate.entered.await()
            assertFalse(request.reply.isCompleted)
            assertNull(preferences.raw(ShortcutPreferencesKey))
            assertNull(press(chord(BindingKey.F12), 10uL))
            closeRequest(request.handle)
            assertResponse(request.reply.await(), 1u)
            assertRequestGone(request.handle)
            gate.release.complete(null)
            assertNull(preferences.raw(ShortcutPreferencesKey))
            assertEquals("preserved", preferences.raw("unrelated.setting"))
            assertEquals(emptyList(), list(session))
            assertNull(matched(chord(BindingKey.F12)))
            assertNull(onOwner { controller.activate(action(session, "capture"), KeyBindingEvent(1L, 88, 11uL)) })
            assertTrue(tokenRequests.isEmpty())
            assertNoShortcutSignals(frontend)
            assertNoShortcutSignals(stranger)
        } finally {
            gate.release.complete(null)
        }
    }

    @Test
    fun frontendOwnershipLossClosesSessionsCancelsRequestsAndDoesNotTransferOldRoutesToTheNewOwner() = wireTest("owner-loss") {
        val active = create("org.example.Owner")
        bindAndApprove(active, "capture", "Owned capture", "F9", "F9")
        val pending = create("org.example.Pending")
        val request = bind(pending, definition("capture", "Pending capture", "F10"))
        prompt(request.handle)
        val lease = assertNotNull(press(chord(BindingKey.F9), 100uL))
        assertActivation(frontend, active, "capture", 100uL, "native-token-1")
        onOwner { nativeTime = 110uL }
        assertEquals(1u, withContext(Dispatchers.IO) { frontend.bus.releaseName(FrontendName) })
        assertResponse(request.reply.await(), 1u)
        assertDeactivation(frontend, active, "capture", 110uL)
        val closed = setOf(receiveClosed(frontend).path, receiveClosed(frontend).path)
        assertEquals(setOf(active.handle, pending.handle), closed)
        assertTrue(lease.deactivated)
        assertRequestGone(request.handle)
        assertNull(matched(chord(BindingKey.F9)))
        assertNull(matched(chord(BindingKey.F10)))
        assertEquals(1u, withContext(Dispatchers.IO) { stranger.bus.requestName(FrontendName) })
        assertEquals(AccessDenied, assertFailsWith<DbusFailure> { create("org.example.OldFrontend") }.name)
        assertEquals(InvalidArgument, assertFailsWith<DbusFailure> { list(active, stranger) }.name)
        val successor = create(active.appId, stranger)
        assertEquals(listOf(row("capture", "Owned capture", "F9")), list(successor, stranger))
        bindAndApprove(successor, "capture", "Successor capture", "F9", "F9", stranger)
        val successorLease = assertNotNull(press(chord(BindingKey.F9), 120uL))
        assertActivation(stranger, successor, "capture", 120uL, "native-token-2")
        onOwner {
            lease.deactivate(125uL)
            successorLease.deactivate(130uL)
            assertNull(controller.activate(action(active, "capture"), KeyBindingEvent(1L, 67, 131uL)))
        }
        assertDeactivation(stranger, successor, "capture", 130uL)
        assertNoShortcutSignals(frontend)
        assertNoShortcutSignals(stranger)
        assertNoClosedSignals(frontend)
    }

    private fun wireTest(name: String, block: suspend ShortcutWireFixture.() -> Unit) = runBlocking {
        withTimeout(45_000) { withShortcutWireFixture(temporary.resolve("$name.preferences_pb"), block) }
    }
}

private data class ShortcutSession(val handle: String, val appId: String)
private data class ShortcutDefinitionInput(val id: String, val description: String, val preferred: String?)
private data class ShortcutRequest(val handle: String, val reply: Deferred<DbusReply>)
private data class ShortcutRow(val id: String, val description: String, val trigger: String)

private fun definition(id: String, description: String, preferred: String? = null) = ShortcutDefinitionInput(id, description, preferred)
private fun row(id: String, description: String, trigger: String) = ShortcutRow(id, description, trigger)
private fun chord(key: BindingKey, modifiers: Int = 0) = KeyChord(key, modifiers)

private class ShortcutWireClient(val bus: DesktopBus) {
    val shortcuts = Channel<DbusCall>(Channel.UNLIMITED)
    val closed = Channel<DbusCall>(Channel.UNLIMITED)
    val ordered = Channel<DbusCall>(Channel.UNLIMITED)
}

/** Only storage completion is gated; every successful write still uses the real file-backed DataStore. */
private class ShortcutStoreBarrier(private val delegate: DataStore<Preferences>) : DataStore<Preferences> {
    class Write {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Throwable?>()
    }

    private val next = AtomicReference<Write?>()
    override val data: Flow<Preferences> get() = delegate.data

    fun arm(): Write = Write().also { check(next.compareAndSet(null, it)) { "A shortcut write barrier is already armed" } }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
        next.getAndSet(null)?.let { write ->
            write.entered.complete(Unit)
            write.release.await()?.let { throw it }
        }
        return delegate.updateData(transform)
    }
}

@OptIn(InternalComposeUiApi::class)
private class ShortcutWireFixture(
    private val privateBus: PrivatePortalBus,
    private val owner: CoroutineScope,
    private val callers: CoroutineScope,
    val preferences: PreferenceStore,
    val writes: ShortcutStoreBarrier,
    val frontend: ShortcutWireClient,
    val stranger: ShortcutWireClient,
) {
    val dialogs = PortalDialogHost(owner)
    val host = KeybindHost(emptyList(), preferences)
    val controller = GlobalShortcutsController(owner, preferences)
    val tokenRequests = mutableListOf<String>()
    val preparedDialogs = mutableListOf<PortalIdentity>()
    var closedDialogParents = 0
    var nativeTime = 1uL
    private val sequence = AtomicInteger()
    private var binding: AutoCloseable? = null
    private var backend: PortalBackendService? = null
    private lateinit var backendOwner: String

    suspend fun start() {
        assertEquals(1u, withContext(Dispatchers.IO) { frontend.bus.requestName(FrontendName) })
        onOwner {
            host.hydrate()
            binding = controller.bind(
                host = host,
                resolveKeysym = { name -> BindingKey.entries.firstOrNull { it.name == name }?.key },
                createActivationToken = { app -> tokenRequests += app; "native-token-${tokenRequests.size}" },
                timestampMillis = { nativeTime },
                prepareSessionDialog = { identity, _ ->
                    preparedDialogs += identity
                    AutoCloseable { closedDialogParents++ }
                },
            )
            backend = PortalBackendService(owner, dialogs, globalShortcuts = controller, connectionFactory = privateBus::connect)
            checkNotNull(backend).start().getOrThrow()
        }
        withContext(Dispatchers.IO) {
            backendOwner = assertNotNull(frontend.bus.getNameOwner(PortalBackendService.SERVICE_NAME))
            for (client in listOf(frontend, stranger)) {
                for (member in listOf("Activated", "Deactivated", "ShortcutsChanged")) {
                    privateBus.own(client.bus.subscribeSignal(ShortcutsInterface, member, PortalBackendService.OBJECT_PATH, backendOwner) {
                        client.shortcuts.trySend(it)
                        client.ordered.trySend(it)
                    })
                }
                privateBus.own(client.bus.subscribeSignal(SessionInterface, "Closed", sender = backendOwner) {
                    client.closed.trySend(it)
                    client.ordered.trySend(it)
                })
            }
        }
    }

    suspend fun close() {
        onOwner {
            backend?.close()
            controller.close()
            binding?.close()
            dialogs.close()
        }
        backend?.awaitClosed()
        controller.awaitClosed()
    }

    suspend fun <T> onOwner(block: suspend () -> T): T = withContext(owner.coroutineContext.minusKey(kotlinx.coroutines.Job)) { block() }

    suspend fun closeBackend() {
        val service = onOwner { checkNotNull(backend).also { it.close() } }
        service.awaitClosed()
    }

    private fun handle(kind: String): String = "/org/freedesktop/portal/desktop/$kind/shortcut_tests/t${sequence.incrementAndGet()}"

    private suspend fun call(
        member: String,
        signature: String,
        values: List<Any?>,
        client: ShortcutWireClient = frontend,
        path: String = PortalBackendService.OBJECT_PATH,
        interfaceName: String = ShortcutsInterface,
    ): DbusReply = client.bus.call(PortalBackendService.SERVICE_NAME, path, interfaceName, member, signature, values)

    suspend fun create(appId: String, client: ShortcutWireClient = frontend): ShortcutSession {
        val request = handle("request")
        val session = ShortcutSession(handle("session"), appId)
        assertResponse(call("CreateSession", "oosa{sv}", listOf(DBusPath(request), DBusPath(session.handle), appId, emptyOptions()), client), 0u)
        assertRequestGone(request, client)
        return session
    }

    fun bind(session: ShortcutSession, vararg definitions: ShortcutDefinitionInput, client: ShortcutWireClient = frontend): ShortcutRequest {
        val request = handle("request")
        val input = definitions.map { definition ->
            val properties = linkedMapOf<String, Variant<*>>("description" to Variant(definition.description))
            definition.preferred?.let { properties["preferred_trigger"] = Variant(it) }
            PortalShortcutWire(definition.id, properties)
        }
        return ShortcutRequest(request, callers.async {
            call("BindShortcuts", "ooa(sa{sv})sa{sv}", listOf(DBusPath(request), DBusPath(session.handle), input, "wayland:shortcut-parent", emptyOptions()), client)
        })
    }

    fun configure(session: ShortcutSession, client: ShortcutWireClient = frontend): Deferred<DbusReply> = callers.async {
        call("ConfigureShortcuts", "osa{sv}", listOf(DBusPath(session.handle), "wayland:shortcut-parent", mapOf("activation_token" to Variant("frontend-presentation-token"))), client)
    }

    suspend fun list(session: ShortcutSession, client: ShortcutWireClient = frontend): List<ShortcutRow> {
        val request = handle("request")
        val rows = readShortcutReply(call("ListShortcuts", "oo", listOf(DBusPath(request), DBusPath(session.handle)), client))
        assertRequestGone(request, client)
        return rows
    }

    suspend fun prompt(handle: String): PortalPrompt.GlobalShortcuts = onOwner {
        assertIs<PortalPrompt.GlobalShortcuts>(dialogs.prompt.first { it?.identity?.handle == handle })
    }

    suspend fun approve(prompt: PortalPrompt.GlobalShortcuts) = onOwner {
        val selection = assertNotNull(prompt.model.approvedChords(), prompt.model.state.value.error)
        dialogs.complete(prompt.identity.handle, PortalDecision.GlobalShortcuts(selection))
    }

    suspend fun bindAndApprove(
        session: ShortcutSession,
        id: String,
        description: String,
        preferred: String,
        expectedTrigger: String,
        client: ShortcutWireClient = frontend,
    ) {
        val request = bind(session, definition(id, description, preferred), client = client)
        approve(prompt(request.handle))
        assertShortcutReply(request.reply.await(), listOf(row(id, description, expectedTrigger)))
        assertRequestGone(request.handle, client)
    }

    suspend fun closeRequest(path: String, client: ShortcutWireClient = frontend) {
        assertEmptyReply(call("Close", "", emptyList(), client, path, RequestInterface))
    }

    suspend fun closeSession(session: ShortcutSession, client: ShortcutWireClient = frontend) {
        assertEmptyReply(call("Close", "", emptyList(), client, session.handle, SessionInterface))
    }

    suspend fun assertRequestGone(path: String, client: ShortcutWireClient = frontend) {
        assertEquals(UnknownObject, assertFailsWith<DbusFailure> { closeRequest(path, client) }.name, "terminal requests must be unexported")
    }

    fun action(session: ShortcutSession, id: String): String = GlobalShortcutsController.actionId(session.appId, id, session.handle)

    private fun event(chord: KeyChord) = KeyEvent(
        key = chord.key.key,
        type = KeyEventType.KeyDown,
        isCtrlPressed = chord.modifiers and KeyModifiers.Ctrl != 0,
        isAltPressed = chord.modifiers and KeyModifiers.Alt != 0,
        isMetaPressed = chord.modifiers and KeyModifiers.Super != 0,
        isShiftPressed = chord.modifiers and KeyModifiers.Shift != 0,
    )

    suspend fun matched(chord: KeyChord): String? = onOwner { host.matchActionId(event(chord), emptySet(), null) }

    suspend fun press(chord: KeyChord, timestamp: ULong, deviceId: Long = 1L): GlobalShortcutActivation? = onOwner {
        val action = host.matchActionId(event(chord), emptySet(), null) ?: return@onOwner null
        controller.activate(action, KeyBindingEvent(deviceId, 67, timestamp))
    }

    suspend fun savedApplication(appId: String): JsonObject = Json.parseToJsonElement(assertNotNull(preferences.raw(ShortcutPreferencesKey)))
        .jsonObject.getValue(appId).jsonObject

    suspend fun assertActivation(client: ShortcutWireClient, session: ShortcutSession, id: String, timestamp: ULong, token: String) {
        assertActivationSignal(client.shortcuts.receive(), "Activated", session, id, timestamp, mapOf("activation_token" to token))
    }

    suspend fun assertDeactivation(client: ShortcutWireClient, session: ShortcutSession, id: String, timestamp: ULong) {
        assertActivationSignal(client.shortcuts.receive(), "Deactivated", session, id, timestamp, emptyMap())
    }

    private fun assertActivationSignal(signal: DbusCall, member: String, session: ShortcutSession, id: String, timestamp: ULong, options: Map<String, String>) {
        assertEquals(backendOwner, signal.sender)
        assertEquals(PortalBackendService.OBJECT_PATH, signal.path)
        assertEquals(ShortcutsInterface, signal.interfaceName)
        assertEquals(member, signal.member)
        assertEquals("osta{sv}", signal.signature)
        assertEquals(4, signal.values.size)
        assertEquals(session.handle, assertIs<DBusPath>(signal.values[0]).path)
        assertEquals(id, signal.values[1])
        assertEquals(timestamp, assertIs<UInt64>(signal.values[2]).toString().toULong())
        val actualOptions = assertIs<Map<*, *>>(signal.values[3])
        assertEquals(options.keys, actualOptions.keys)
        for ((key, value) in options) assertEquals(value, assertIs<Variant<*>>(actualOptions[key]).value)
    }

    suspend fun assertChanged(client: ShortcutWireClient, session: ShortcutSession, expected: List<ShortcutRow>) {
        val signal = client.shortcuts.receive()
        assertEquals(backendOwner, signal.sender)
        assertEquals(PortalBackendService.OBJECT_PATH, signal.path)
        assertEquals(ShortcutsInterface, signal.interfaceName)
        assertEquals("ShortcutsChanged", signal.member)
        assertEquals("oa(sa{sv})", signal.signature)
        assertEquals(2, signal.values.size)
        assertEquals(session.handle, assertIs<DBusPath>(signal.values[0]).path)
        assertEquals(expected, decodeShortcuts(signal.values[1]))
    }

    suspend fun receiveClosed(client: ShortcutWireClient): DbusCall = client.closed.receive().also {
        assertEquals(backendOwner, it.sender)
        assertEquals(SessionInterface, it.interfaceName)
        assertEquals("Closed", it.member)
        assertEquals("", it.signature)
        assertEquals(emptyList(), it.values)
    }

    suspend fun assertSessionClosed(client: ShortcutWireClient, session: ShortcutSession) {
        assertEquals(session.handle, receiveClosed(client).path)
    }

    // Once a real expected signal has arrived, a broker round trip on the other connection is a
    // delivery barrier for any incorrectly broadcast copy. No sleeping or self-echoing portal exists.
    private suspend fun brokerBarrier(client: ShortcutWireClient) {
        client.bus.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetId").close()
    }

    suspend fun assertNoShortcutSignals(client: ShortcutWireClient) {
        brokerBarrier(client)
        assertNull(client.shortcuts.tryReceive().getOrNull(), "unexpected or duplicate global shortcut signal")
    }

    suspend fun assertNoClosedSignals(client: ShortcutWireClient) {
        brokerBarrier(client)
        assertNull(client.closed.tryReceive().getOrNull(), "a session closed more than once")
    }
}

private suspend fun withShortcutWireFixture(file: Path, block: suspend ShortcutWireFixture.() -> Unit) {
    val bus = PrivatePortalBus.start()
    val dispatcher = Executors.newSingleThreadExecutor { task -> Thread(task, "global-shortcuts-test-owner") }.asCoroutineDispatcher()
    val ownerJob = SupervisorJob()
    val owner = CoroutineScope(dispatcher + ownerJob)
    val callsJob = SupervisorJob()
    val callers = CoroutineScope(Dispatchers.IO + callsJob)
    val persistenceJob = SupervisorJob()
    val persistence = CoroutineScope(Dispatchers.IO + persistenceJob)
    var fixture: ShortcutWireFixture? = null
    try {
        val dataStore = PreferenceDataStoreFactory.create(scope = persistence, produceFile = { file.toFile() })
        val writes = ShortcutStoreBarrier(dataStore)
        val preferences = PreferenceStore(persistence, writes)
        val frontend = ShortcutWireClient(withContext(Dispatchers.IO) { bus.connect() })
        val stranger = ShortcutWireClient(withContext(Dispatchers.IO) { bus.connect() })
        val opened = ShortcutWireFixture(bus, owner, callers, preferences, writes, frontend, stranger)
        fixture = opened
        opened.start()
        opened.block()
    } finally {
        withContext(NonCancellable) {
            try {
                fixture?.close()
            } finally {
                callsJob.cancelAndJoin()
                ownerJob.cancelAndJoin()
                persistenceJob.cancelAndJoin()
                dispatcher.close()
                withContext(Dispatchers.IO) { bus.close() }
            }
        }
    }
}

private fun emptyOptions(): Map<String, Variant<*>> = emptyMap()

private fun responseResults(reply: DbusReply, expected: UInt): Map<*, *> = reply.use {
    assertEquals("ua{sv}", it.signature)
    assertEquals(2, it.values.size)
    assertEquals(expected, assertIs<UInt32>(it.values[0]).toLong().toUInt())
    assertIs<Map<*, *>>(it.values[1])
}

private fun assertResponse(reply: DbusReply, expected: UInt) {
    assertTrue(responseResults(reply, expected).isEmpty())
}

private fun readShortcutReply(reply: DbusReply): List<ShortcutRow> {
    val results = responseResults(reply, 0u)
    assertEquals(setOf("shortcuts"), results.keys)
    val shortcuts = assertIs<Variant<*>>(results["shortcuts"])
    assertEquals("a(sa{sv})", shortcuts.sig)
    return decodeShortcuts(shortcuts.value)
}

private fun assertShortcutReply(reply: DbusReply, expected: List<ShortcutRow>) {
    assertEquals(expected, readShortcutReply(reply))
}

private fun assertEmptyReply(reply: DbusReply) = reply.use {
    assertEquals("", it.signature)
    assertTrue(it.values.isEmpty())
}

/** Decode the consumer's actual reply shape, never cast it to the service's outbound Struct class. */
private fun shortcutArray(value: Any?): List<*> = when (value) {
    is List<*> -> value
    is Array<*> -> value.asList()
    else -> error("Expected a D-Bus array, received ${value?.javaClass?.name}")
}

private fun decodeShortcuts(value: Any?): List<ShortcutRow> = shortcutArray(value).map { item ->
    val fields = shortcutArray(if (item is Struct) item.parameters else item)
    assertEquals(2, fields.size)
    val id = assertIs<String>(fields[0])
    val properties = assertIs<Map<*, *>>(fields[1])
    assertEquals(setOf("description", "trigger_description"), properties.keys)
    ShortcutRow(
        id,
        assertIs<String>(assertIs<Variant<*>>(properties["description"]).value),
        assertIs<String>(assertIs<Variant<*>>(properties["trigger_description"]).value),
    )
}

private fun assertStored(value: kotlinx.serialization.json.JsonElement, description: String, key: String, modifiers: Int) {
    val shortcut = value.jsonObject
    assertEquals(description, shortcut.getValue("description").jsonPrimitive.content)
    val chords = shortcut.getValue("chords").jsonArray
    assertEquals(1, chords.size)
    assertEquals(JsonObject(mapOf("key" to JsonPrimitive(key), "modifiers" to JsonPrimitive(modifiers))), chords.single())
}

private const val ShortcutPreferencesKey = "portal.global-shortcuts"
private const val FrontendName = "org.freedesktop.portal.Desktop"
private const val ShortcutsInterface = "org.freedesktop.impl.portal.GlobalShortcuts"
private const val RequestInterface = "org.freedesktop.impl.portal.Request"
private const val SessionInterface = "org.freedesktop.impl.portal.Session"
private const val InvalidArgument = "org.freedesktop.portal.Error.InvalidArgument"
private const val AccessDenied = "org.freedesktop.DBus.Error.AccessDenied"
private const val UnknownObject = "org.freedesktop.DBus.Error.UnknownObject"
private const val UnknownInterface = "org.freedesktop.DBus.Error.UnknownInterface"

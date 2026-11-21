// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.TargetInputMethodOperation

/**
 * Real text-input-v3 seat protocol acceptance on one live client holding two
 * independent objects on the same seat. A conflicting enable is committed in
 * wlroots but ignored by the compositor: it neither replaces the active object
 * nor receives its transaction stream, and disabling the active object restores
 * only the raw keyboard route — the ignored object still needs a NEW enable
 * request before the compositor activates it. Repeating enable on the ACTIVE
 * object closes its session generation, clears the client-visible preedit on
 * the wire, and invalidates a captured candidate selection for the old
 * generation instead of writing the new editor.
 *
 * On the wire the engine's candidate commit omits the preedit, so the
 * compositor must replay the still-displayed cached preedit inside the commit's
 * own done transaction; the helper's explicit clear arrives as a separate
 * preedit("")/done pair. Done serials acknowledge client state already received
 * by the compositor, not later requests still in flight. IM-owned keys must
 * stay out of the raw keyboard stream and each commit must land exactly once.
 */
internal fun runInputMethodProtocolAcceptance() = withNativeInputMethod("protocol") { fixture ->
    val host = fixture.host
    fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
    fixture.success { session.inputMethod.setCurrent("pinyin") }

    val client = fixture.client(ProtocolAppId, "protocol-client")
    val window = fixture.window(ProtocolAppId)
    client.command("im-surrounding 0 5 5 616c706861") // alpha
    client.command("im-surrounding 1 5 5 627261766f") // bravo
    host.focus(window)
    // The roundtrip flushes the real enter events every enable command needs.
    client.command("sync")

    // Generation 1 on object A: enable then a real pinyin composition.
    client.command("im-enable 0")
    fixture.awaitEditable()
    val tokenA = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
    fixture.typeNihao()
    fixture.awaitNihao()
    val staleSelection = host.onOwner {
        val state = session.inputMethod.uiState.value
        val candidates = assertNotNull(state.candidates)
        InputMethodCommand.Targeted(assertNotNull(state.target), TargetInputMethodOperation.SelectCandidate(
            candidates.candidateRevision, candidates.mode, candidates.items.first().index,
        ))
    }
    val composing = fixture.state(client, 0)
    assertEquals("alpha", composing.field("value"))
    val cachedPreedit = composing.field("preedit")
    assertTrue(cachedPreedit.isNotEmpty(), "A must expose a real nonempty preedit")
    assertTrue(composing.getValue("enabled").jsonPrimitive.boolean)
    assertTrue(composing.getValue("entered").jsonPrimitive.boolean)

    // The competing enable on B commits client-side but is ignored: it cannot
    // replace A's session, cannot receive A's transactions, and cannot write.
    client.command("im-enable 1")
    assertEquals(tokenA, host.onOwner { session.inputMethod.uiState.value.target },
        "A conflicting enable on the same seat must not replace the active object")
    val ignored = fixture.state(client, 1)
    assertTrue(ignored.getValue("enabled").jsonPrimitive.boolean,
        "wlroots still commits the conflicting enable the compositor ignores")
    assertEquals(1, ignored.getValue("commits").jsonPrimitive.int)
    assertEquals("bravo", ignored.field("value"))
    assertEquals(cachedPreedit, fixture.state(client, 0).field("preedit"),
        "A's composition must survive B's ignored enable")

    // A keeps its session and commits through the real candidate UI; B is untouched.
    fixture.selectFirstCandidate()
    assertEquals("alpha你好", fixture.value(client, 0))
    assertEquals("", fixture.state(client, 0).field("preedit"))
    assertEquals("bravo", fixture.value(client, 1))
    host.capture(fixture.artifacts.resolve("composition-commit.png"))

    // A repeated enable on the ACTIVE object ends its generation: the visible
    // preedit is cleared on the wire and a stale selection for the old
    // generation is rejected instead of writing the new editor.
    fixture.typeNihao()
    fixture.awaitNihao()
    assertTrue(fixture.state(client, 0).field("preedit").isNotEmpty())
    client.command("im-enable 0")
    fixture.awaitEditable()
    val tokenA2 = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
    assertTrue(tokenA2 != tokenA, "A repeated enable must start a fresh session generation")
    val cleared = fixture.state(client, 0)
    assertEquals("", cleared.field("preedit"),
        "Repeat enable must clear the previous generation's visible composition")
    assertEquals("alpha你好", cleared.field("value"))
    val stale = assertIs<InputMethodResult.Failure>(execute(fixture, staleSelection))
    assertEquals(InputMethodErrorCode.StaleContext, stale.error.code)
    assertEquals("alpha你好", fixture.value(client, 0),
        "A stale selection must never write the new generation's editor")

    // Disabling A restores only the raw route; the ignored B never activates.
    client.command("im-disable 0")
    host.await("raw route replaces A without activating B") {
        val state = session.inputMethod.uiState.value
        state.target != null && !state.contentType.editable
    }
    val rawToken = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
    host.onOwner { fixture.devices.key(16, true); fixture.devices.key(16, false) }
    client.awaitLine { it == "KEY 16 1" }
    client.awaitLine { it == "KEY 16 0" }
    assertEquals("alpha你好", fixture.value(client, 0),
        "The raw-route key must not write the disabled editor")
    assertEquals("bravo", fixture.value(client, 1),
        "A disabled A must not auto-activate the ignored B")

    // Only a NEW enable request on B activates it.
    client.command("im-enable 1")
    fixture.awaitEditable()
    val tokenB = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
    assertTrue(tokenB != tokenA && tokenB != tokenA2 && tokenB != rawToken)
    fixture.typeNihao()
    fixture.awaitNihao()
    fixture.selectFirstCandidate()
    assertEquals("bravo你好", fixture.value(client, 1))
    assertEquals("alpha你好", fixture.value(client, 0))
    host.capture(fixture.artifacts.resolve("second-editor.png"))

    // ---- assertions over the client's own real IM event stream ----
    val events = imEvents(fixture, "protocol-client")
    val a = events.forObject(0)
    val b = events.forObject(1)
    val aWire = a.transactions()
    val bWire = b.transactions()

    val bEnables = b.withIndex().filter { it.value.field("event") == "enable" }
    assertEquals(2, bEnables.size, "B commits exactly its ignored and its real enable")
    assertTrue(b.subList(0, bEnables[0].index).any { it.field("event") == "enter" },
        "B shares the focused surface's enter like any text-input object")
    assertFalse(b.subList(0, bEnables[1].index).any { it.field("event") in TransactionEvents },
        "Ignored B must not receive preedit/commit/done transactions")
    assertTrue(bWire.any { it.field("event") == "done" },
        "The new enable activates B for real compositor transactions")

    // The candidate commit transaction retains the cached preedit for its done;
    // the explicit empty preedit arrives as a separate transaction.
    val commitAt = aWire.indexOfFirst { it.field("event") == "commit" }
    assertTrue(commitAt >= 0 && commitAt + 4 < aWire.size, "A must see the real commit transaction")
    assertEquals("你好", aWire[commitAt].field("text"))
    assertEquals("preedit", aWire[commitAt + 1].field("event"))
    assertEquals(cachedPreedit, aWire[commitAt + 1].field("text"),
        "The commit's done must carry the still-visible cached preedit")
    assertEquals("done", aWire[commitAt + 2].field("event"))
    assertTrue(aWire[commitAt + 2].getValue("hadCommit").jsonPrimitive.boolean)
    assertTrue(aWire[commitAt + 2].getValue("hadPreedit").jsonPrimitive.boolean)
    assertEquals("preedit", aWire[commitAt + 3].field("event"))
    assertEquals("", aWire[commitAt + 3].field("text"),
        "The engine's explicit preedit clear is a separate transaction")
    assertEquals("done", aWire[commitAt + 4].field("event"))
    assertTrue(a.any {
        it.field("event") == "state" && it.field("reason") == "done" &&
            it.field("value") == "alpha你好" && it.field("preedit") == cachedPreedit
    }, "The commit's done still displays the cached preedit before the clear")

    assertEquals(1, aWire.count { it.field("event") == "commit" },
        "A sees the candidate commit exactly once, never replayed")
    assertEquals(1, bWire.count { it.field("event") == "commit" && it.field("text") == "你好" },
        "B sees its own commit exactly once")
    for (stream in listOf(a, b)) {
        var clientSerial = 0
        var lastDone = 0
        for (event in stream) {
            when (event.field("event")) {
                "client-commit", "disable" -> clientSerial = event.getValue("serial").jsonPrimitive.int
                "done" -> {
                    val serial = event.getValue("serial").jsonPrimitive.int
                    assertTrue(serial in lastDone..clientSerial,
                        "A done must acknowledge sent client state in order, never a helper request ID")
                    lastDone = serial
                }
            }
        }
    }

    val rawKeys = rawKeys(fixture, "protocol-client")
    assertEquals(listOf("KEY 16 1", "KEY 16 0"), rawKeys,
        "Only the deliberate raw-route key may reach the client; IM-owned keys never leak")
    assertEquals(0, events.count { it.field("event") == "raw-key" },
        "No leaked raw key may be applied to any client editor")

    Files.writeString(fixture.artifacts.resolve("protocol-acceptance.json"), buildJsonObject {
        put("status", "passed")
        put("appId", ProtocolAppId)
        put("cachedPreedit", cachedPreedit)
        put("firstEditorValue", "alpha你好")
        put("secondEditorValue", "bravo你好")
        put("staleSelectionError", stale.error.code.name)
        put("rawKeyDeliveries", buildJsonArray { rawKeys.forEach { add(JsonPrimitive(it)) } })
        put("objectA", buildJsonArray { a.forEach { add(it) } })
        put("objectB", buildJsonArray { b.forEach { add(it) } })
    }.toString() + "\n")
}

private const val ProtocolAppId = "uk.yurin.kons.ImeProtocol"
private val TransactionEvents = setOf("preedit", "commit", "delete", "done")

/** Executes a real engine command and returns the raw result, success or failure. */
private fun execute(fixture: NativeImeFixture, command: InputMethodCommand): InputMethodResult {
    val reply = CompletableFuture<InputMethodResult>()
    fixture.host.onOwner {
        session.scope.launch {
            try { reply.complete(session.inputMethod.execute(command)) }
            catch (error: Throwable) { reply.completeExceptionally(error) }
        }
    }
    return reply.get(30, TimeUnit.SECONDS)
}

/** Every IM-prefixed JSON record the fixture client emitted, in wire order. */
private fun imEvents(fixture: NativeImeFixture, logName: String): List<JsonObject> =
    Files.readString(fixture.artifacts.resolve("$logName.log.stdout")).lineSequence()
        .filter { it.startsWith("IM ") }
        .map { Json.parseToJsonElement(it.removePrefix("IM ")).jsonObject }
        .toList()

/** Every raw wl_keyboard key event the client logged, in order. */
private fun rawKeys(fixture: NativeImeFixture, logName: String): List<String> =
    Files.readString(fixture.artifacts.resolve("$logName.log.stdout")).lineSequence()
        .filter { it.startsWith("KEY ") }
        .toList()

private fun List<JsonObject>.forObject(index: Int): List<JsonObject> =
    filter { it["object"]?.jsonPrimitive?.int == index }


/** Compositor→client transaction events only; state snapshots and client records drop out. */
private fun List<JsonObject>.transactions(): List<JsonObject> = filter { it.field("event") in TransactionEvents }

private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content

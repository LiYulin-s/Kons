// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.ui.ImeTags

internal fun runInputMethodCandidateAcceptance() {
    assumeTrue(System.getenv("KONS_IME_NATIVE_SMOKE") == "1")
    val history = Path.of(checkNotNull(System.getenv("XDG_DATA_HOME")))
        .resolve("kons/input-method/fcitx5/pinyin/user.history")
    withNativeInputMethod("candidate-controls") { fixture ->
        val host = fixture.host
        fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin", "wbx")) }
        fixture.success { session.inputMethod.setCurrent("pinyin") }
        val client = fixture.client("uk.yurin.kons.ImeCandidates", "candidates")
        host.focus(fixture.window("uk.yurin.kons.ImeCandidates"))
        client.command("sync")
        client.command("im-enable 0")
        fixture.awaitEditable()
        fixture.typeNihao()
        fixture.awaitNihao()
        // Restore only this fixture's previously pinned phrase if an interrupted run left it behind.
        candidateActions(fixture).firstOrNull { it.id == DeleteCustomPhrase }?.let {
            invokeCandidateAction(fixture, it.id)
            fixture.command(targetCommand(fixture, TargetInputMethodOperation.Reset))
            fixture.typeNihao()
            fixture.awaitNihao()
        }
        val preedit = fixture.state(client, 0).getValue("preedit")
        fixture.tapTag(ImeTags.CandidateNext)
        host.await("next desktop candidate page is displayed") {
            session.inputMethod.uiState.value.candidates?.let { it.hasPrev && it.items.firstOrNull()?.text != "你好" } == true
        }
        fixture.tapTag(ImeTags.CandidatePrev)
        fixture.awaitNihao()
        host.onOwner { session.inputMethod.requestPanelVisible(true) }
        fixture.awaitTag(ImeTags.Osk)
        assertEquals(preedit, fixture.state(client, 0).getValue("preedit"), "Showing the OSK must preserve composition")
        fixture.tapTag(ImeTags.CandidatesExpand)
        host.await("bulk candidates fetch beyond the first sixteen-item page") {
            session.inputMethod.uiState.value.candidates?.mode == CandidateMode.Bulk && tagNode(ImeTags.candidate(20)) != null
        }
        host.capture(fixture.artifacts.resolve("bulk-second-page.png"))
        fixture.tapTag(ImeTags.CandidatesExpand)
        host.await("paged candidate controls return") { session.inputMethod.uiState.value.candidates?.mode == CandidateMode.Paged }
        fixture.tapTag(ImeTags.Hide)
        host.await("desktop popup replaces the keyboard strip") {
            tagNode(ImeTags.Osk) == null && tagNode(ImeTags.candidate(0)) != null
        }
        assertEquals(preedit, fixture.state(client, 0).getValue("preedit"), "Hiding the OSK must preserve composition")
        val pin = candidateActions(fixture).single { it.id == PinCustomPhrase }
        invokeCandidateAction(fixture, pin.id)
        fixture.success { session.inputMethod.refreshMethods() }
        assertTrue(candidateActions(fixture).any { it.id == DeleteCustomPhrase }, "Native pin action must change the available actions")
        fixture.selectFirstCandidate()
        fixture.awaitClient(client, "pinning must not duplicate the selected phrase") { it == "你好" }
        fixture.command(InputMethodCommand.Global(GlobalInputMethodOperation.Save))
        host.capture(fixture.artifacts.resolve("pinned-and-committed.png"))
    }
    val savedHistory = Files.readAllBytes(history)
    withNativeInputMethod("candidate-reopened") { fixture ->
        val host = fixture.host
        assertContentEquals(savedHistory, Files.readAllBytes(history), "Starting a new session must retain the saved learning history")
        val methods = assertIs<InputMethodValue.Methods>(assertIs<InputMethodResult.Success>(
            fixture.command(InputMethodCommand.Global(GlobalInputMethodOperation.ListInputMethods))).value)
        assertEquals(listOf("keyboard-us", "pinyin", "wbx"), methods.enabled)
        assertEquals("pinyin", methods.current)
        val client = fixture.client("uk.yurin.kons.ImeCandidatesReopened", "reopened")
        host.focus(fixture.window("uk.yurin.kons.ImeCandidatesReopened"))
        client.command("sync")
        client.command("im-enable 0")
        fixture.awaitEditable()
        fixture.typeNihao()
        fixture.awaitNihao()
        val delete = candidateActions(fixture).single { it.id == DeleteCustomPhrase }
        invokeCandidateAction(fixture, delete.id)
        fixture.command(targetCommand(fixture, TargetInputMethodOperation.Reset))
        fixture.success { session.inputMethod.setCurrent("wbx") }
        host.onOwner { fixture.devices.key(30, true); fixture.devices.key(30, false) }
        host.await("the installed Wubi dictionary resolves a to 工") {
            session.inputMethod.uiState.value.candidates?.items?.firstOrNull()?.text == "工"
        }
        fixture.selectFirstCandidate()
        fixture.awaitClient(client, "Wubi candidate commits through the real table engine") { it == "工" }
        fixture.success { session.inputMethod.setCurrent("keyboard-us") }
        for (key in listOf(35, 18, 38, 38, 24, 57)) {
            host.onOwner { fixture.devices.key(key, true); fixture.devices.key(key, false) }
        }
        fixture.awaitClient(client, "the reopened English engine commits hello once") { it == "工hello " }
        fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
        fixture.command(InputMethodCommand.Global(GlobalInputMethodOperation.Save))
        Files.copy(history, fixture.artifacts.resolve("retained-user.history"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        host.capture(fixture.artifacts.resolve("reopened-table-and-english.png"))
    }
}

// IDs are returned by the pinned native PinyinCandidateAction enum, never menu positions.
private const val PinCustomPhrase = 1
private const val DeleteCustomPhrase = 2

private fun targetCommand(fixture: NativeImeFixture, operation: TargetInputMethodOperation): InputMethodCommand =
    InputMethodCommand.Targeted(fixture.host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }, operation)

private fun candidateActions(fixture: NativeImeFixture): List<InputAction> {
    val candidates = fixture.host.onOwner { assertNotNull(session.inputMethod.uiState.value.candidates) }
    return assertIs<InputMethodValue.Actions>(assertIs<InputMethodResult.Success>(fixture.command(targetCommand(fixture,
        TargetInputMethodOperation.CandidateActions(candidates.candidateRevision, candidates.mode, candidates.items.first().index),
    ))).value).items
}

private fun invokeCandidateAction(fixture: NativeImeFixture, action: Int) {
    val candidate = fixture.host.onOwner { assertNotNull(session.inputMethod.uiState.value.candidates).items.first().index }
    val point = fixture.awaitTag(ImeTags.candidate(candidate))
    fixture.host.onOwner { fixture.devices.touchDown(71, point) }
    try { fixture.awaitTag(ImeTags.candidateAction(action)) }
    finally { fixture.host.onOwner { fixture.devices.touchUp(71) } }
    fixture.tapTag(ImeTags.candidateAction(action))
}

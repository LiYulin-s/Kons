// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun runInputMethodShortcutAcceptance() = withNativeInputMethod("shortcuts") { fixture ->
    val host = fixture.host
    val client = fixture.client("uk.yurin.kons.ImeShortcuts", "shortcut-client")
    val window = fixture.window("uk.yurin.kons.ImeShortcuts")
    host.focus(window)
    client.command("sync")
    client.command("im-enable 0")
    fixture.awaitEditable()
    fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
    fixture.success { session.inputMethod.setCurrent("pinyin") }

    // The existing Mod+Space launcher owns a real Compose editor, not a test field.
    val nativeTarget = host.onOwner { session.inputMethod.uiState.value.target }
    fixture.physicalChord(125, 57)
    host.await("launcher search receives focus") {
        semanticsNode { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Search apps") == true &&
                node.config.getOrNull(SemanticsProperties.EditableText) != null &&
                node.config.getOrNull(SemanticsProperties.Focused) == true
        } != null
    }
    fixture.awaitEditable()
    host.await("launcher editor replaces the native target") {
        session.inputMethod.uiState.value.target?.let { it != nativeTarget } == true
    }
    host.awaitRecording()
    fixture.typeNihao()
    fixture.awaitNihao()
    host.capture(fixture.artifacts.resolve("launcher-preedit.png"))
    fixture.selectFirstCandidate()
    host.await("launcher search commits exactly one Chinese phrase") {
        semanticsNode { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Search apps") == true &&
                node.config.getOrNull(SemanticsProperties.EditableText)?.text == "你好"
        } != null
    }
    assertEquals("", fixture.value(client, 0), "Launcher input must not enter the native background window")
    host.capture(fixture.artifacts.resolve("launcher-committed.png"))
    fixture.physicalChord(125, 57)
    host.focus(window)
    client.command("sync")
    client.command("im-enable 0")
    fixture.awaitEditable()

    // An IM-owned press cannot leak its release into a later native grab.
    host.onOwner { fixture.devices.key(49, true) }
    host.await("the held n belongs to the engine") { !session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty() }
    host.onOwner { fixture.devices.startGrab("keyboard") }
    try {
        host.onOwner { fixture.devices.key(49, false) }
        host.onOwner { fixture.devices.key(48, true); fixture.devices.key(48, false) }
        fixture.awaitClient(client, "new grab-owned key follows the native route") { it == "b" }
        fixture.physicalChord(29, 57)
        fixture.success { session.inputMethod.refreshMethods() }
        assertEquals("pinyin", host.onOwner { session.inputMethod.uiState.value.currentInputMethod?.id },
            "A new native-grab press must take priority over the IM shortcut")
    } finally { host.onOwner { fixture.devices.endGrab() } }
    fixture.awaitEditable()
    fixture.typeNihao()
    fixture.awaitNihao()
    fixture.selectFirstCandidate()
    fixture.awaitClient(client, "Chinese input resumes after the grab") { it == "b你好" }
    val keys = Files.readAllLines(fixture.artifacts.resolve("shortcut-client.log.stdout")).filter { it.startsWith("KEY ") }
    assertFalse(keys.any { it.startsWith("KEY 49 ") }, "The old consumed press/release must never reach the client")
    assertEquals(1, keys.count { it == "KEY 48 1" })
    assertEquals(1, keys.count { it == "KEY 48 0" })
    host.capture(fixture.artifacts.resolve("after-native-grab.png"))
    Files.writeString(fixture.artifacts.resolve("shortcut-evidence.json"), buildJsonObject {
        put("launcherValue", "你好")
        put("nativeValue", fixture.value(client, 0))
        put("inputMethodAfterGrabChord", "pinyin")
    }.toString())
}

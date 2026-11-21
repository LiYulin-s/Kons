// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package uk.yurin.kons.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.fcitx.FcitxConfigOperation
import uk.yurin.kons.inputmethod.fcitx.FcitxConfigValue
import uk.yurin.kons.inputmethod.fcitx.InputConfigScope
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.InputPurpose
import uk.yurin.kons.inputmethod.keyboard.PickerData
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.filechooser.FileChooserMode
import uk.yurin.kons.portal.filechooser.FileChooserParameters
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.shell.inputmethod.OskMode
import uk.yurin.kons.shell.applets.inputmethod.InputMethodApplet
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.window.WindowId

/** Explicit real-compositor acceptance. The runner treats any opted-in skip as failure. */
@Execution(ExecutionMode.SAME_THREAD)
class InputMethodNativeSmokeTest {
    @Test
    fun toolkitsCommitPinyinAndSwitchTargets() = runInputMethodToolkitAcceptance()

    @Test
    fun nativeOutputAndCaretGeometryStayAligned() = runInputMethodGeometryAcceptance()

    @Test
    fun protectedInputNeverReachesTheRealHelper() = runInputMethodPrivacyAcceptance()

    @Test
    fun queuedInputStaysWithItsOriginalTarget() = runInputMethodLifecycleAcceptance()

    @Test
    fun protocolEnableConflictsAndPreeditTransactionsStayIsolated() = runInputMethodProtocolAcceptance()

    @Test
    fun launcherInputAndNativeGrabPriorityRemainIntact() = runInputMethodShortcutAcceptance()

    @Test
    fun candidateControlsAndLearningSurviveRestart() = runInputMethodCandidateAcceptance()

    @Test
    fun truncatedHelperPipeRevokesHeldKeysAndKeepsBasicInput() = runInputMethodPipeAcceptance()

    @Test
    fun physicalPinyinCommitsOnceAcrossNativeAndBothComposeEditorsAndRecoversFromHelperExit() {
        withNativeInputMethod("physical") { fixture ->
            val host = fixture.host
            val devices = fixture.devices
            fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
            fixture.success { session.inputMethod.setCurrent("keyboard-us") }
            assertEquals(null, host.onOwner { session.inputMethod.uiState.value.target })
            fixture.physicalChord(29, 57)
            host.await("Ctrl+Space switches without an editor") {
                session.inputMethod.uiState.value.currentInputMethod?.id == "pinyin"
            }
            assertEquals(null, host.onOwner { session.inputMethod.uiState.value.target })
            val appletTag = "topbar-applet-${InputMethodApplet.id}"
            val statusPosition = fixture.awaitTag(appletTag)
            fixture.tapTag(appletTag)
            host.await("normal applet popover finishes its entrance") {
                val node = tagNode("applet-popover-surface") ?: return@await false
                node.boundsInWindow.width == node.size.width.toFloat() &&
                    node.boundsInWindow.height == node.size.height.toFloat()
            }
            host.capture(fixture.artifacts.resolve("engine-selector.png"))
            val selectorPosition = fixture.awaitTag(ImeTags.selector("keyboard-us"))
            host.onOwner {
                val desktop = backend.desktopBounds
                val output = backend.outputs.value.map { it.state.value.bounds }.first { bounds ->
                    statusPosition.x >= bounds.left - desktop.left && statusPosition.x < bounds.right - desktop.left &&
                        statusPosition.y >= bounds.top - desktop.top && statusPosition.y < bounds.bottom - desktop.top
                }
                assertTrue(selectorPosition.x >= output.left - desktop.left && selectorPosition.x < output.right - desktop.left,
                    "Selector $selectorPosition must share the output of status button $statusPosition")
            }
            fixture.tapTag(ImeTags.selector("keyboard-us"))
            host.await("nonfocus topbar selector changes the real engine") {
                session.inputMethod.uiState.value.currentInputMethod?.id == "keyboard-us"
            }
            assertEquals(null, host.onOwner { session.inputMethod.uiState.value.target })
            fixture.tapTag(appletTag)
            host.await("normal applet popover closes") { tagNode(ImeTags.Panel) == null }
            val client = fixture.client("uk.yurin.kons.ImeNativeA", "client-a")
            val window = fixture.window("uk.yurin.kons.ImeNativeA")
            host.focus(window)
            client.command("sync")
            client.command("im-enable 0")
            fixture.awaitEditable()
            fixture.success { session.inputMethod.setCurrent("pinyin") }
            val placement = host.onOwner { session.applets.placement(InputMethodApplet) }
            host.onOwner { session.applets.setPlacement(InputMethodApplet, placement.copy(enabled = false)) }
            try {
                host.await("disabled IME applet leaves the topbar") { tagNode(appletTag) == null }
                fixture.typeNihao()
                fixture.awaitNihao()
                host.capture(fixture.artifacts.resolve("physical-preedit-applet-disabled.png"))
                fixture.selectFirstCandidate()
            } finally {
                host.onOwner { session.applets.setPlacement(InputMethodApplet, placement) }
            }
            val native = fixture.state(client, 0)
            assertEquals("你好", native.getValue("value").jsonPrimitive.content)
            assertEquals("", native.getValue("preedit").jsonPrimitive.content)
            val nativeLog = Files.readString(fixture.artifacts.resolve("client-a.log.stdout"))
            for (code in listOf(49, 23, 35, 30, 24)) {
                assertFalse(nativeLog.lineSequence().any { it.startsWith("KEY $code ") }, "IM-owned key $code leaked to native client")
            }
            val commitCount = nativeLog.lineSequence().count {
                it.startsWith("IM ") && Json.parseToJsonElement(it.removePrefix("IM ")).jsonObject.let { value ->
                    value["event"]?.jsonPrimitive?.content == "commit" && value["text"]?.jsonPrimitive?.content == "你好"
                }
            }
            assertEquals(1, commitCount)

            host.onOwner { fixture.editors.shown = true }
            val nativeToken = host.onOwner { session.inputMethod.uiState.value.target }
            host.clickTag("ime-native-legacy", devices)
            fixture.awaitEditable()
            host.await("legacy field owns a new editing session") { session.inputMethod.uiState.value.target != nativeToken }
            fixture.typeNihao()
            fixture.awaitNihao()
            fixture.selectFirstCandidate()
            host.await("legacy editor actual commit") { fixture.editors.legacy.text == "你好" }
            val legacyToken = host.onOwner { session.inputMethod.uiState.value.target }
            host.clickTag("ime-native-state", devices)
            fixture.awaitEditable()
            host.await("state field owns a new editing session") { session.inputMethod.uiState.value.target != legacyToken }
            fixture.typeNihao()
            fixture.awaitNihao()
            fixture.selectFirstCandidate()
            host.await("state editor actual commit") { fixture.editors.modern.text.toString() == "你好" }
            host.capture(fixture.artifacts.resolve("compose-editors.png"))

            // No real hardware keyboard remains. Functional virtual keys still
            // use the compositor-owned keyboard, not a physical-device shortcut.
            host.onOwner { fixture.editors.shown = false }
            host.awaitRecording()
            host.focus(window)
            client.command("sync")
            client.command("im-enable 0")
            fixture.awaitEditable()
            host.onOwner { devices.detachKeyboard() }
            val token = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
            fixture.command(InputMethodCommand.VirtualKey(token, 700, 0xff08, 0u, true))
            fixture.command(InputMethodCommand.VirtualKey(token, 700, 0xff08, 0u, false))
            assertEquals("你", fixture.state(client, 0).getValue("value").jsonPrimitive.content)

            // Use a new physical device for the owned-helper failure scenario.
            val secondDevice = host.onOwner { NativePortalDevices(backend) }
            try {
                host.onOwner { secondDevice.key(49, true) }
                host.await("held-key preedit") { session.inputMethod.uiState.value.preedit?.text?.isNotEmpty() == true }
                val helper = ProcessHandle.current().descendants().use { descendants ->
                    descendants.filter { process ->
                        process.pid() !in fixture.originalDescendants && process.info().command().orElse("").endsWith("/kons-fcitx5")
                    }.toList().single()
                }
                assertTrue(helper.destroyForcibly(), "Only this fixture's owned helper is terminated")
                host.await("visible helper failure state") {
                    session.inputMethod.uiState.value.availability == InputMethodAvailability.Unavailable &&
                        session.inputMethod.uiState.value.candidates == null &&
                        session.inputMethod.uiState.value.preedit == null
                }
                host.onOwner { secondDevice.key(49, false); secondDevice.key(48, true); secondDevice.key(48, false) }
                host.await("pending delivery barrier clears after helper failure") { session.portal.platform.canPresentPortalModal.value }
                assertEquals("你b", fixture.state(client, 0).getValue("value").jsonPrimitive.content)
                val afterFailure = Files.readString(fixture.artifacts.resolve("client-a.log.stdout"))
                assertFalse(afterFailure.lineSequence().any { it == "KEY 49 0" }, "Consumed n release leaked after helper exit")
                host.capture(fixture.artifacts.resolve("after-helper-exit.png"))
            } finally { host.onOwner { secondDevice.close() } }
        }
    }

    /**
     * The whole OSK acceptance scenario runs without any hardware keyboard:
     * real wlr_touch drives tagged keys, the candidate strip, popups and the
     * picker against the same live helper session as the physical path.
     */
    @Test
    fun touchOskTypesPinyinCandidatesAndAllLayoutsWithoutHardwareKeyboard() {
        withNativeInputMethod("touch-osk") { fixture ->
            val host = fixture.host
            val devices = fixture.devices
            val client = fixture.client("uk.yurin.kons.ImeTouchA", "client-osk")
            val window = fixture.window("uk.yurin.kons.ImeTouchA")
            host.focus(window)

            // Detach the only hardware keyboard before any input. The client
            // touch itself must still focus the window through the real seat.
            host.onOwner { devices.detachKeyboard() }
            val slot = host.onOwner { assertNotNull(session.wm.slotId(window)) }
            val slotCenter = fixture.awaitTag("workspace-slot-${slot.value}")
            host.onOwner { devices.touchDown(1, slotCenter) }
            host.await("touch focused the native editor window") {
                session.windows.any { it.id == window && it.isFocused }
            }
            host.onOwner { devices.touchUp(1) }
            client.command("sync")
            client.command("im-enable 0")
            fixture.awaitEditable()
            fixture.success { session.inputMethod.setCurrent("pinyin") }
            host.onOwner { session.inputMethod.requestPanelVisible(true) }
            host.await("osk panel reported visible") { session.inputMethod.uiState.value.panelVisible }
            fixture.awaitTag(ImeTags.Osk)
            val token = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
            host.capture(fixture.artifacts.resolve("osk-shown.png"))

            // Actual touch taps on tagged letter keys produce a real pinyin
            // composition; the candidate is committed through the tagged strip.
            for (key in listOf("ime-key-n", "ime-key-i", "ime-key-h", "ime-key-a", "ime-key-o")) {
                fixture.tapTag(key)
            }
            host.await("all touch key deliveries acknowledged") { session.portal.platform.canPresentPortalModal.value }
            host.awaitRecording()
            fixture.awaitNihao()
            host.capture(fixture.artifacts.resolve("osk-nihao-candidates.png"))
            val tabIds = host.onOwner { assertNotNull(session.inputMethod.uiState.value.candidates).tabs.map { it.id } }
            assertTrue(tabIds.isNotEmpty(), "The pinned Pinyin engine exposes real filter tabs")
            host.onOwner {
                assertTrue(tabIds.all { tagNode(ImeTags.candidateTab(it)) == null },
                    "The ordinary candidate strip must not show expanded-window filters")
            }
            fixture.tapTag(ImeTags.CandidatesExpand)
            host.await("expanded Pinyin filters appear") {
                session.inputMethod.uiState.value.candidates?.mode == CandidateMode.Bulk &&
                    tabIds.all { tagNode(ImeTags.candidateTab(it)) != null }
            }
            host.capture(fixture.artifacts.resolve("expanded-candidate-filters.png"))
            val singleTab = host.onOwner {
                assertNotNull(session.inputMethod.uiState.value.candidates).tabs.single { it.text == "单字" }.id
            }
            fixture.tapTag(ImeTags.candidateTab(singleTab))
            host.await("native single-character filter changes candidates") {
                val candidates = session.inputMethod.uiState.value.candidates ?: return@await false
                candidates.tabs.any { it.id == singleTab && it.selected } &&
                    candidates.items.isNotEmpty() && candidates.items.all {
                        it.text.codePointCount(0, it.text.length) == 1
                    }
            }
            host.await("expanded grid renders the filtered list") {
                semanticsNode { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "你好" } == true
                } == null
            }
            host.capture(fixture.artifacts.resolve("expanded-single-character-filter.png"))
            fixture.tapTag(ImeTags.candidateTab(singleTab))
            host.await("disabling the filter restores the phrase candidate") {
                session.inputMethod.uiState.value.candidates?.let { candidates ->
                    candidates.tabs.none { it.id == singleTab && it.selected } &&
                        candidates.items.firstOrNull()?.text == "你好"
                } == true
            }
            fixture.tapTag(ImeTags.CandidatesExpand)
            host.await("collapsing removes the expanded filter sidebar") {
                session.inputMethod.uiState.value.candidates?.mode == CandidateMode.Paged &&
                    tabIds.all { tagNode(ImeTags.candidateTab(it)) == null }
            }
            val nihaoCandidate = host.onOwner {
                assertNotNull(session.inputMethod.uiState.value.candidates).items.first().index
            }
            fixture.tapTag("ime-candidate-$nihaoCandidate")
            fixture.awaitClient(client, "first touch candidate commits once") { it == "你好" }
            val committed = fixture.state(client, 0)
            assertEquals("你好", committed.getValue("value").jsonPrimitive.content)
            assertEquals("", committed.getValue("preedit").jsonPrimitive.content)
            val afterNihao = Files.readString(fixture.artifacts.resolve("client-osk.log.stdout"))
            for (code in listOf(49, 23, 35, 30, 24)) {
                assertFalse(afterNihao.lineSequence().any { it.startsWith("KEY $code ") },
                    "OSK letter key $code leaked as a raw key")
            }
            assertEquals(1, fixture.commits("client-osk", "你好"))
            assertEquals(token, host.onOwner { session.inputMethod.uiState.value.target },
                "OSK taps must keep the original input target")
            assertTrue(host.onOwner { session.windows.any { it.id == window && it.isFocused } },
                "OSK taps must not move window focus")

            // Functional virtual keys reach the compositor synthetic keyboard.
            fixture.tapTag(ImeTags.KeyReturn)
            fixture.awaitClient(client, "osk Return inserts a real newline") { it == "你好\n" }
            fixture.tapTag(ImeTags.KeyBackspace)
            fixture.awaitClient(client, "osk Backspace deletes the newline") { it == "你好" }

            // Long-press the comma key and drag to its Emoji menu item.
            val comma = fixture.awaitTag("ime-key-comma")
            host.onOwner { devices.touchDown(2, comma) }
            fixture.awaitTag(ImeTags.PopupMenu)
            host.awaitRecording()
            val emojiItem = fixture.awaitTag(ImeTags.popupMenuItem(0))
            host.onOwner { devices.touchMotion(2, emojiItem) }
            host.onOwner { devices.touchUp(2) }
            fixture.awaitTag(ImeTags.PickerEmoji)
            host.capture(fixture.artifacts.resolve("osk-emoji-picker.png"))
            val emoji = "😶‍🌫️"
            val emojiIndex = PickerData.categories(PickerData.Kind.Emoji)[0].second.indexOf(emoji)
            assertTrue(emojiIndex >= 0, "Fixture emoji must exist in PickerData")
            fixture.tapTag(ImeTags.pickerItem(emojiIndex))
            fixture.awaitClient(client, "emoji picker commits the whole Unicode string") {
                it == "你好$emoji"
            }
            fixture.tapTag(ImeTags.KeyLayout)
            fixture.awaitTag("ime-key-comma")

            // touch.cancel mid long-press produces no key and dismisses nothing else.
            val commaAgain = fixture.awaitTag("ime-key-comma")
            host.onOwner { devices.touchDown(3, commaAgain) }
            host.onOwner { devices.touchCancel(3) }
            host.await("cancelled touch leaves no menu") { host.tagNode(ImeTags.PopupMenu) == null }
            Thread.sleep(350)
            assertEquals("你好$emoji", fixture.value(client, 0),
                "A cancelled long-press must not emit the comma key")

            // Dragging off a key before release cancels its action entirely.
            val zKey = fixture.awaitTag("ime-key-z")
            host.onOwner { devices.touchDown(4, zKey) }
            host.onOwner { devices.touchMotion(4, Offset(20f, 40f)) }
            host.onOwner { devices.touchUp(4) }
            Thread.sleep(200)
            assertEquals("你好$emoji", fixture.value(client, 0),
                "A release outside the key must not emit z")

            // Shift produces exactly one uppercase letter, then reverts.
            fixture.success { session.inputMethod.setCurrent("keyboard-us") }
            fixture.tapTag(ImeTags.KeyShift)
            fixture.tapTag("ime-key-a")
            fixture.tapTag("ime-key-b")
            fixture.finishWord(client, "你好${emoji}Ab")

            // Non-letter presets are case-insensitive: . exposes ! at index 2.
            val dot = fixture.awaitTag("ime-key-.")
            host.onOwner { devices.touchDown(5, dot) }
            fixture.awaitTag(ImeTags.Popup)
            host.awaitRecording()
            val bang = fixture.awaitTag(ImeTags.popupItem(2))
            host.onOwner { devices.touchMotion(5, bang) }
            host.onOwner { devices.touchUp(5) }
            fixture.awaitClient(client, "long-press alternate commits !") {
                it == "你好${emoji}Ab!"
            }


            // A digits purpose switches the OSK to the real number layout.
            client.command("im-content 0 0 2")
            fixture.awaitEditable()
            host.await("native digits purpose reaches the session") {
                session.inputMethod.uiState.value.contentType.purpose == InputPurpose.Digits
            }
            val seven = fixture.awaitTag("ime-keypad-${0xffb7}")
            host.onOwner { devices.touchDown(6, seven) }
            host.onOwner { devices.touchUp(6) }
            fixture.awaitClient(client, "number layout enters 7 through the numpad keysym") {
                it == "你好${emoji}Ab!7"
            }

            // Backspace held on editor 0 must stop repeating when the original
            // target disappears; its release cannot reach editor 1 either.
            client.command("im-content 0 0 0")
            fixture.awaitEditable()
            host.await("text layout restored for normal purpose") { host.tagNode("ime-key-n") != null }
            client.command("im-surrounding 0 8 8 6162636465666768")
            client.command("im-surrounding 1 1 1 62")
            val backspace = fixture.awaitTag(ImeTags.KeyBackspace)
            host.onOwner { devices.touchDown(7, backspace) }
            fixture.awaitClient(client, "held backspace repeat deletes past the first tap") {
                it.length < 7
            }
            client.command("im-switch 1")
            fixture.awaitEditable()
            host.onOwner { devices.touchUp(7) }
            Thread.sleep(500)
            val frozen = fixture.value(client, 0)
            assertTrue(frozen.length < 8, "Held backspace should have deleted before the switch")
            assertEquals("b", fixture.value(client, 1),
                "Stale backspace gesture must not reach the new editor")

            // Hide/reshow keeps the live session; new gestures still type.
            fixture.tapTag(ImeTags.Hide)
            host.await("osk panel reported hidden") { !session.inputMethod.uiState.value.panelVisible }
            host.onOwner { session.inputMethod.requestPanelVisible(true) }
            fixture.awaitTag(ImeTags.Osk)
            fixture.tapTag("ime-key-n")
            fixture.finishWord(client, "bn", 1)

            // Long-press a letter key, drag to its lower-case alternate and
            // release: PopupPreset["c"] is (", C, ç, ć, č); index 2 must be ç.
            val cKey = fixture.awaitTag("ime-key-c")
            host.onOwner { devices.touchDown(8, cKey) }
            fixture.awaitTag(ImeTags.Popup)
            host.awaitRecording()
            val cedilla = fixture.awaitTag(ImeTags.popupItem(2))
            host.onOwner { devices.touchMotion(8, cedilla) }
            host.onOwner { devices.touchUp(8) }
            fixture.finishWord(client, "bnç", 1)
            assertEquals(frozen, fixture.value(client, 0), "The old editor must stop changing after focus switches")
            // An alternate popup also belongs to its original editor, not the
            // target that happens to be focused when the finger is released.
            val heldAlternate = fixture.awaitTag("ime-key-c")
            host.onOwner { devices.touchDown(9, heldAlternate) }
            fixture.awaitTag(ImeTags.Popup)
            client.command("im-switch 0")
            fixture.awaitEditable()
            host.onOwner { devices.touchUp(9) }
            fixture.success { session.inputMethod.refreshMethods() }
            host.await("stale alternate popup disappears") { tagNode(ImeTags.Popup) == null }
            assertEquals(frozen, fixture.value(client, 0), "A stale alternate must not type into the new editor")
            assertEquals("bnç", fixture.value(client, 1), "The cancelled gesture must not commit to its old editor")
            host.capture(fixture.artifacts.resolve("osk-final.png"))
            Files.writeString(fixture.artifacts.resolve("touch-osk-summary.txt"), buildString {
                appendLine("object0=${fixture.value(client, 0)}")
                appendLine("object1=${fixture.value(client, 1)}")
                appendLine("frozenAfterSwitch=$frozen")
            })
        }
    }

    @Test
    fun portalFilenameTouchKeepsFocusAndAvoidsTheKeyboardWithoutMovingTheApplication() {
        withNativeInputMethod("portal-osk") { fixture ->
            val host = fixture.host
            fixture.client("uk.yurin.kons.ImePortal", "client-background")
            val window = fixture.window("uk.yurin.kons.ImePortal")
            host.focus(window)
            fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
            fixture.success { session.inputMethod.setCurrent("pinyin") }
            val slotTag = host.onOwner { "workspace-slot-${assertNotNull(session.wm.slotId(window)).value}" }
            host.await("native slot entrance animation finishes") {
                val node = tagNode(slotTag) ?: return@await false
                node.boundsInWindow.width == node.size.width.toFloat() &&
                    node.boundsInWindow.height == node.size.height.toFloat()
            }
            val background = host.onOwner { assertNotNull(tagNode(slotTag)).boundsInWindow }
            val chooserFiles = Files.createTempDirectory(fixture.artifacts, "chooser-files-")
            Files.writeString(chooserFiles.resolve("document.txt"), "Chooser geometry fixture\n")
            for (modal in listOf(false, true)) {
                val request = host.onOwner {
                    session.scope.launch {
                        session.portal.dialogs.request(PortalPrompt.FileChooser(
                            PortalIdentity("/kons/ime/chooser/$modal", "uk.yurin.kons.ImePortal"),
                            FileChooserParameters(FileChooserMode.SaveFile, "Input method touch acceptance",
                                modal = modal, currentFolder = chooserFiles, currentName = ""),
                        ))
                    }
                }
                try {
                    fixture.awaitTag("portal-file-name")
                    host.await("chooser directory loading completes") {
                        tagNode("portal-file-loading") == null && tagNode("portal-file-row-0") != null
                    }
                    host.awaitRecording()
                    val baseline = host.onOwner { assertNotNull(tagNode("portal-file-name")).boundsInWindow }
                    fixture.tapTag("portal-file-name")
                    fixture.awaitEditable()
                    host.await("portal editor keyboard ownership is ready") {
                        session.portal.keyboardFocusReady && session.inputMethod.uiState.value.caret != null
                    }
                    fixture.physicalChord(29, 57)
                    host.await("portal Ctrl+Space switches once") {
                        session.inputMethod.uiState.value.currentInputMethod?.id == "keyboard-us"
                    }
                    fixture.physicalChord(29, 42, 57)
                    host.await("portal Ctrl+Shift+Space advances once") {
                        session.inputMethod.uiState.value.currentInputMethod?.id == "pinyin"
                    }
                    if (modal) {
                        val workspace = host.onOwner { session.wm.activeWorkspaceId }
                        fixture.physicalChord(125, 3)
                        fixture.physicalChord(125, 57)
                        host.awaitRecording()
                        host.onOwner {
                            assertEquals(workspace, session.wm.activeWorkspaceId, "Modal input must block workspace switching")
                            assertTrue(session.portal.keyboardFocusReady)
                            assertTrue(semanticsNode { node ->
                                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Search apps") == true
                            } == null, "Modal input must block the launcher shortcut")
                        }
                    }
                    val token = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
                    if (modal) host.onOwner { session.inputMethod.requestPanelVisible(true) }
                    else {
                        fixture.tapTag("topbar-applet-${InputMethodApplet.id}")
                        fixture.tapTag(ImeTags.OskToggle)
                        fixture.tapTag("topbar-applet-${InputMethodApplet.id}")
                    }
                    fixture.awaitTag(ImeTags.Osk)
                    host.await("portal caret is raised above the actual keyboard") {
                        val caret = session.inputMethod.uiState.value.caret ?: return@await false
                        val panel = tagNode(ImeTags.Osk)?.boundsInWindow ?: return@await false
                        val field = tagNode("portal-file-name")?.boundsInWindow ?: return@await false
                        field.top < baseline.top - 1f && caret.y + caret.height <= panel.top - 7f
                    }
                    assertEquals(background, host.onOwner { assertNotNull(tagNode(slotTag)).boundsInWindow },
                        "Portal avoidance must not move the native application behind it")
                    for (key in listOf("n", "i", "h", "a", "o")) fixture.tapTag("ime-key-$key")
                    host.await("portal touch input acknowledged") { session.portal.platform.canPresentPortalModal.value }
                    fixture.awaitNihao()
                    host.awaitRecording()
                    val candidate = host.onOwner { assertNotNull(session.inputMethod.uiState.value.candidates).items.first().index }
                    fixture.tapTag(ImeTags.candidate(candidate))
                    host.await("actual portal filename receives one Chinese commit") {
                        tagNode("portal-file-name")?.config?.getOrNull(SemanticsProperties.EditableText)?.text == "你好" &&
                            session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty()
                    }
                    assertEquals(token, host.onOwner { session.inputMethod.uiState.value.target },
                        "The OSK must not release the chooser's keyboard lease")
                    host.capture(fixture.artifacts.resolve("portal-$modal-avoidance.png"))
                    fixture.tapTag(ImeTags.Hide)
                    host.await("portal keyboard hides") {
                        !session.inputMethod.uiState.value.panelVisible && tagNode(ImeTags.Osk) == null
                    }
                    host.awaitRecording()
                    // CJK text changes the field's intrinsic height. Compare a
                    // second show/hide cycle with unchanged content and layout.
                    val restored = host.onOwner { assertNotNull(tagNode("portal-file-name")).boundsInWindow }
                    host.onOwner { session.inputMethod.requestPanelVisible(true) }
                    host.await("same portal field is raised again") {
                        val field = tagNode("portal-file-name")?.boundsInWindow ?: return@await false
                        tagNode(ImeTags.Osk) != null && field.top < restored.top - 1f
                    }
                    fixture.tapTag(ImeTags.Hide)
                    host.await("portal offset restores without accumulation") {
                        !session.inputMethod.uiState.value.panelVisible &&
                            tagNode("portal-file-name")?.boundsInWindow == restored
                    }
                    host.capture(fixture.artifacts.resolve("portal-$modal-restored.png"))
                } finally {
                    host.onOwner { request.cancel() }
                    host.await("portal request removed") { session.portal.dialogs.prompt.value == null }
                }
            }
        }
    }

    @Test
    fun concurrentSelectionCommandsEachAdvanceTheRealEngine() {
        withNativeInputMethod("selection-order") { fixture ->
            fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin", "shuangpin")) }
            fixture.success { session.inputMethod.setCurrent("keyboard-us") }
            fixture.success {
                coroutineScope {
                    val first = async(start = CoroutineStart.UNDISPATCHED) { session.inputMethod.toggle() }
                    val second = async(start = CoroutineStart.UNDISPATCHED) { session.inputMethod.toggle() }
                    assertIs<InputMethodResult.Success>(first.await())
                    second.await()
                }
            }
            assertEquals("keyboard-us", fixture.host.onOwner { session.inputMethod.methods.value.current })
            fixture.success {
                coroutineScope {
                    val first = async(start = CoroutineStart.UNDISPATCHED) { session.inputMethod.next() }
                    val second = async(start = CoroutineStart.UNDISPATCHED) { session.inputMethod.next() }
                    assertIs<InputMethodResult.Success>(first.await())
                    second.await()
                }
            }
            assertEquals("shuangpin", fixture.host.onOwner { session.inputMethod.methods.value.current })
        }
    }

    @Test
    fun settingsUiSavesNativeConfigurationAndOnlyTheOskPreferenceAcrossRestart() {
        var expectedPunctuation = ""
        withNativeInputMethod("settings") { fixture ->
            val host = fixture.host
            val devices = fixture.devices
            fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
            fixture.success { session.inputMethod.setCurrent("keyboard-us") }
            val original = fixture.configuration(InputConfigScope.Addon, "punctuation").cfg.deepCopy()
            expectedPunctuation = if (original["HalfWidthPuncAfterLetterOrNumber"].value == "True") "False" else "True"
            original.getOrCreate("KonsUiUnknown").value = "retained native field"
            fixture.command(InputMethodCommand.Global(FcitxConfigOperation.SetConfig(
                InputConfigScope.Addon, "punctuation", cfg = original,
            )))
            host.clickTag("topbar-notifications-button", devices)
            host.revealAndClickTag("open-settings-button", devices, viewportTag = "notification-shade-surface")
            host.revealAndClickTag("nav-input-methods", devices, viewportTag = "notification-shade-surface")
            fixture.awaitTag("input-method-settings")
            host.revealAndClickTag("ime-engine-add-shuangpin", devices, viewportTag = "input-method-settings")
            host.await("settings enabled the real Shuangpin engine") {
                session.inputMethod.methods.value.enabled == listOf("keyboard-us", "pinyin", "shuangpin")
            }
            host.revealAndClickTag("ime-engine-up-shuangpin", devices, viewportTag = "input-method-settings")
            host.await("settings saved engine ordering") {
                session.inputMethod.methods.value.enabled == listOf("keyboard-us", "shuangpin", "pinyin")
            }
            host.revealAndClickTag("ime-engine-shuangpin", devices, horizontalFraction = 0.25f,
                viewportTag = "input-method-settings")
            host.await("settings selected Shuangpin globally") {
                session.inputMethod.methods.value.current == "shuangpin" &&
                    tagNode("ime-engine-shuangpin")?.config?.getOrNull(SemanticsProperties.Selected) == true
            }
            host.capture(fixture.artifacts.resolve("enabled-engines.png"))
            host.revealAndClickTag("ime-mode-AutoTouch", devices, viewportTag = "input-method-settings")
            host.await("explicit AutoTouch preference committed") {
                !session.inputMethodPreferences.loading && !session.inputMethodPreferences.saving &&
                    session.inputMethodPreferences.value.oskMode == OskMode.AutoTouch
            }
            host.revealAndClickTag("ime-mode-Manual", devices, viewportTag = "input-method-settings")
            host.await("explicit Manual preference committed") {
                !session.inputMethodPreferences.saving && session.inputMethodPreferences.value.oskMode == OskMode.Manual &&
                    tagNode("ime-mode-Manual")?.config?.getOrNull(SemanticsProperties.Selected) == true
            }
            host.capture(fixture.artifacts.resolve("osk-preference.png"))
            host.revealAndClickTag("ime-config-addon-punctuation", devices, viewportTag = "input-method-settings")
            host.revealAndClickTag("ime-config-field-HalfWidthPuncAfterLetterOrNumber", devices,
                viewportTag = "ime-config-screen")
            host.revealAndClickTag("ime-config-apply", devices, viewportTag = "ime-config-screen")
            host.await("configuration save returns its canonical form") {
                tagNode("ime-config-field-HalfWidthPuncAfterLetterOrNumber") != null &&
                    tagNode("ime-config-apply")?.config?.getOrNull(SemanticsProperties.Disabled) == null
            }
            val saved = fixture.configuration(InputConfigScope.Addon, "punctuation").cfg
            assertEquals(expectedPunctuation, saved["HalfWidthPuncAfterLetterOrNumber"].value)
            assertEquals("retained native field", saved["KonsUiUnknown"].value)
            host.capture(fixture.artifacts.resolve("native-configuration.png"))
        }
        withNativeInputMethod("settings-restarted") { fixture ->
            val host = fixture.host
            host.await("OSK preference reloaded from the shared store") { !session.inputMethodPreferences.loading }
            assertEquals(OskMode.Manual, host.onOwner { session.inputMethodPreferences.value.oskMode })
            fixture.success { session.inputMethod.refreshMethods() }
            assertEquals(listOf("keyboard-us", "shuangpin", "pinyin"),
                host.onOwner { session.inputMethod.methods.value.enabled })
            assertEquals("shuangpin", host.onOwner { session.inputMethod.methods.value.current })
            val saved = fixture.configuration(InputConfigScope.Addon, "punctuation").cfg
            assertEquals(expectedPunctuation, saved["HalfWidthPuncAfterLetterOrNumber"].value)
            assertEquals("retained native field", saved["KonsUiUnknown"].value)
            val restored = CompletableFuture<Boolean>()
            host.onOwner { session.scope.launch { restored.complete(session.inputMethodPreferences.setMode(OskMode.AutoTouch)) } }
            assertTrue(restored.get(30, TimeUnit.SECONDS))
            fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
            fixture.success { session.inputMethod.setCurrent("keyboard-us") }
        }
    }
}

internal class ImeEditorFixture {
    var shown by mutableStateOf(false)
    var legacy by mutableStateOf(TextFieldValue())
    val modern = TextFieldState()
    var keyboardType by mutableStateOf(KeyboardType.Text)
}

internal class NativeImeFixture(
    val host: NativePortalHost,
    val devices: NativePortalDevices,
    val artifacts: Path,
    val executable: Path,
    val editors: ImeEditorFixture,
    val originalDescendants: Set<Long>,
    val repo: Path,
) : AutoCloseable {
    private val clients = ArrayList<PortalProcess>()
    private val environment = HashMap(System.getenv()).apply {
        put("WAYLAND_DISPLAY", host.onOwner { assertNotNull(backend.socketName) })
        remove("DISPLAY")
        remove("XDG_ACTIVATION_TOKEN")
        remove("DESKTOP_STARTUP_ID")
        remove("FCITX_INPUT_METHOD")
        remove("IBUS_ADDRESS")
    }

    fun process(command: List<String>, logName: String, extraEnvironment: Map<String, String> = emptyMap()): PortalProcess =
        PortalProcess(command, environment + extraEnvironment, artifacts.resolve("$logName.log")).also { clients += it }

    fun client(appId: String, logName: String): PortalProcess =
        process(listOf(executable.toString(), appId, "--text-input"), logName)
            .also { it.awaitLine { line -> line.startsWith("READY ") } }

    fun window(appId: String): WindowId {
        host.await("mapped $appId") { session.windows.any { it.appId == appId } }
        return host.onOwner { session.windows.single { it.appId == appId }.id }
    }

    fun awaitEditable() = host.await("committed editable target") {
        val state = session.inputMethod.uiState.value
        check(state.availability != InputMethodAvailability.Unavailable) { state.error.toString() }
        state.target != null && state.contentType.editable
    }

    fun typeNihao() {
        for (code in listOf(49, 23, 35, 30, 24)) host.onOwner { devices.key(code, true); devices.key(code, false) }
        host.await("all physical key deliveries acknowledged") { session.portal.platform.canPresentPortalModal.value }
    }

    fun awaitNihao() = host.await("real nihao candidates") {
        val state = session.inputMethod.uiState.value
        check(state.availability == InputMethodAvailability.Ready) { "Input method stopped while composing: ${state.error}" }
        state.candidates?.items?.firstOrNull()?.text == "你好"
    }

    fun physicalChord(vararg codes: Int) = host.onOwner {
        for (code in codes) devices.key(code, true)
        for (index in codes.indices.reversed()) devices.key(codes[index], false)
    }

    fun selectFirstCandidate() {
        val command = host.onOwner {
            val state = session.inputMethod.uiState.value
            val candidates = assertNotNull(state.candidates)
            InputMethodCommand.Targeted(assertNotNull(state.target), TargetInputMethodOperation.SelectCandidate(
                candidates.candidateRevision, candidates.mode, candidates.items.first().index,
            ))
        }
        command(command)
        host.await("candidate commit clears preedit") { session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty() }
    }

    fun command(command: InputMethodCommand): InputMethodResult = success { session.inputMethod.execute(command) }

    fun configuration(scope: InputConfigScope, name: String = "", path: String = ""): FcitxConfigValue.Configuration =
        assertIs(assertIs<InputMethodResult.Success>(command(
            InputMethodCommand.Global(FcitxConfigOperation.GetConfig(scope, name, path)),
        )).value)

    fun success(block: suspend NativePortalHost.() -> InputMethodResult): InputMethodResult {
        val reply = CompletableFuture<InputMethodResult>()
        host.onOwner {
            session.scope.launch {
                try { reply.complete(block()) } catch (error: Throwable) { reply.completeExceptionally(error) }
            }
        }
        val result = reply.get(30, TimeUnit.SECONDS)
        assertIs<InputMethodResult.Success>(result, result.toString())
        return result
    }

    fun state(client: PortalProcess, objectId: Int): JsonObject {
        client.command("sync")
        client.send("im-state $objectId")
        val line = client.awaitLine {
            if (!it.startsWith("IM ")) false else Json.parseToJsonElement(it.removePrefix("IM ")).jsonObject.let { value ->
                value["event"]?.jsonPrimitive?.content == "state" && value["reason"]?.jsonPrimitive?.content == "query" &&
                    value["object"]?.jsonPrimitive?.int == objectId
            }
        }
        client.awaitLine { it == "DONE im-state $objectId" }
        return Json.parseToJsonElement(line.removePrefix("IM ")).jsonObject
    }

    /** Center of a visible tagged node, after it is placed. Fails on absence. */
    fun awaitTag(tag: String): Offset {
        var point: Offset? = null
        host.await("placed $tag") {
            point = tagNode(tag)?.boundsInWindow?.takeIf { it.width > 1f && it.height > 1f }?.center
            point != null
        }
        return assertNotNull(point)
    }


    /** One real touch tap on the tagged node; no semantics click actions. */
    fun tapTag(tag: String, id: Int = 1) {
        host.awaitRecording()
        val point = awaitTag(tag)
        host.onOwner { devices.touchDown(id, point) }
        host.onOwner { devices.touchUp(id) }
    }

    /** The upstream English engine composes words; Space commits the buffer. */
    fun finishWord(client: PortalProcess, expected: String, objectId: Int = 0) {
        tapTag(ImeTags.KeySpace)
        awaitClient(client, "English word boundary", objectId) { it == "$expected " }
        tapTag(ImeTags.KeyBackspace)
        awaitClient(client, "remove word-boundary space", objectId) { it == expected }
    }

    /** Poll the client's real im-state value until it satisfies the predicate. */
    fun awaitClient(client: PortalProcess, label: String, objectId: Int = 0, matches: (String) -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            val observed = state(client, objectId).getValue("value").jsonPrimitive.content
            if (matches(observed)) return
            if (System.nanoTime() >= deadline) {
                host.capture(artifacts.resolve("failure.png"))
                error("Timed out: $label (last value=$observed)")
            }
            Thread.sleep(25)
        }
    }

    /** Actual editor value reported by the client's im-state query. */
    fun value(client: PortalProcess, objectId: Int): String =
        state(client, objectId).getValue("value").jsonPrimitive.content

    /** Count exact commit events for [text] in the client's IM event log. */
    fun commits(logName: String, text: String): Int =
        Files.readString(artifacts.resolve("$logName.log.stdout")).lineSequence().count {
            it.startsWith("IM ") && Json.parseToJsonElement(it.removePrefix("IM ")).jsonObject.let { value ->
                value["event"]?.jsonPrimitive?.content == "commit" && value["text"]?.jsonPrimitive?.content == text
            }
        }

    override fun close() {
        clients.asReversed().forEach { it.close() }
        host.onOwner { devices.close() }
    }
}

internal fun withNativeInputMethod(name: String, action: (NativeImeFixture) -> Unit) {
    assumeTrue(System.getenv("KONS_IME_NATIVE_SMOKE") == "1")
    check(System.getenv("WLR_BACKENDS") in setOf("headless", "wayland"))
    val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("gradlew")) }
    val root = System.getenv("KONS_IME_ARTIFACTS")?.let(Path::of) ?: repo.resolve("build/native-smoke/input-method")
    val artifacts = Files.createDirectories(root.resolve(name))
    val executable = compilePortalClient(repo, artifacts)
    val ready = CompletableFuture<NativePortalHost>()
    val failure = AtomicReference<Throwable?>()
    val draws = AtomicLong()
    val editors = ImeEditorFixture()
    val originalDescendants = ProcessHandle.current().descendants().use { it.map(ProcessHandle::pid).toList().toSet() }
    val owner = thread(name = "kons-ime-native-owner") {
        try {
            runCompose {
                val backend = LocalWlroots.current
                val graphics = assertNotNull(LocalGraphics.current)
                val session = rememberShellSession(startPortalEagerly = false)
                SideEffect { ready.complete(NativePortalHost(backend, graphics, session, draws, failure)) }
                Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                    KonsShell(ShellPreview.None, session)
                    if (editors.shown) Column(Modifier.offset(40.dp, 100.dp).width(480.dp).background(Color.White)
                        .padding(16.dp).zIndex(120f)) {
                        val keyboardOptions = remember(editors.keyboardType) { KeyboardOptions(keyboardType = editors.keyboardType) }
                        BasicText("Legacy input")
                        BasicTextField(editors.legacy, { editors.legacy = it }, Modifier.height(56.dp).testTag("ime-native-legacy"),
                            keyboardOptions = keyboardOptions)
                        BasicText("State input")
                        BasicTextField(editors.modern, Modifier.height(56.dp).testTag("ime-native-state"),
                            keyboardOptions = keyboardOptions)
                    }
                }
            }
        } catch (error: Throwable) {
            failure.compareAndSet(null, error)
            ready.completeExceptionally(error)
        }
    }
    var host: NativePortalHost? = null
    var fixture: NativeImeFixture? = null
    var scenarioFailure: Throwable? = null
    try {
        val native = ready.get(30, TimeUnit.SECONDS)
        host = native
        native.await("private input helper ready") {
            val state = session.inputMethod.uiState.value
            check(state.availability != InputMethodAvailability.Unavailable) { state.error.toString() }
            state.availability == InputMethodAvailability.Ready
        }
        val devices = native.onOwner { NativePortalDevices(backend) }
        fixture = NativeImeFixture(native, devices, artifacts, executable, editors, originalDescendants, repo)
        action(fixture)
    } catch (error: Throwable) {
        scenarioFailure = error
        if (failure.get() == null) try {
            host?.capture(artifacts.resolve("failure.png"))
        } catch (captureFailure: Throwable) {
            error.addSuppressed(captureFailure)
        }
    } finally {
        try { fixture?.close() } catch (error: Throwable) {
            if (scenarioFailure == null) scenarioFailure = error else scenarioFailure.addSuppressed(error)
        } finally { host?.backend?.requestStop() }
        owner.join(45_000)
        assertFalse(owner.isAlive, "Input helper and native scene must finish owned teardown")
    }
    failure.get()?.let {
        val error = AssertionError("Native input method scenario failed", it)
        scenarioFailure?.let(error::addSuppressed)
        throw error
    }
    scenarioFailure?.let { throw it }
}

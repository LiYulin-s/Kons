package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.IntRect
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeyModifiers
import uk.yurin.kons.keybind.KeybindActivation
import uk.yurin.kons.keybind.KeybindEntry
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutDraft
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutsModel
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogs

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class PortalGlobalShortcutsTest {
    private val owner = CoroutineScope(SceneDispatcher + SupervisorJob())
    private val host = PortalDialogHost(owner)
    private val state = PortalDialogState()
    private var time = 0L
    private var nextRequest = 0

    private inner class Request(
        drafts: List<GlobalShortcutDraft>,
        coreEntries: List<KeybindEntry>,
        configuring: Boolean,
    ) {
        val identity = PortalIdentity("shortcuts-${++nextRequest}", "org.example.Shortcuts")
        val keybinds = KeybindHost(coreEntries, null)
        lateinit var model: GlobalShortcutsModel
        var decision: PortalDecision? = null

        init {
            val catalog = drafts.map { shortcut ->
                KeybindEntry(
                    id = shortcut.id,
                    label = shortcut.description,
                    group = "Application shortcuts",
                    defaultChords = emptyList(),
                    activation = KeybindActivation.GlobalWhenEnabled,
                )
            }
            owner.launch {
                keybinds.hydrate()
                model = GlobalShortcutsModel(drafts) { chords ->
                    keybinds.validateExternal(identity.handle, catalog, chords)
                }
                decision = host.request(PortalPrompt.GlobalShortcuts(identity, model, configuring))
            }
        }
    }

    @AfterEach
    fun dispose() {
        owner.launch { host.close() }
        SceneDispatcher.advanceTo(time + 1)
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun request(
        drafts: List<GlobalShortcutDraft>,
        coreEntries: List<KeybindEntry> = emptyList(),
        configuring: Boolean = false,
    ) = Request(drafts, coreEntries, configuring)

    private fun shortcut(
        id: String = "capture",
        description: String = "Capture a selection",
        key: BindingKey = BindingKey.B,
        modifiers: Int = KeyModifiers.Ctrl,
    ) = GlobalShortcutDraft(id, description, "CTRL+${key.name}", listOf(KeyChord(key, modifiers)))

    private fun unsupported(id: String = "unsupported") = GlobalShortcutDraft(
        id = id,
        description = "An application-suggested trigger that cannot be represented",
        preferredTrigger = "NUM+XF86AudioPause",
        chords = emptyList(),
        needsKeySelection = true,
    )

    private fun scene(
        request: Request,
        width: Int = 1000,
        height: Int = 960,
        outputBounds: IntRect? = null,
    ) = testShellScene(width, height, TestShellScope(owner, shortcuts = request.keybinds)) {
        MaterialTheme {
            Box(Modifier.fillMaxSize()) {
                PortalDialogs(
                    host = host,
                    state = state,
                    outputBounds = outputBounds,
                    appName = { if (it == "org.example.Shortcuts") "Trusted Shortcut App" else null },
                    appIcon = { "application-x-executable" },
                )
            }
        }
    }

    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        time += 16
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.await(label: String, condition: () -> Boolean) {
        repeat(180) {
            frame()
            if (condition()) return
        }
        error("Timed out waiting for $label")
    }

    private fun SemanticsNode.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun ImageComposeScene.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.find(predicate) }

    private fun SemanticsNode.hasText(value: String): Boolean =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

    private fun ImageComposeScene.tag(value: String): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.TestTag) == value }

    private fun ImageComposeScene.text(value: String): SemanticsNode? = find { it.hasText(value) }

    private fun ImageComposeScene.row(id: String): SemanticsNode = assertNotNull(tag("portal-shortcut-$id"))

    private fun ImageComposeScene.rowText(id: String, value: String): SemanticsNode =
        assertNotNull(row(id).find { it.hasText(value) }, "Missing $value in shortcut $id")

    private fun ImageComposeScene.description(id: String, value: String): SemanticsNode? = row(id).find {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
    }

    private fun ImageComposeScene.chip(id: String, label: String): SemanticsNode = assertNotNull(row(id).find {
        it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox && it.hasText(label)
    }, "Missing real $label modifier chip in shortcut $id")

    private fun ImageComposeScene.focused(tag: String): Boolean =
        this.tag(tag)?.config?.getOrNull(SemanticsProperties.Focused) == true

    private fun ImageComposeScene.confirmEnabled(expected: Boolean) {
        val confirm = assertNotNull(tag("portal-shortcuts-confirm"))
        assertEquals(expected, confirm.config.getOrNull(SemanticsProperties.Disabled) == null)
    }

    private fun ImageComposeScene.shown(request: Request) = await("shortcut dialog with safe cancel focus") {
        host.prompt.value?.identity == request.identity &&
            tag("portal-dialog-surface") != null && focused("portal-shortcuts-cancel") && state.ownsKeyboardFocus
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, position: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type, position, timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
        frame()
    }

    private fun ImageComposeScene.click(position: Offset) {
        pointer(PointerEventType.Press, position, true)
        pointer(PointerEventType.Release, position, false)
    }

    private fun ImageComposeScene.reveal(tag: String): SemanticsNode {
        val fixedAction = tag == "portal-shortcuts-cancel" || tag == "portal-shortcuts-confirm"
        var previous: Rect? = null
        var stableFrames = 0
        repeat(180) {
            val node = tag(tag)
            val scroll = tag("portal-dialog-scroll")
            val bounds = node?.boundsInRoot
            if (node != null && bounds != null && bounds.width > 1f && bounds.height > 1f &&
                (scroll == null || fixedAction || bounds.height >= minOf(node.size.height.toFloat(), scroll.boundsInRoot.height) - 0.5f)
            ) {
                stableFrames = if (bounds == previous) stableFrames + 1 else 0
                previous = bounds
                if (stableFrames >= 3) return node
                frame()
            } else {
                stableFrames = 0
                previous = null
                val target = assertNotNull(scroll, "No portal scroll surface for $tag")
                val center = node?.let { it.positionInRoot.y + it.size.height / 2f }
                val amount = if (center == null) 160f else (center - target.boundsInRoot.center.y).coerceIn(-160f, 160f)
                assertNotNull(target.config.getOrNull(SemanticsActions.ScrollBy)?.action)(0f, amount)
                repeat(6) { frame() }
            }
        }
        error("Could not reveal $tag")
    }

    private fun ImageComposeScene.click(tag: String) = click(reveal(tag).boundsInRoot.center)

    private fun ImageComposeScene.press(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown)); frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp)); frame()
    }

    private fun ImageComposeScene.settled() = await("settled shortcut scene") {
        !Snapshot.current.hasPendingChanges() && !Snapshot.isApplyObserverNotificationPending && !hasInvalidations()
    }

    private fun ImageComposeScene.save(name: String) {
        settled()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val directory = Files.createDirectories(repo.resolve("build/offscreen-smoke/portals"))
        render(time * 1_000_000).use { image ->
            assertNotNull(image.encodeToData()).use { data -> Files.write(directory.resolve(name), data.bytes) }
        }
    }

    private fun ImageComposeScene.pickKey(id: String, from: BindingKey, to: BindingKey, screenshot: String? = null) {
        click(assertNotNull(description(id, "Key: ${from.name}")).boundsInRoot.center)
        await("real key picker opens") {
            description(id, "Key: ${from.name}")?.config?.getOrNull(SemanticsProperties.StateDescription) == "Expanded" &&
                text(to.name) != null
        }
        if (screenshot != null) save(screenshot)
        click(assertNotNull(text(to.name)).boundsInRoot.center)
        await("chosen key replaces the picker label") {
            description(id, "Key: ${to.name}")?.config?.getOrNull(SemanticsProperties.StateDescription) == "Collapsed"
        }
        settled()
    }

    @Test
    fun safeCancelDefaultEnterAndEscapeNeverApproveTheFirstShortcutAndIdentityStaysSeparate() {
        val requestedDescription = "Another Application · 批准全局快捷键"
        val draft = shortcut(description = requestedDescription)
        val first = request(listOf(draft))
        val scene = scene(first)
        try {
            scene.shown(first)
            scene.confirmEnabled(true)
            assertTrue(first.keybinds.ready)
            assertTrue(assertNotNull(scene.tag("portal-application-name")).hasText("Trusted Shortcut App"))
            assertNotNull(scene.rowText(draft.id, requestedDescription))
            assertEquals(
                "Trusted Shortcut App · 批准全局快捷键",
                scene.tag("portal-dialog-surface")?.config?.getOrNull(SemanticsProperties.PaneTitle),
            )
            val header = assertNotNull(scene.tag("portal-application-name")).boundsInRoot
            assertTrue(scene.rowText(draft.id, requestedDescription).boundsInRoot.top >= header.bottom)
            repeat(8) { scene.frame() }
            assertNull(first.decision, "showing a proposed first entry must not grant it")
            assertTrue(first.keybinds.chords(draft.id).isEmpty())
            scene.press(Key.Enter)
            scene.await("default Enter cancels and removes the dialog") {
                first.decision != null && scene.tag("portal-dialog-surface") == null
            }
            assertSame(PortalDecision.Cancelled, first.decision)
            assertTrue(first.keybinds.chords(draft.id).isEmpty())

            val second = request(listOf(draft))
            scene.shown(second)
            scene.confirmEnabled(true)
            assertNull(second.decision)
            scene.press(Key.Escape)
            scene.await("Escape cancels and removes the dialog") {
                second.decision != null && scene.tag("portal-dialog-surface") == null
            }
            assertSame(PortalDecision.Cancelled, second.decision)
            assertFalse(state.ownsKeyboardFocus)
        } finally { scene.close() }
    }

    @Test
    fun explicitTraversalThenEnterApprovesOnlyAfterLeavingTheSafeCancelDefault() {
        val draft = shortcut()
        val request = request(listOf(draft), configuring = true)
        val scene = scene(request)
        try {
            scene.shown(request)
            assertNotNull(scene.text("配置全局快捷键"))
            assertTrue(assertNotNull(scene.tag("portal-shortcuts-confirm")).hasText("保存"))
            repeat(8) { scene.frame() }
            assertNull(request.decision)
            scene.press(Key.Tab)
            scene.await("explicit keyboard focus on Save") { scene.focused("portal-shortcuts-confirm") }
            assertNull(request.decision, "focus traversal is not approval")
            scene.press(Key.Enter)
            scene.await("explicit keyboard approval") { request.decision != null }
            assertEquals(PortalDecision.GlobalShortcuts(mapOf(draft.id to draft.chords)), request.decision)
        } finally { scene.close() }
    }

    @Test
    fun unsupportedPreferredTriggerRequiresARealKeyChoiceBeforeApproval() {
        val draft = unsupported()
        val request = request(listOf(draft))
        val scene = scene(request)
        try {
            scene.shown(request)
            assertEquals(ToggleableState.On, scene.tag("portal-shortcut-enabled-${draft.id}")?.config?.getOrNull(SemanticsProperties.ToggleableState))
            assertNotNull(scene.tag("portal-shortcut-needs-key-${draft.id}"))
            assertNotNull(scene.rowText(draft.id, "应用建议：${draft.preferredTrigger}"))
            scene.confirmEnabled(false)
            scene.click("portal-shortcuts-confirm")
            assertNull(request.decision)
            assertTrue(request.model.state.value.shortcuts.single().chords.isEmpty(), "no first key may be selected implicitly")
            scene.save("global-shortcuts-unsupported.png")

            scene.click(scene.rowText(draft.id, "Add binding").boundsInRoot.center)
            scene.await("explicit new binding") { scene.description(draft.id, "Key: A") != null }
            assertNull(scene.tag("portal-shortcut-needs-key-${draft.id}"))
            scene.click(scene.chip(draft.id, "Ctrl").boundsInRoot.center)
            scene.pickKey(draft.id, BindingKey.A, BindingKey.B)
            scene.confirmEnabled(true)
            val chosen = listOf(KeyChord(BindingKey.B, KeyModifiers.Ctrl))
            assertEquals(chosen, request.model.state.value.shortcuts.single().chords)
            assertNull(request.decision, "choosing a trigger still requires the approval action")
            assertTrue(request.keybinds.chords(draft.id).isEmpty())
            scene.click("portal-shortcuts-confirm")
            scene.await("chosen trigger is approved") { request.decision != null }
            assertEquals(PortalDecision.GlobalShortcuts(mapOf(draft.id to chosen)), request.decision)
        } finally { scene.close() }
    }

    @Test
    fun explicitlyDisablingAnUnresolvedRowReturnsAnEmptyChordListWithoutApprovingEarly() {
        val retained = shortcut(id = "retained", key = BindingKey.C)
        val disabled = unsupported()
        val request = request(listOf(retained, disabled))
        val scene = scene(request)
        try {
            scene.shown(request)
            scene.confirmEnabled(false)
            scene.click("portal-shortcut-enabled-${disabled.id}")
            scene.await("explicitly disabled unresolved shortcut") {
                scene.tag("portal-shortcut-enabled-${disabled.id}")?.config?.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.Off
            }
            assertNull(scene.tag("portal-shortcut-needs-key-${disabled.id}"))
            assertNotNull(scene.rowText(disabled.id, "Add binding").config.getOrNull(SemanticsProperties.Disabled))
            scene.confirmEnabled(true)
            assertNull(request.decision, "disabling a row does not also approve the remaining shortcuts")
            scene.click("portal-shortcuts-confirm")
            scene.await("explicit disabled-row decision") { request.decision != null }
            assertEquals(
                PortalDecision.GlobalShortcuts(mapOf(retained.id to retained.chords, disabled.id to emptyList())),
                request.decision,
            )
        } finally { scene.close() }
    }

    @Test
    fun reusedModifierChipsKeyPickerAndRemoveControlsKeepEditsUnapprovedUntilConfirmation() {
        val draft = shortcut(key = BindingKey.A, modifiers = KeyModifiers.Super)
        val request = request(listOf(draft))
        val scene = scene(request)
        try {
            scene.shown(request)
            assertEquals(ToggleableState.On, scene.chip(draft.id, "Super").config.getOrNull(SemanticsProperties.ToggleableState))
            for (label in listOf("Ctrl", "Alt", "Shift")) {
                assertEquals(ToggleableState.Off, scene.chip(draft.id, label).config.getOrNull(SemanticsProperties.ToggleableState))
                scene.click(scene.chip(draft.id, label).boundsInRoot.center)
                assertEquals(ToggleableState.On, scene.chip(draft.id, label).config.getOrNull(SemanticsProperties.ToggleableState))
            }
            scene.click(scene.chip(draft.id, "Super").boundsInRoot.center)
            assertEquals(ToggleableState.Off, scene.chip(draft.id, "Super").config.getOrNull(SemanticsProperties.ToggleableState))
            scene.pickKey(draft.id, BindingKey.A, BindingKey.C, "global-shortcuts-key-picker.png")
            assertEquals(
                listOf(KeyChord(BindingKey.C, KeyModifiers.Ctrl or KeyModifiers.Alt or KeyModifiers.Shift)),
                request.model.state.value.shortcuts.single().chords,
            )
            assertNull(request.decision)
            assertTrue(request.keybinds.chords(draft.id).isEmpty())

            scene.click(assertNotNull(scene.description(draft.id, "Remove binding")).boundsInRoot.center)
            scene.await("removing the last binding requires a new choice") { scene.tag("portal-shortcut-needs-key-${draft.id}") != null }
            scene.confirmEnabled(false)
            assertEquals(ToggleableState.On, scene.tag("portal-shortcut-enabled-${draft.id}")?.config?.getOrNull(SemanticsProperties.ToggleableState))
            assertNull(request.decision, "removing every chord is not an implicit disable or approval")
            scene.click(scene.rowText(draft.id, "Add binding").boundsInRoot.center)
            scene.await("replacement binding") { scene.description(draft.id, "Key: A") != null }
            scene.click(scene.chip(draft.id, "Alt").boundsInRoot.center)
            scene.pickKey(draft.id, BindingKey.A, BindingKey.B)
            scene.confirmEnabled(true)
            assertNull(request.decision)
            scene.click("portal-shortcuts-confirm")
            scene.await("edited shortcut approval") { request.decision != null }
            assertEquals(
                PortalDecision.GlobalShortcuts(mapOf(draft.id to listOf(KeyChord(BindingKey.B, KeyModifiers.Alt)))),
                request.decision,
            )
        } finally { scene.close() }
    }

    @Test
    fun realHostConflictBlocksApprovalAndChoosingAFreeKeyClearsTheError() {
        val reserved = KeybindEntry(
            id = "shell-reserved",
            label = "Shell reserved action",
            group = "Shell",
            defaultChords = listOf(KeyChord(BindingKey.A, KeyModifiers.Ctrl)),
            activation = KeybindActivation.GlobalWhenEnabled,
        )
        val draft = shortcut()
        val request = request(listOf(draft), coreEntries = listOf(reserved))
        val scene = scene(request)
        try {
            scene.shown(request)
            scene.confirmEnabled(true)
            scene.pickKey(draft.id, BindingKey.B, BindingKey.A)
            scene.await("real host conflict appears") { scene.tag("portal-shortcuts-conflict") != null }
            val conflict = assertNotNull(scene.tag("portal-shortcuts-conflict"))
            assertTrue(conflict.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(reserved.label) } == true)
            scene.confirmEnabled(false)
            scene.click("portal-shortcuts-confirm")
            assertNull(request.decision, "a conflicting candidate cannot complete the request")
            assertEquals(reserved.defaultChords, request.keybinds.chords(reserved.id))
            assertTrue(request.keybinds.chords(draft.id).isEmpty())

            scene.pickKey(draft.id, BindingKey.A, BindingKey.C)
            scene.await("free trigger clears the conflict") { scene.tag("portal-shortcuts-conflict") == null }
            scene.confirmEnabled(true)
            assertNull(request.decision)
            scene.click("portal-shortcuts-confirm")
            scene.await("conflict-free approval") { request.decision != null }
            assertEquals(
                PortalDecision.GlobalShortcuts(mapOf(draft.id to listOf(KeyChord(BindingKey.C, KeyModifiers.Ctrl)))),
                request.decision,
            )
            assertEquals(reserved.defaultChords, request.keybinds.chords(reserved.id))
        } finally { scene.close() }
    }

    @Test
    fun narrowOutputScrollsALongListToAnExplicitLastRowDecision() {
        val drafts = BindingKey.entries.take(17).mapIndexed { index, key ->
            shortcut(id = "shortcut-${index + 1}", description = "Requested application action ${index + 1}", key = key)
        } + unsupported("last-shortcut")
        val request = request(drafts)
        val output = IntRect(320, 0, 640, 360)
        val scene = scene(request, width = 640, height = 480, outputBounds = output)
        try {
            scene.shown(request)
            scene.confirmEnabled(false)
            val surface = assertNotNull(scene.tag("portal-dialog-surface")).boundsInRoot
            assertTrue(surface.left >= output.left + 16 && surface.right <= output.right - 16)
            assertTrue(surface.top >= output.top + 16 && surface.bottom <= output.bottom - 16)
            val scroll = assertNotNull(scene.tag("portal-dialog-scroll"))
            val viewport = scroll.boundsInRoot
            val range = assertNotNull(scroll.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
            assertTrue(range.maxValue() > 0f, "long shortcut lists must expose a real scrollable consumer")
            val before = range.value()
            scene.save("global-shortcuts-narrow.png")
            scene.sendPointerEvent(PointerEventType.Scroll, viewport.center, scrollDelta = Offset(0f, 10_000f), timeMillis = time)
            scene.await("shortcut list wheel scroll") { range.value() > before }
            val lastToggleTag = "portal-shortcut-enabled-last-shortcut"
            val lastToggle = scene.reveal(lastToggleTag).boundsInRoot
            assertTrue(lastToggle.top >= viewport.top && lastToggle.bottom <= viewport.bottom)
            assertTrue(lastToggle.left >= viewport.left && lastToggle.right <= viewport.right)
            assertNull(request.decision)
            scene.click(lastToggleTag)
            scene.await("last row is explicitly disabled") {
                scene.tag(lastToggleTag)?.config?.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.Off
            }
            scene.confirmEnabled(true)
            assertNull(request.decision)
            scene.save("global-shortcuts-narrow-scrolled.png")
            scene.click("portal-shortcuts-confirm")
            scene.await("long-list approval") { request.decision != null }
            assertEquals(
                PortalDecision.GlobalShortcuts(drafts.associate { it.id to it.chords }),
                request.decision,
            )
            assertEquals(drafts.dropLast(1), request.model.state.value.shortcuts.dropLast(1), "scrolling must not change earlier entries")
            assertFalse(request.model.state.value.shortcuts.last().enabled)
        } finally { scene.close() }
    }
}

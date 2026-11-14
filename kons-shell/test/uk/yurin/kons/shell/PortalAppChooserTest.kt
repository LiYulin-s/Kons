package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.appchooser.AppChooserParameters
import uk.yurin.kons.portal.appchooser.PortalAppChooserModel
import uk.yurin.kons.portal.appchooser.PortalApplicationChoice
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.appchooser.PortalAppChooser
import uk.yurin.kons.shell.portal.dialog.PortalDialogState

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class PortalAppChooserTest {
    private var time = 0L
    private val owner = CoroutineScope(SceneDispatcher + SupervisorJob())
    private val models = ArrayList<PortalAppChooserModel>()
    private val state = PortalDialogState()
    private var open by mutableStateOf(true)
    private var cancelled = 0
    private val confirmed = ArrayList<PortalApplicationChoice>()

    @AfterEach
    fun dispose() {
        models.forEach { it.close() }
        owner.cancel()
        SceneDispatcher.advanceTo(time + 1)
        SceneDispatcher.reset()
    }

    private fun model(
        ids: List<String>,
        lastChoice: String? = null,
        metadata: Map<String, PortalApplicationChoice> = ids.associateWith { PortalApplicationChoice(it, "Application $it", null) },
    ): PortalAppChooserModel = PortalAppChooserModel(owner, ids, lastChoice) { metadata }.also(models::add)

    private fun scene(model: PortalAppChooserModel, width: Int = 1000, height: Int = 760): ImageComposeScene {
        val prompt = PortalPrompt.AppChooser(
            PortalIdentity("app-request-${models.size}", "org.example.Requester"),
            AppChooserParameters(filename = "有 空格.txt", contentType = "text/plain"),
            model,
        )
        return testShellScene(width, height, TestShellScope(owner)) {
            MaterialTheme {
                SideEffect { state.present(if (open) prompt else null) }
                Box(Modifier.fillMaxSize()) {
                    if (open) {
                        PortalAppChooser(
                            prompt = prompt,
                            state = state,
                            outputBounds = null,
                            appName = "Trusted Requester",
                            appIcon = null,
                            iconLoader = null,
                            onCancel = { cancelled++; open = false },
                            onConfirm = { confirmed.add(it); open = false },
                        )
                    }
                }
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
        repeat(120) {
            frame()
            if (condition()) return
        }
        error("Timed out waiting for $label")
    }

    private fun SemanticsNode.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun ImageComposeScene.tag(tag: String): SemanticsNode? = semanticsOwners.firstNotNullOfOrNull { owner ->
        owner.rootSemanticsNode.find { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
    }

    private fun ImageComposeScene.focused(tag: String): Boolean =
        this.tag(tag)?.config?.getOrNull(SemanticsProperties.Focused) == true

    private fun ImageComposeScene.shown(model: PortalAppChooserModel) = await("chooser and safe cancel focus") {
        tag("portal-dialog-surface") != null && focused("portal-app-cancel") && !model.state.value.loading
    }

    private fun ImageComposeScene.click(tag: String) {
        val point = assertNotNull(this.tag(tag)).boundsInRoot.center
        pointer(PointerEventType.Press, point, true)
        pointer(PointerEventType.Release, point, false)
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, point: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type, point, timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
        frame()
    }

    private fun ImageComposeScene.press(key: Key, shift: Boolean = false) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isShiftPressed = shift))
        frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isShiftPressed = shift))
        frame()
    }

    private fun ImageComposeScene.save(name: String) {
        await("settled chooser screenshot") {
            !Snapshot.current.hasPendingChanges() && !Snapshot.isApplyObserverNotificationPending && !hasInvalidations()
        }
        val root = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val directory = Files.createDirectories(root.resolve("build/offscreen-smoke/portals"))
        render(time * 1_000_000).use { image ->
            assertNotNull(image.encodeToData()).use { data -> Files.write(directory.resolve(name), data.bytes) }
        }
    }

    @Test
    fun aValidLastChoiceDoesNotMoveDefaultFocusOffCancelAndEnterCancels() {
        val model = model(listOf("original-wire-id", "second.desktop"), lastChoice = "original-wire-id")
        val scene = scene(model)
        try {
            scene.shown(model)
            assertEquals("original-wire-id", model.selectedChoice()?.id)
            assertNull(scene.tag("portal-app-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.save("app-chooser-last-choice.png")
            scene.press(Key.Enter)
            assertEquals(1, cancelled)
            assertTrue(confirmed.isEmpty())
            assertNull(scene.tag("portal-dialog-surface"))
        } finally { scene.close() }
    }

    @Test
    fun searchEnterRequiresAnExplicitSelectionAndReturnsTheOriginalWireIdNotTheDesktopSuffix() {
        val ids = listOf("org.example.Handler", "other.desktop", "unknown")
        val model = model(
            ids,
            metadata = mapOf(
                "org.example.Handler" to PortalApplicationChoice("org.example.Handler.desktop", "Same display name", null),
                "other.desktop" to PortalApplicationChoice("other.desktop", "Same display name", null),
            ),
        )
        val scene = scene(model)
        try {
            scene.shown(model)
            assertNotNull(scene.tag("portal-app-choice-unknown")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.click("portal-app-search")
            scene.press(Key.Enter)
            assertTrue(confirmed.isEmpty())
            assertNull(model.selectedChoice())
            scene.press(Key.DirectionDown)
            assertEquals("org.example.Handler", model.selectedChoice()?.id)
            scene.press(Key.Enter)
            assertEquals(listOf("org.example.Handler"), confirmed.map { it.id })
            assertEquals("Same display name", confirmed.single().name)
            assertEquals(0, cancelled)
        } finally { scene.close() }
    }

    @Test
    fun updateChoicesRemovalThenEnterCannotApproveTheNewFirstEvenBeforeRecomposition() {
        val model = model(listOf("first", "second"), lastChoice = "first")
        val scene = scene(model)
        try {
            scene.shown(model)
            scene.click("portal-app-search")
            model.updateChoices(listOf("second"))
            assertNull(model.state.value.selectedId)
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            scene.await("updated candidates") { !model.state.value.loading && scene.tag("portal-app-choice-first") == null }
            assertTrue(confirmed.isEmpty())
            assertNull(model.selectedChoice())
            scene.press(Key.Enter)
            assertTrue(confirmed.isEmpty())
            assertNotNull(scene.tag("portal-app-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.save("app-chooser-updated-no-selection.png")
            scene.press(Key.Escape)
            assertEquals(1, cancelled)
        } finally { scene.close() }
    }

    @Test
    fun unavailableCandidateStaysVisibleDisabledAndEscapeUsesTheCancellationAction() {
        val model = model(listOf("missing.desktop"), lastChoice = "missing.desktop", metadata = emptyMap())
        val scene = scene(model)
        try {
            scene.shown(model)
            assertNotNull(scene.tag("portal-app-empty"))
            assertNotNull(scene.tag("portal-app-choice-missing.desktop"))
            assertNotNull(scene.tag("portal-app-choice-missing.desktop")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.click("portal-app-choice-missing.desktop")
            assertNull(model.selectedChoice())
            scene.click("portal-app-search")
            scene.press(Key.DirectionDown)
            scene.press(Key.Enter)
            assertTrue(confirmed.isEmpty())
            scene.save("app-chooser-unavailable.png")
            scene.press(Key.Escape)
            assertEquals(1, cancelled)
            assertTrue(confirmed.isEmpty())
        } finally { scene.close() }
    }

    @Test
    fun emptyChoicesHaveNoConfirmAndTheCancelButtonEndsThePage() {
        val model = model(emptyList())
        val scene = scene(model)
        try {
            scene.shown(model)
            assertNotNull(scene.tag("portal-app-empty"))
            assertNotNull(scene.tag("portal-app-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.click("portal-app-cancel")
            assertEquals(1, cancelled)
            assertTrue(confirmed.isEmpty())
            assertFalse(open)
        } finally { scene.close() }
    }

    @Test
    fun narrowPageScrollsCandidatesAndTabFocusAloneDoesNotChooseAnApplication() {
        val model = model((1..18).map { "handler-$it.desktop" })
        val scene = scene(model, width = 360, height = 420)
        try {
            scene.shown(model)
            val bounds = assertNotNull(scene.tag("portal-dialog-surface")).boundsInRoot
            assertTrue(bounds.left >= 16f && bounds.right <= 344f)
            assertTrue(bounds.top >= 16f && bounds.bottom <= 404f)
            val scroll = assertNotNull(scene.tag("portal-dialog-scroll")?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
            assertTrue(scroll.maxValue() > 0f)
            scene.press(Key.Tab)
            assertTrue(scene.focused("portal-app-search"))
            repeat(12) { scene.press(Key.Tab) }
            assertTrue(scene.focused("portal-app-choice-handler-12.desktop"))
            assertNull(model.selectedChoice(), "focus navigation is not approval or automatic selection")
            scene.press(Key.DirectionDown)
            assertTrue(scene.focused("portal-app-choice-handler-13.desktop"))
            assertEquals("handler-13.desktop", model.selectedChoice()?.id)
            scene.save("app-chooser-narrow-scroll.png")
            scene.press(Key.Enter)
            assertEquals(listOf("handler-13.desktop"), confirmed.map { it.id })
        } finally { scene.close() }
    }
}

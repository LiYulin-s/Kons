package uk.yurin.kons.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.zIndex
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.dialog.PortalChoice
import uk.yurin.kons.portal.dialog.PortalChoiceOption
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogs

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class PortalDialogsTest {
    private var time = 0L
    private val owner = CoroutineScope(SceneDispatcher + SupervisorJob())
    private val host = PortalDialogHost(owner)
    private val state = PortalDialogState()
    private val backgroundFocus = FocusRequester()
    private var backgroundHasFocus = false
    private var backgroundClicks = 0
    private var backgroundKeys = 0

    private class RequestResult {
        var decision: PortalDecision? = null
    }

    @AfterEach
    fun dispose() {
        owner.launch { host.close() }
        SceneDispatcher.advanceTo(time + 1)
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun request(prompt: PortalPrompt): RequestResult = RequestResult().also { result ->
        owner.launch { result.decision = host.request(prompt) }
    }

    private fun access(
        handle: String = "request",
        appId: String = "org.example.Camera",
        modal: Boolean = true,
        choices: List<PortalChoice> = emptyList(),
    ) = PortalPrompt.Access(
        identity = PortalIdentity(handle, appId),
        title = "Camera access",
        subtitle = "Join the video meeting",
        body = "The application wants to use your camera.",
        icon = "camera-web",
        grantLabel = "Use camera",
        denyLabel = "Not now",
        choices = choices,
        modal = modal,
    )

    private fun scene(
        width: Int = 1000,
        height: Int = 760,
        outputBounds: IntRect? = null,
        appName: (String) -> String? = { if (it == "org.example.Camera") "Trusted Camera" else null },
    ): ImageComposeScene = testShellScene(width, height, TestShellScope(owner)) {
        MaterialTheme {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            event.changes.filter { it.pressed && !it.previousPressed }.forEach {
                                state.pointerPressed(it.position)
                            }
                        }
                    }
                },
            ) {
                Box(
                    Modifier.fillMaxSize()
                        .background(Color(0xff276b82))
                        .testTag("background-application")
                        .focusRequester(backgroundFocus)
                        .onFocusChanged { backgroundHasFocus = it.hasFocus }
                        .onPreviewKeyEvent {
                            if (it.type == KeyEventType.KeyDown) backgroundKeys++
                            false
                        }
                        .clickable {
                            backgroundClicks++
                            backgroundFocus.requestFocus()
                        },
                )
                PortalDialogs(
                    host = host,
                    state = state,
                    outputBounds = outputBounds,
                    appName = appName,
                    appIcon = { "application-x-executable" },
                    modifier = Modifier.zIndex(100f),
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
        repeat(120) {
            frame()
            if (condition()) return
        }
        error("Timed out waiting for $label")
    }

    private fun SemanticsNode.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun ImageComposeScene.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.find(predicate) }

    private fun ImageComposeScene.tag(value: String): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.TestTag) == value }

    private fun ImageComposeScene.text(value: String): SemanticsNode? =
        find { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }

    private fun ImageComposeScene.focused(tag: String): Boolean =
        this.tag(tag)?.config?.getOrNull(SemanticsProperties.Focused) == true

    private fun ImageComposeScene.pointer(type: PointerEventType, point: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type, point, timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
        frame()
    }

    private fun ImageComposeScene.click(point: Offset) {
        pointer(PointerEventType.Press, point, true)
        pointer(PointerEventType.Release, point, false)
    }

    private fun ImageComposeScene.click(tag: String) = click(assertNotNull(this.tag(tag)).boundsInRoot.center)

    private fun ImageComposeScene.press(key: Key, shift: Boolean = false) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isShiftPressed = shift))
        frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isShiftPressed = shift))
        frame()
    }

    private fun ImageComposeScene.shown() = await("presented dialog with safe default focus") {
        tag("portal-dialog-surface") != null && focused("portal-deny") && state.ownsKeyboardFocus
    }

    private fun ImageComposeScene.save(name: String) {
        await("settled screenshot") {
            !Snapshot.current.hasPendingChanges() &&
                !Snapshot.isApplyObserverNotificationPending && !hasInvalidations()
        }
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val directory = Files.createDirectories(repo.resolve("build/offscreen-smoke/portals"))
        render(time * 1_000_000).use { image ->
            assertNotNull(image.encodeToData()).use { data -> Files.write(directory.resolve(name), data.bytes) }
        }
    }

    @Test
    fun trustedIdentityAndCompleteRequestStaySeparateAndModalOutsidePressDoesNotDismiss() {
        val prompt = access().copy(title = "A different application's title")
        val result = request(prompt)
        val scene = scene()
        try {
            scene.shown()
            assertNotNull(scene.text("Trusted Camera"))
            assertNotNull(scene.text("访问授权"))
            assertNotNull(scene.text(prompt.title))
            assertNotNull(scene.text(prompt.subtitle))
            assertNotNull(scene.text(prompt.body))
            assertNotNull(scene.text(prompt.grantLabel))
            assertNotNull(scene.text(prompt.denyLabel))
            assertNotNull(scene.tag("portal-application-icon"))
            assertNotNull(scene.tag("portal-request-icon"))
            assertEquals("Trusted Camera · 访问授权", scene.tag("portal-dialog-surface")?.config?.getOrNull(SemanticsProperties.PaneTitle))
            assertTrue(state.modalVisible)
            scene.click(Offset(8f, 8f))
            assertEquals(0, backgroundClicks)
            assertTrue(state.ownsKeyboardFocus)
            assertNull(result.decision)
            assertSame(prompt, host.prompt.value)
            scene.save("access-desktop.png")
            scene.press(Key.Enter)
            scene.await("default deny completes cancellation") { result.decision != null }
            assertSame(PortalDecision.Cancelled, result.decision)
            scene.await("dialog and lease removed") { scene.tag("portal-dialog-surface") == null && !state.ownsKeyboardFocus }
            assertFalse(state.modalVisible)
        } finally { scene.close() }
    }

    @Test
    fun anonymousAppDoesNotConsultTrustedMetadataOrReuseTheRequestTitleAsIdentity() {
        var lookups = 0
        val result = request(access(appId = "").copy(title = "Trusted Camera"))
        val scene = scene(appName = { lookups++; "Wrong identity" })
        try {
            scene.shown()
            assertNotNull(scene.text("未标识的应用"))
            assertEquals(0, lookups)
            assertEquals("未标识的应用 · 访问授权", scene.tag("portal-dialog-surface")?.config?.getOrNull(SemanticsProperties.PaneTitle))
            scene.press(Key.Escape)
            scene.await("anonymous cancellation") { result.decision != null }
            assertSame(PortalDecision.Cancelled, result.decision)
        } finally { scene.close() }
    }

    @Test
    fun keyboardTraversesTypedChoicesAndRequiresValidSelectionBeforeConfirmation() {
        val choices = listOf(
            PortalChoice("remember", "Remember for this request", emptyList(), ""),
            PortalChoice("device", "Camera", listOf(PortalChoiceOption("front", "Front camera"), PortalChoiceOption("back", "Back camera")), ""),
        )
        val result = request(access(choices = choices))
        val scene = scene()
        try {
            scene.shown()
            assertNotNull(scene.tag("portal-grant")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.click("portal-grant")
            assertNull(result.decision)
            scene.press(Key.Tab)
            scene.await("boolean focus skips disabled approval") { scene.focused("portal-choice-remember") }
            scene.press(Key.Enter)
            assertEquals(ToggleableState.On, scene.tag("portal-choice-remember")?.config?.getOrNull(SemanticsProperties.ToggleableState))
            assertNotNull(scene.tag("portal-grant")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.press(Key.Tab)
            scene.press(Key.Enter)
            assertEquals(true, scene.tag("portal-choice-device-front")?.config?.getOrNull(SemanticsProperties.Selected))
            assertNull(scene.tag("portal-grant")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.press(Key.Tab)
            scene.press(Key.Enter)
            assertEquals(true, scene.tag("portal-choice-device-back")?.config?.getOrNull(SemanticsProperties.Selected))
            scene.press(Key.Tab)
            scene.await("deny after choices") { scene.focused("portal-deny") }
            scene.press(Key.Tab)
            scene.await("explicit approval focus") { scene.focused("portal-grant") }
            scene.save("access-choices.png")
            scene.press(Key.Enter)
            scene.await("approved choice result") { result.decision != null }
            assertEquals(PortalDecision.Access(mapOf("remember" to "true", "device" to "back")), result.decision)
        } finally { scene.close() }
    }

    @Test
    fun reverseTabWrapsInsideTheDialogAndEscUsesTheSameRequestCancellation() {
        val result = request(access())
        val scene = scene()
        try {
            scene.shown()
            scene.press(Key.Tab, shift = true)
            scene.await("reverse traversal wraps to grant") { scene.focused("portal-grant") }
            scene.press(Key.Tab)
            scene.await("forward traversal wraps to deny") { scene.focused("portal-deny") }
            assertFalse(backgroundHasFocus)
            assertEquals(0, backgroundKeys)
            scene.press(Key.Escape)
            scene.await("escape cancellation") { result.decision != null }
            assertSame(PortalDecision.Cancelled, result.decision)
            assertNull(host.prompt.value)
        } finally { scene.close() }
    }

    @Test
    fun nonmodalFocusLeaseSurvivesAutomaticFocusLossUntilAnExplicitOutsidePress() {
        val prompt = access(modal = false)
        val result = request(prompt)
        val scene = scene()
        try {
            scene.shown()
            assertFalse(state.modalVisible)
            assertNull(scene.tag("portal-modal-scrim"))
            backgroundFocus.requestFocus()
            assertTrue(state.ownsKeyboardFocus, "Transient focus notifications must not release the portal lease")
            scene.await("focus lease reclaims an automatic steal") { scene.focused("portal-deny") && !backgroundHasFocus }
            scene.click(Offset(8f, 8f))
            scene.await("explicit background press returns keyboard ownership") { !state.ownsKeyboardFocus && backgroundHasFocus }
            assertEquals(1, backgroundClicks)
            assertSame(prompt, host.prompt.value)
            assertNull(result.decision)
            scene.press(Key.Escape)
            assertTrue(backgroundKeys > 0)
            assertNull(result.decision, "Background keyboard input must not cancel an unfocused nonmodal request")
            val identity = assertNotNull(scene.tag("portal-application-name")).boundsInRoot.center
            scene.click(identity)
            scene.await("inside press reacquires the dialog lease") { state.ownsKeyboardFocus && scene.focused("portal-deny") }
            assertEquals(1, backgroundClicks)
            scene.press(Key.Escape)
            scene.await("focused nonmodal cancellation") { result.decision != null }
            assertSame(PortalDecision.Cancelled, result.decision)
        } finally { scene.close() }
    }

    @Test
    fun queuedCloseNeverPresentsAndReplacingTheActiveDialogResetsTheSafeDefaultFocus() {
        val first = request(access("first"))
        val removed = request(access("removed"))
        val last = request(access("last").copy(title = "Last request"))
        val scene = scene()
        try {
            scene.shown()
            owner.launch { host.cancel("removed") }
            scene.await("queued close result") { removed.decision != null }
            assertSame(PortalDecision.Cancelled, removed.decision)
            scene.press(Key.Tab)
            scene.await("first approval focused") { scene.focused("portal-grant") }
            scene.press(Key.Enter)
            scene.await("first accepted and last visible") { first.decision != null && scene.text("Last request") != null }
            assertEquals(PortalDecision.Access(emptyMap()), first.decision)
            scene.shown()
            scene.press(Key.Enter)
            scene.await("replacement defaults to deny") { last.decision != null }
            assertSame(PortalDecision.Cancelled, last.decision)
            assertNull(host.prompt.value)
        } finally { scene.close() }
    }

    @Test
    fun identicalReplacementHandleResetsChoicesAndRejectsThePreviousApprovalCallback() {
        val prompt = access("reused", choices = listOf(PortalChoice("remember", "Remember", emptyList(), "false")))
        val first = request(prompt)
        val replacement = prompt.copy()
        val second = RequestResult()
        val scene = scene()
        try {
            scene.shown()
            scene.click("portal-choice-remember")
            assertEquals(ToggleableState.On, scene.tag("portal-choice-remember")?.config?.getOrNull(SemanticsProperties.ToggleableState))
            val oldApproval = assertNotNull(scene.tag("portal-grant")?.config?.getOrNull(SemanticsActions.OnClick)?.action)
            owner.launch {
                host.cancel(prompt.identity.handle)
                launch(start = CoroutineStart.UNDISPATCHED) { second.decision = host.request(replacement) }
                assertFalse(state.isKeyboardReadyFor(replacement), "A new presentation cannot inherit old readiness")
                oldApproval()
            }
            scene.await("identical replacement published") { host.prompt.value === replacement }
            scene.shown()
            assertTrue(state.isKeyboardReadyFor(replacement))
            scene.frame()
            assertSame(PortalDecision.Cancelled, first.decision)
            assertNull(second.decision, "A late callback must not authorize a new request reusing the handle")
            assertEquals(ToggleableState.Off, scene.tag("portal-choice-remember")?.config?.getOrNull(SemanticsProperties.ToggleableState))
            scene.press(Key.Enter)
            scene.await("replacement still defaults to cancellation") { second.decision != null }
            assertSame(PortalDecision.Cancelled, second.decision)
        } finally { scene.close() }
    }

    @Test
    fun modalReadinessGateHasNoPhantomUiOrFocusAndCloseWorksWhileWaiting() {
        owner.launch { host.setCanPresentModal(false) }
        val waiting = request(access("waiting"))
        val next = request(access("next"))
        val scene = scene()
        try {
            repeat(4) { scene.frame() }
            assertNull(scene.tag("portal-dialog-surface"))
            assertFalse(state.modalVisible)
            assertFalse(state.ownsKeyboardFocus)
            owner.launch { host.cancel("waiting") }
            scene.await("waiting request cancellation") { waiting.decision != null }
            assertSame(PortalDecision.Cancelled, waiting.decision)
            assertNull(scene.tag("portal-dialog-surface"))
            owner.launch { host.setCanPresentModal(true) }
            scene.shown()
            owner.launch { host.cancel("next") }
            scene.await("external close removes active UI") { next.decision != null && scene.tag("portal-dialog-surface") == null }
            assertSame(PortalDecision.Cancelled, next.decision)
            assertFalse(state.ownsKeyboardFocus)
        } finally { scene.close() }
    }

    @Test
    fun parentOutputBoundsAnd720DpLimitRemainAvailableOverFullscreenBackground() {
        val result = request(access())
        val output = IntRect(900, 40, 1700, 840)
        val scene = scene(1800, 900, output)
        try {
            scene.shown()
            val surface = assertNotNull(scene.tag("portal-dialog-surface")).boundsInRoot
            assertEquals(720f, surface.width)
            assertTrue(surface.left >= output.left + 16 && surface.right <= output.right - 16)
            assertTrue(surface.top >= output.top + 16 && surface.bottom <= output.bottom - 16)
            scene.click(Offset(20f, 20f))
            assertEquals(0, backgroundClicks, "A modal must also shield the other output")
            scene.save("access-parent-output.png")
            scene.click("portal-grant")
            scene.await("confirmation above full-screen content") { result.decision != null }
            assertEquals(PortalDecision.Access(emptyMap()), result.decision)
        } finally { scene.close() }
    }

    @Test
    fun narrowOutputClipsAllContentAndScrollsToRealChoicesWithoutAPopup() {
        val devices = (1..16).map { PortalChoiceOption("device-$it", "Camera $it") }
        val prompt = access(choices = listOf(PortalChoice("device", "Select a camera", devices, ""))).copy(
            body = (1..8).joinToString("\n") { "Read the camera access details before choosing a device. Paragraph $it." },
        )
        val result = request(prompt)
        val output = IntRect(320, 0, 640, 360)
        val scene = scene(640, 480, output)
        try {
            scene.shown()
            val surface = assertNotNull(scene.tag("portal-dialog-surface")).boundsInRoot
            assertTrue(surface.left >= output.left + 16 && surface.right <= output.right - 16)
            assertTrue(surface.top >= output.top + 16 && surface.bottom <= output.bottom - 16)
            val viewport = assertNotNull(scene.tag("portal-dialog-scroll")).boundsInRoot
            val range = assertNotNull(scene.tag("portal-dialog-scroll")?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
            assertTrue(range.maxValue() > 0f)
            val before = range.value()
            scene.save("access-narrow.png")
            scene.sendPointerEvent(PointerEventType.Scroll, viewport.center, scrollDelta = Offset(0f, 10_000f), timeMillis = time)
            scene.await("bounded content really scrolls") { range.value() > before }
            scene.await("last camera is inside the clipped viewport") {
                val option = scene.tag("portal-choice-device-device-16")?.boundsInRoot
                option != null && option.height >= 40f && option.top >= viewport.top && option.bottom <= viewport.bottom
            }
            scene.click("portal-choice-device-device-16")
            assertEquals(true, scene.tag("portal-choice-device-device-16")?.config?.getOrNull(SemanticsProperties.Selected))
            assertNull(scene.tag("portal-grant")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.save("access-narrow-scrolled.png")
            scene.click("portal-grant")
            scene.await("last scrolled choice accepted") { result.decision != null }
            assertEquals(PortalDecision.Access(mapOf("device" to "device-16")), result.decision)
        } finally { scene.close() }
    }

    @Test
    fun veryShortOutputMakesTheWholeSurfaceScrollableWithoutGrowingPastItsMargins() {
        val result = request(access())
        val scene = scene(280, 190)
        try {
            scene.shown()
            val surface = assertNotNull(scene.tag("portal-dialog-surface")).boundsInRoot
            assertTrue(surface.left >= 16f && surface.right <= 264f)
            assertTrue(surface.top >= 16f && surface.bottom <= 174f)
            val scroll = assertNotNull(scene.tag("portal-dialog-scroll")?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
            assertTrue(scroll.maxValue() > 0f)
            scene.await("default deny scrolls into the short viewport") {
                val deny = scene.tag("portal-deny")?.boundsInRoot
                deny != null && deny.height >= 32f && deny.top >= surface.top && deny.bottom <= surface.bottom
            }
            scene.save("access-short.png")
            scene.press(Key.Tab)
            scene.await("approval remains reachable on a short output") {
                val grant = scene.tag("portal-grant")?.boundsInRoot
                scene.focused("portal-grant") && grant != null && grant.height >= 32f &&
                    grant.top >= surface.top && grant.bottom <= surface.bottom
            }
            scene.press(Key.Enter)
            scene.await("short-output request completes") { result.decision != null }
            assertEquals(PortalDecision.Access(emptyMap()), result.decision)
        } finally { scene.close() }
    }
}

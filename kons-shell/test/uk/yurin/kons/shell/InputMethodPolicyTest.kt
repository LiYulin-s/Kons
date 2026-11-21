// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.InputCandidate
import uk.yurin.kons.inputmethod.InputCandidates
import uk.yurin.kons.inputmethod.InputInteraction
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodHost
import uk.yurin.kons.inputmethod.InputMethodInfo
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodUiState
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputRect
import uk.yurin.kons.inputmethod.InputSource
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.LocalInputMethodPlatform
import uk.yurin.kons.inputmethod.rememberInputMethodHost
import uk.yurin.kons.inputmethod.ui.ImeActionMenuState
import uk.yurin.kons.shell.inputmethod.OskMode
import uk.yurin.kons.shell.inputmethod.ShellInputMethodHost
import uk.yurin.kons.shell.inputmethod.rememberShellInputMethodHost

/**
 * Drives `ShellInputMethodHost` visibility policy against a real, never
 * [InputMethodHost.start]-ed session service: platform state and input
 * interactions are injected exactly the way the coordinator publishes them,
 * and the presentation geometry is fed directly instead of through a frame.
 */
@OptIn(ExperimentalComposeUiApi::class)
class InputMethodPolicyTest {
    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private class Fixture(
        private val outputs: List<Rect> = listOf(Rect(0f, 0f, 960f, 1080f)),
    ) {
        val platform = TestInputMethodPlatform { command ->
            if (command is InputMethodCommand.Global &&
                command.operation is GlobalInputMethodOperation.ListInputMethods
            ) {
                InputMethodResult.Success(
                    InputMethodValue.Methods(
                        available = listOf(
                            InputMethodInfo("keyboard-us", "English (US)"),
                            InputMethodInfo("pinyin", "Pinyin"),
                        ),
                        enabled = listOf("keyboard-us", "pinyin"),
                        current = "keyboard-us",
                    ),
                )
            } else {
                InputMethodResult.Success()
            }
        }
        val scope = CoroutineScope(SceneDispatcher + Job())

        private class Handles(val service: InputMethodHost, val host: ShellInputMethodHost)
        private var handles: Handles? = null

        private val scene = ImageComposeScene(800, 600, coroutineContext = SceneDispatcher) {
            CompositionLocalProvider(LocalInputMethodPlatform provides platform) {
                val service = rememberInputMethodHost(scope)
                val host = rememberShellInputMethodHost(service, scope)
                handles = Handles(service, host)
                DisposableEffect(service) { onDispose { service.close() } }
            }
        }

        init {
            // Composition itself is effect-scheduled; one frame materializes the hosts.
            Snapshot.sendApplyNotifications()
            scene.render(16_000_000).close()
        }

        val host: ShellInputMethodHost
            get() = checkNotNull(handles) { "The input method scene has not composed" }.host

        private var interactionSerial = 0L
        private var tokenSerial = 0L
        private var lastTouchInputSerial = 0L
        private var caretSerial = 0

        fun updateState(change: InputMethodUiState.() -> InputMethodUiState) {
            platform.state.value = platform.state.value.change()
        }

        /** One real activation of [token]: a fresh target, serial and source record. */
        private fun activate(token: InputTargetToken?, source: InputSource, inputSerial: Long) {
            updateState {
                copy(
                    target = token,
                    activationSerial = activationSerial + 1,
                    activationSource = source,
                    activationInputSerial = inputSerial,
                    availability = InputMethodAvailability.Ready,
                )
            }
        }

        /** Touch into a field: the router first records the touch, then the target activates. */
        fun touchActivation(editable: Boolean = true): InputTargetToken {
            platform.input.value = InputInteraction(InputSource.Touch, ++interactionSerial, 240f, 400f)
            lastTouchInputSerial = interactionSerial
            val token = InputTargetToken(++tokenSerial, 1)
            activate(token, InputSource.Touch, interactionSerial)
            setEditable(editable)
            return token
        }

        /** A mouse click activation reports the pointer source and never counts as touch. */
        fun pointerActivation(): InputTargetToken {
            platform.input.value = InputInteraction(InputSource.Pointer, ++interactionSerial, 240f, 400f)
            val token = InputTargetToken(++tokenSerial, 1)
            activate(token, InputSource.Pointer, interactionSerial)
            return token
        }

        /**
         * The same field activates again without any new input behind it: the
         * recorded activation still points at the original touch interaction.
         */
        fun touchReactivation(): InputTargetToken {
            val token = InputTargetToken(++tokenSerial, 2)
            activate(token, InputSource.Touch, lastTouchInputSerial)
            return token
        }

        /** A non-modifier physical key: KeyboardAdapter only reports those. */
        fun physicalKey() {
            platform.input.value = platform.input.value.copy(
                source = InputSource.PhysicalKeyboard,
                serial = ++interactionSerial,
            )
        }

        fun touchWithoutActivation() {
            platform.input.value = InputInteraction(InputSource.Touch, ++interactionSerial, 100f, 100f)
        }

        /** The target session ended; deactivation is not an activation. */
        fun targetLost() {
            updateState { copy(target = null, caret = null, candidates = null) }
        }

        fun setEditable(editable: Boolean) {
            updateState { copy(contentType = contentType.copy(editable = editable)) }
        }

        /** Same session, a plain state change; nothing about the activation moves. */
        fun caretUpdate(rect: InputRect = InputRect(10f, 10f, 2f, 20f)) {
            updateState {
                copy(caret = if ((caretSerial++ and 1) == 0) rect else rect.copy(x = rect.x + 40f))
            }
        }

        fun candidates(revision: Long, mode: CandidateMode = CandidateMode.Paged) {
            updateState {
                copy(
                    candidates = InputCandidates(
                        candidateRevision = revision,
                        mode = mode,
                        items = listOf(InputCandidate("1", "word", "", true, 0)),
                        cursorIndex = 0,
                        hasPrev = false,
                        hasNext = false,
                        total = 1,
                        layoutHint = "not-set",
                        auxiliary = "",
                        tabs = emptyList(),
                    ),
                )
            }
        }

        fun noCandidates() {
            updateState { copy(candidates = null) }
        }

        /** Mirrors the session's per-composition presentation feed. */
        fun refreshPanel(outputs: List<Rect> = this.outputs) {
            val state = platform.state.value
            host.presentation.update(
                outputs = outputs,
                pointer = Offset(platform.input.value.x, platform.input.value.y),
                target = state.target,
                nativeOwner = null,
                targetBounds = null,
                caret = state.caret?.let { Rect(it.x, it.y, it.x + it.width, it.y + it.height) },
                panelRequested = host.wantsPanel,
                dragging = false,
                density = 1f,
            )
            platform.reportPanelVisible(host.panelVisible)
        }

        fun close() {
            scene.close()
            handles?.let {
                it.service.close()
                runBlocking { it.service.awaitClosed() }
            }
            handles = null
            scope.cancel()
        }
    }

    private fun <R> fixture(outputs: List<Rect> = listOf(Rect(0f, 0f, 960f, 1080f)), block: Fixture.() -> R): R {
        val fixture = Fixture(outputs)
        try {
            return fixture.block()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `autoTouch shows on touch activation and hides on physical input until the next touch activation`() {
        fixture {
            touchActivation()
            refreshPanel()
            assertTrue(host.wantsPanel)
            assertTrue(host.panelVisible)

            physicalKey()
            refreshPanel()
            assertFalse(host.wantsPanel)
            assertFalse(host.panelVisible)

            // More physical input and plain session churn do not reopen it.
            physicalKey()
            caretUpdate()
            refreshPanel()
            assertFalse(host.panelVisible)

            // A touch without a new field activation does not reopen the panel.
            host.updateHitRegion("osk-key", Rect(0f, 0f, 200f, 200f))
            assertTrue(host.hitTest(Offset(100f, 100f)))
            touchWithoutActivation()
            refreshPanel()
            assertFalse(host.panelVisible)

            touchReactivation()
            refreshPanel()
            assertFalse(host.panelVisible)

            // Only a genuinely new touch activation shows it again.
            touchActivation()
            refreshPanel()
            assertTrue(host.panelVisible)
        }
    }

    @Test
    fun `autoTouch clears an explicit open on physical input and ignores pointer activations`() {
        fixture {
            touchActivation()
            refreshPanel()
            assertTrue(host.panelVisible)

            host.show()
            refreshPanel()
            assertTrue(host.panelVisible)
            physicalKey()
            refreshPanel()
            assertFalse(host.panelVisible)

            // A mouse click into a field is not a touch activation.
            pointerActivation()
            refreshPanel()
            assertFalse(host.panelVisible)

            touchActivation()
            refreshPanel()
            assertTrue(host.panelVisible)
        }
    }

    @Test
    fun `a manual hide survives unchanged state and software hide requests`() {
        fixture {
            touchActivation()
            refreshPanel()
            assertTrue(host.panelVisible)

            host.hide()
            refreshPanel()
            assertFalse(host.wantsPanel)
            assertFalse(host.panelVisible)

            // Plain session traffic cannot resurrect the panel.
            caretUpdate()
            candidates(1)
            refreshPanel()
            assertFalse(host.panelVisible)

            // A software hide request behind the hide changes nothing.
            platform.requestPanelVisible(false)
            refreshPanel()
            assertFalse(host.panelVisible)

            // A software show request re-opens it.
            platform.requestPanelVisible(true)
            refreshPanel()
            assertTrue(host.panelVisible)

            host.hide()
            refreshPanel()
            assertFalse(host.panelVisible)

            // An explicit shell show re-opens it.
            host.show()
            refreshPanel()
            assertTrue(host.panelVisible)

            host.hide()
            refreshPanel()
            assertFalse(host.panelVisible)

            // A new touch activation re-opens it.
            touchActivation()
            refreshPanel()
            assertTrue(host.panelVisible)
        }
    }

    @Test
    fun `always mode follows editable targets only`() {
        fixture {
            host.setMode(OskMode.Always)
            refreshPanel()
            assertFalse(host.panelVisible)

            touchActivation()
            refreshPanel()
            assertTrue(host.panelVisible)

            // Physical typing does not hide Always.
            physicalKey()
            refreshPanel()
            assertTrue(host.panelVisible)

            // A non-editable target drops the panel.
            setEditable(false)
            refreshPanel()
            assertFalse(host.wantsPanel)
            assertFalse(host.panelVisible)

            // It comes back when the target turns editable again and leaves with the target.
            setEditable(true)
            refreshPanel()
            assertTrue(host.panelVisible)
            targetLost()
            refreshPanel()
            assertFalse(host.panelVisible)
        }
    }

    @Test
    fun `manual mode only answers explicit requests`() {
        fixture {
            host.setMode(OskMode.Manual)
            touchActivation()
            refreshPanel()
            assertFalse(host.wantsPanel)
            assertFalse(host.panelVisible)

            // Explicit shell requests drive it.
            host.show()
            refreshPanel()
            assertTrue(host.panelVisible)
            host.hide()
            refreshPanel()
            assertFalse(host.panelVisible)

            // A software keyboard request drives it the same way.
            platform.requestPanelVisible(true)
            refreshPanel()
            assertTrue(host.panelVisible)
            platform.requestPanelVisible(false)
            refreshPanel()
            assertFalse(host.panelVisible)

            // Physical input does not clear an explicit open in Manual mode.
            platform.requestPanelVisible(true)
            refreshPanel()
            assertTrue(host.panelVisible)
            physicalKey()
            refreshPanel()
            assertTrue(host.panelVisible)
        }
    }

    @Test
    fun `hiding the panel keeps the active target and its gesture`() {
        fixture {
            val token = touchActivation()
            refreshPanel()
            val gesture = assertNotNull(host.beginGesture())
            assertTrue(host.isCurrent(gesture))

            host.hide()
            refreshPanel()
            assertFalse(host.panelVisible)

            // Hiding is presentation-only; the editing session remains valid.
            assertEquals(token, host.uiState.value.target)
            assertTrue(host.isCurrent(gesture))
        }
    }

    @Test
    fun `without an output the panel accepts no gestures`() {
        fixture(outputs = emptyList()) {
            touchActivation()
            refreshPanel()
            assertTrue(host.wantsPanel)
            assertNull(host.beginGesture())
            host.updateHitRegion("osk", Rect(0f, 700f, 960f, 1080f))
            assertFalse(host.hitTest(Offset(480f, 900f)))

            // An output appearing restores gesture capture for the same target.
            refreshPanel(outputs = listOf(Rect(0f, 0f, 960f, 1080f)))
            val gesture = assertNotNull(host.beginGesture())
            assertTrue(host.isCurrent(gesture))
            assertTrue(host.hitTest(Offset(480f, 900f)))
        }
    }

    @Test
    fun `candidate action menus close on stale revisions modes and target changes`() {
        fixture {
            touchActivation()
            refreshPanel()
            candidates(5)
            val gesture = assertNotNull(host.beginGesture())

            fun menu(index: Int = 0) = ImeActionMenuState(
                gesture,
                revision = 5,
                mode = CandidateMode.Paged,
                index = index,
                items = listOf(InputAction(1, "Configure", false, "icon", false, false)),
                anchor = Rect(0f, 0f, 100f, 40f),
            )

            // A newer candidate revision retires the menu bound to revision 5.
            host.showActionMenu(menu())
            candidates(6)
            assertNull(host.actionMenu)

            // So does a candidate set with no revision to compare against.
            host.showActionMenu(menu())
            noCandidates()
            assertNull(host.actionMenu)

            // A mode change on the same revision is equally stale.
            host.showActionMenu(menu())
            candidates(5, mode = CandidateMode.Bulk)
            assertNull(host.actionMenu)

            // An unrelated emission keeps a still-current menu.
            val current = menu()
            host.showActionMenu(current)
            candidates(5)
            caretUpdate()
            assertSame(current, host.actionMenu)

            // A new target session invalidates it regardless.
            touchActivation()
            assertNull(host.actionMenu)
        }
    }

    @Test
    fun `global status menus survive candidate updates but not target changes`() {
        fixture {
            touchActivation()
            refreshPanel()
            candidates(5)
            val gesture = assertNotNull(host.beginGesture())
            val statusMenu = ImeActionMenuState(
                gesture,
                revision = 5,
                mode = CandidateMode.Paged,
                index = null,
                items = listOf(InputAction(9, "Engine settings", false, "icon", false, false)),
                anchor = Rect(0f, 0f, 100f, 40f),
            )
            host.showActionMenu(statusMenu)

            // Status actions belong to the target, not to a candidate revision:
            // new candidates do not strand the menu's captured revision.
            candidates(6)
            assertSame(statusMenu, host.actionMenu)
            noCandidates()
            assertSame(statusMenu, host.actionMenu)

            touchActivation()
            assertNull(host.actionMenu)
        }
    }

}

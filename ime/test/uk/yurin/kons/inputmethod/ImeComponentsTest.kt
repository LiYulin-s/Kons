// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package uk.yurin.kons.inputmethod

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.inputmethod.candidate.DesktopCandidatePopup
import uk.yurin.kons.inputmethod.osk.OnScreenKeyboard
import uk.yurin.kons.inputmethod.ui.BackspaceSym
import uk.yurin.kons.inputmethod.ui.ImeActionMenuState
import uk.yurin.kons.inputmethod.ui.ImeGesture
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.ReturnSym

class ImeComponentsTest {
    private var timeMs = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
        timeMs = 0L
    }

    private fun ImageComposeScene.frame(stepMs: Long = 16L) {
        Snapshot.sendApplyNotifications()
        timeMs += stepMs
        SceneDispatcher.advanceTo(timeMs)
        render(timeMs * 1_000_000).close()
    }

    private fun ImageComposeScene.findTag(tag: String): SemanticsNode? {
        fun visit(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
            for (child in node.children) {
                visit(child)?.let { return it }
            }
            return null
        }
        for (owner in semanticsOwners) {
            visit(owner.unmergedRootSemanticsNode)?.let { return it }
        }
        return null
    }

    private fun ImageComposeScene.tap(point: Offset, type: PointerType = PointerType.Touch) {
        sendPointerEvent(PointerEventType.Press, point, type = type, timeMillis = timeMs)
        frame()
        sendPointerEvent(PointerEventType.Release, point, type = type, timeMillis = timeMs)
        frame()
    }

    private class FakeImeController(
        initialState: InputMethodUiState,
        initialMethods: InputMethodValue.Methods = InputMethodValue.Methods(
            available = listOf(
                InputMethodInfo("keyboard-us", "English"),
                InputMethodInfo("pinyin", "Pinyin"),
            ),
            enabled = listOf("keyboard-us", "pinyin"),
            current = "pinyin",
        ),
    ) : ImeUiController {
        val stateFlow = MutableStateFlow(initialState)
        val methodsFlow = MutableStateFlow(initialMethods)
        override val uiState: StateFlow<InputMethodUiState> = stateFlow
        override val methods: StateFlow<InputMethodValue.Methods> = methodsFlow
        override var panelVisible by mutableStateOf(true)
        private var expandedState by mutableStateOf(false)
        override val expandedCandidates: Boolean get() = expandedState
        override var selectorOpen by mutableStateOf(false)
        override var actionMenu by mutableStateOf<ImeActionMenuState?>(null)
        override var outsidePressSerial by mutableStateOf(0L)
        override var interactionError by mutableStateOf<String?>(null)

        val regions = LinkedHashMap<Any, Rect>()
        val tappedSyms = mutableListOf<Int>()
        val keyEvents = mutableListOf<Pair<Int, Boolean>>()
        val commits = mutableListOf<String>()
        val operations = mutableListOf<TargetInputMethodOperation>()
        var hideCalls = 0
        private val seq = AtomicLong()

        override fun updateHitRegion(id: Any, bounds: Rect?) {
            if (bounds == null) regions.remove(id) else regions[id] = bounds
        }

        override fun beginGesture(): ImeGesture? =
            stateFlow.value.target?.let { ImeGesture(it, seq.incrementAndGet()) }

        override fun isCurrent(gesture: ImeGesture): Boolean = stateFlow.value.target == gesture.target

        override suspend fun execute(command: InputMethodCommand): InputMethodResult = InputMethodResult.Success()

        override fun key(gesture: ImeGesture, keysym: Int, states: UInt, down: Boolean): Job {
            keyEvents += keysym to down
            return completedJob()
        }

        override fun tap(gesture: ImeGesture, keysym: Int, states: UInt): Job {
            tappedSyms += keysym
            return completedJob()
        }

        override fun commit(gesture: ImeGesture, text: String): Job {
            commits += text
            return completedJob()
        }

        override fun targetCommand(gesture: ImeGesture, operation: TargetInputMethodOperation): Job {
            operations += operation
            return completedJob()
        }

        override fun activateNamedStatus(gesture: ImeGesture, icon: String) {}
        override fun setExpandedCandidates(expanded: Boolean) {
            expandedState = expanded
        }

        override fun openSelector() {
            selectorOpen = true
        }

        override fun dismissSelector() {
            selectorOpen = false
        }

        override fun showActionMenu(menu: ImeActionMenuState?) {
            actionMenu = menu
        }

        override fun selectInputMethod(id: String) {}
        override fun nextInputMethod() {}
        override fun hidePanel() {
            hideCalls++
            panelVisible = false
        }

        private fun completedJob(): CompletableJob = Job().apply { complete() }
    }

    private val target = InputTargetToken(contextId = 1, focusGeneration = 1)

    @Test
    fun desktopCandidatePopupShowsPreeditHidesSinglePageArrowsSupportsWheelAndVerticalLayout() {
        val controller = FakeImeController(
            InputMethodUiState(
                target = target,
                preedit = InputPreedit("ni hao", cursorBeginBytes = 6, cursorEndBytes = 6),
                candidates = InputCandidates(
                    candidateRevision = 5,
                    mode = CandidateMode.Paged,
                    items = listOf(
                        InputCandidate("1.", "你好", "", true, 0),
                        InputCandidate("2.", "拟好", "", true, 1),
                    ),
                    cursorIndex = 0,
                    hasPrev = false,
                    hasNext = false,
                    total = 2,
                    layoutHint = "horizontal",
                    auxiliary = "",
                    tabs = emptyList(),
                ),
            ),
        )
        val scene = ImageComposeScene(800, 400) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    DesktopCandidatePopup(controller)
                }
            }
        }
        try {
            scene.frame()
            assertNotNull(scene.findTag(ImeTags.PreeditText), "Desktop popup must show active preedit")
            assertNull(scene.findTag(ImeTags.CandidatePrev), "Single-page candidates omit prev arrow")
            assertNull(scene.findTag(ImeTags.CandidateNext), "Single-page candidates omit next arrow")

            // Multi-page horizontal state exposes paging arrows and handles scroll-wheel paging.
            controller.stateFlow.value = controller.stateFlow.value.copy(
                candidates = controller.stateFlow.value.candidates!!.copy(
                    candidateRevision = 6,
                    hasNext = true,
                ),
            )
            scene.frame()
            assertNotNull(scene.findTag(ImeTags.CandidatePrev))
            assertNotNull(scene.findTag(ImeTags.CandidateNext))
            val item0 = assertNotNull(scene.findTag(ImeTags.candidate(0)))
            scene.sendPointerEvent(
                PointerEventType.Scroll,
                item0.boundsInRoot.center,
                scrollDelta = Offset(0f, 1f),
                type = PointerType.Mouse,
                timeMillis = timeMs,
            )
            scene.frame()
            assertEquals(
                TargetInputMethodOperation.PageCandidates(6, CandidateMode.Paged, +1),
                controller.operations.lastOrNull(),
            )

            // Vertical layoutHint stacks candidate items top-to-bottom.
            controller.stateFlow.value = controller.stateFlow.value.copy(
                candidates = controller.stateFlow.value.candidates!!.copy(
                    candidateRevision = 7,
                    layoutHint = "vertical",
                ),
            )
            scene.frame()
            val v0 = assertNotNull(scene.findTag(ImeTags.candidate(0))).boundsInRoot
            val v1 = assertNotNull(scene.findTag(ImeTags.candidate(1))).boundsInRoot
            assertTrue(v1.top >= v0.bottom - 1f, "Vertical layoutHint must stack items ($v0 vs $v1)")
        } finally {
            scene.close()
        }
    }

    @Test
    fun oskSwitchesBetweenIdleToolbarCandidateStripAndExpandedActionRail() {
        val controller = FakeImeController(
            InputMethodUiState(
                target = target,
                currentInputMethod = InputMethodInfo("pinyin", "Pinyin"),
            ),
        )
        val output = Rect(0f, 0f, 900f, 600f)
        val panel = Rect(70f, 276f, 830f, 588f)
        val scene = ImageComposeScene(900, 600) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                OnScreenKeyboard(controller, panelBounds = panel, outputBounds = output)
            }
        }
        try {
            scene.frame()
            assertNotNull(scene.findTag(ImeTags.OskToolbar), "Idle OSK must display the quick toolbar")
            assertNull(scene.findTag(ImeTags.CandidatesExpand), "Idle OSK must not show disabled expand button")

            // Typing candidates swaps toolbar for smooth candidate bar without paging arrows.
            controller.stateFlow.value = controller.stateFlow.value.copy(
                preedit = InputPreedit("ni", 2, 2),
                candidates = InputCandidates(
                    candidateRevision = 1,
                    mode = CandidateMode.Paged,
                    items = listOf(InputCandidate("1.", "你", "", true, 0)),
                    cursorIndex = 0,
                    hasPrev = false,
                    hasNext = true,
                    total = 20,
                    layoutHint = "horizontal",
                    auxiliary = "",
                    tabs = listOf(InputCandidateTab(1, "单字", false)),
                ),
            )
            scene.frame()
            assertNull(scene.findTag(ImeTags.OskToolbar))
            assertNotNull(scene.findTag(ImeTags.candidate(0)))
            assertNotNull(scene.findTag(ImeTags.CandidatesExpand))
            assertNull(scene.findTag(ImeTags.CandidateNext), "Touch candidate bar must not show paging arrows")

            // Expanded bulk view renders filter tabs and right-hand Backspace/Return rail.
            controller.setExpandedCandidates(true)
            controller.stateFlow.value = controller.stateFlow.value.copy(
                candidates = controller.stateFlow.value.candidates!!.copy(mode = CandidateMode.Bulk),
            )
            scene.frame()
            assertNotNull(scene.findTag(ImeTags.candidateTab(1)))
            assertNotNull(scene.findTag(ImeTags.ExpandedBackspace))
            val ret = assertNotNull(scene.findTag(ImeTags.ExpandedReturn))
            scene.tap(ret.boundsInRoot.center)
            assertEquals(ReturnSym.sym, controller.tappedSyms.lastOrNull())
        } finally {
            scene.close()
        }
    }

    @Test
    fun oskDownwardSwipeTriggersAlternateDigitWithoutScrollConflict() {
        val controller = FakeImeController(
            InputMethodUiState(
                target = target,
                currentInputMethod = InputMethodInfo("keyboard-us", "English"),
            ),
        )
        val output = Rect(0f, 0f, 900f, 600f)
        val panel = Rect(70f, 276f, 830f, 588f)
        val scene = ImageComposeScene(900, 600) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                OnScreenKeyboard(controller, panelBounds = panel, outputBounds = output)
            }
        }
        try {
            scene.frame()
            val qKey = assertNotNull(scene.findTag(ImeTags.letterKey("q")))
            val start = qKey.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, type = PointerType.Touch, timeMillis = timeMs)
            scene.frame()
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(0f, 14f), type = PointerType.Touch, timeMillis = timeMs)
            scene.frame()
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(0f, 30f), type = PointerType.Touch, timeMillis = timeMs)
            scene.frame()
            scene.sendPointerEvent(PointerEventType.Release, start + Offset(0f, 30f), type = PointerType.Touch, timeMillis = timeMs)
            scene.frame()
            assertEquals(listOf('1'.code), controller.tappedSyms, "Swiping down on Q must emit its alternate digit 1")
        } finally {
            scene.close()
        }
    }

    @Test
    fun pickerCommitsRecordRecentsAndExposesWorkingBackspace() {
        val controller = FakeImeController(
            InputMethodUiState(
                target = target,
                currentInputMethod = InputMethodInfo("keyboard-us", "English"),
            ),
        )
        val output = Rect(0f, 0f, 900f, 600f)
        val panel = Rect(70f, 276f, 830f, 588f)
        val scene = ImageComposeScene(900, 600) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                OnScreenKeyboard(controller, panelBounds = panel, outputBounds = output)
            }
        }
        try {
            scene.frame()
            // Open Symbol picker via the ?123 layout switch key.
            val switchKey = assertNotNull(scene.findTag(ImeTags.KeyLayout))
            scene.tap(switchKey.boundsInRoot.center)
            assertNotNull(scene.findTag(ImeTags.PickerSymbol))
            assertNull(scene.findTag(ImeTags.OskToolbar), "Picker hides the empty toolbar row to maximize grid height")
            assertNull(scene.findTag(ImeTags.PickerCategoryRecent), "Recent tab stays hidden before any pick")

            val firstSymbol = assertNotNull(scene.findTag(ImeTags.pickerItem(0)))
            scene.tap(firstSymbol.boundsInRoot.center)
            assertEquals(listOf("1"), controller.commits)
            assertNotNull(scene.findTag(ImeTags.PickerCategoryRecent), "Picked item creates Recent tab")

            val backspace = assertNotNull(scene.findTag(ImeTags.KeyBackspace))
            scene.tap(backspace.boundsInRoot.center)
            assertTrue(
                controller.keyEvents.contains(BackspaceSym.sym to true) &&
                    controller.keyEvents.contains(BackspaceSym.sym to false),
                "Picker bottom bar Backspace must dispatch virtual key press/release",
            )
        } finally {
            scene.close()
        }
    }
}

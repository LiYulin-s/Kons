package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.shell.inputmethod.InputMethodOwner
import uk.yurin.kons.shell.inputmethod.InputMethodPresentation
import uk.yurin.kons.shell.inputmethod.imePresentation

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class InputMethodPresentationTest {
    private var time = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        time += 16
        render(time * 1_000_000).close()
    }

    private val token = InputTargetToken(contextId = 7, focusGeneration = 3)
    private val output = Rect(0f, 0f, 1920f, 1080f)
    private val secondOutput = Rect(1920f, 0f, 3840f, 1080f)

    // ---------------------------------------------------------------- output + panel geometry

    @Test
    fun noOutputsYieldsNoPanelAndNoOutput() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = emptyList(),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(10f, 10f, 11f, 30f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertNull(presentation.outputBounds)
        assertNull(presentation.panelBounds)
        assertNull(presentation.candidateBounds(IntSize(120, 40)))
    }

    @Test
    fun caretSelectsTheOwningOutputAndCentersThePanel() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = listOf(output, secondOutput),
            pointer = Offset(10f, 10f), // inside the first output; the caret wins
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(2000f, 100f, 2002f, 124f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(secondOutput, presentation.outputBounds)
        val panel = presentation.panelBounds!!
        assertEquals(760f, panel.width)
        assertEquals(312f, panel.height)
        assertEquals(1920f + (1920f - 760f) / 2f, panel.left)
        assertEquals(1080f - 12f, panel.bottom)
    }

    @Test
    fun panelShrinksToTheSmallOutputReserve() {
        val presentation = InputMethodPresentation()
        val small = Rect(0f, 0f, 400f, 300f)
        presentation.update(
            outputs = listOf(small),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(10f, 10f, 11f, 30f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        val panel = presentation.panelBounds!!
        assertEquals(400f, panel.width)
        // min(360, max(256, 300/3)) capped by max(0, 300 - 64)
        assertEquals(236f, panel.height)
        assertEquals(64f, panel.top)
        assertEquals(300f, panel.bottom)
    }

    @Test
    fun outputTooShortForTheReserveHidesThePanel() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = listOf(Rect(0f, 0f, 400f, 50f)),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(10f, 10f, 11f, 30f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(Rect(0f, 0f, 400f, 50f), presentation.outputBounds)
        assertNull(presentation.panelBounds)
    }

    @Test
    fun disappearingOutputReselectsThroughTheSamePriority() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = listOf(output, secondOutput),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(2000f, 100f, 2002f, 124f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(secondOutput, presentation.outputBounds)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(2000f, 100f, 2002f, 124f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(output, presentation.outputBounds)
        assertEquals(output.bottom - 12f, presentation.panelBounds!!.bottom)
    }

    @Test
    fun targetBoundsOutrankPointerAndPointerOutranksFirst() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = listOf(output, secondOutput),
            pointer = Offset(2000f, 500f),
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = null,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(secondOutput, presentation.outputBounds)
        presentation.update(
            outputs = listOf(output, secondOutput),
            pointer = Offset(2000f, 500f),
            target = token,
            nativeOwner = null,
            targetBounds = Rect(50f, 60f, 300f, 400f),
            caret = null,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(output, presentation.outputBounds, "target bounds outrank the pointer")
    }

    // ---------------------------------------------------------------- candidate popup clamping

    @Test
    fun candidateSitsBelowTheCaretWithTheInset() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(500f, 300f, 502f, 320f),
            panelRequested = false,
            dragging = false,
            density = 1f,
        )
        val bounds = presentation.candidateBounds(IntSize(200, 100))!!
        assertEquals(Rect(500f, 328f, 700f, 428f), bounds)
    }

    @Test
    fun candidateMovesAboveTheCaretWhenBelowOverflows() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(500f, 1000f, 502f, 1020f),
            panelRequested = false,
            dragging = false,
            density = 1f,
        )
        val bounds = presentation.candidateBounds(IntSize(200, 100))!!
        assertEquals(Rect(500f, 892f, 700f, 992f), bounds)
    }

    @Test
    fun candidateClampsToTheOutputAndFallsBackToTargetBounds() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.NotificationShade
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(1900f, 40f, 2100f, 300f))
        presentation.ownerFocusChanged(owner, true)
        presentation.update(
            outputs = listOf(output, secondOutput),
            pointer = Offset(10f, 10f),
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = null,
            panelRequested = false,
            dragging = false,
            density = 1f,
        )
        assertEquals(secondOutput, presentation.outputBounds, "registered bounds claim the second output")
        val bounds = presentation.candidateBounds(IntSize(200, 100))!!
        // Anchored on the owner's real bounds, clamped inside the output's 8dp margin.
        assertEquals(Rect(1928f, 308f, 2128f, 408f), bounds)
    }

    @Test
    fun candidateWithoutCaretOrBoundsCannotBePlaced() {
        val presentation = InputMethodPresentation()
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = null,
            panelRequested = false,
            dragging = false,
            density = 1f,
        )
        assertNull(presentation.candidateBounds(IntSize(200, 100)))
    }

    // ---------------------------------------------------------------- avoidance

    @Test
    fun occludedCaretRaisesOnlyTheActiveOwner() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Portal("request-1")
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(300f, 200f, 900f, 700f))
        presentation.ownerFocusChanged(owner, true)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(700f, 960f, 702f, 980f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(owner, presentation.activeOwner)
        // panel.top = 1080 - 12 - 312 = 756; dy = 756 - 8 - 980 = -232
        assertEquals(756f - 8f - 980f, presentation.activeOffsetY)
        // The reported caret follows the rendered position.
        assertEquals(980f + presentation.activeOffsetY, presentation.caret!!.bottom)
    }

    @Test
    fun offsetNeverAccumulatesFromTheAlreadyTranslatedCaret() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Portal("request-1")
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(300f, 200f, 900f, 700f))
        presentation.ownerFocusChanged(owner, true)
        val baseline = Rect(700f, 960f, 702f, 980f)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = baseline,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        val dy = presentation.activeOffsetY
        assertTrue(dy < 0f)
        // The layout places the desired offset; the next caret sample is then
        // produced under that rendered transform.
        presentation.ownerPlaced(owner, dy)
        // The client caret now renders at the moved position; feeding that
        // reported position back must produce the same offset, never a second.
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = baseline.translate(0f, dy),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(dy, presentation.activeOffsetY)
        assertEquals(baseline.bottom + dy, presentation.caret!!.bottom)
    }

    @Test
    fun repeatedInputsAndOwnerCallbacksKeepTheUnrenderedBaseline() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Portal("request-1")
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(300f, 200f, 900f, 700f))
        presentation.ownerFocusChanged(owner, true)
        val baseline = Rect(700f, 960f, 702f, 980f)
        fun update(caret: Rect = baseline) = presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = caret,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        update()
        val dy = presentation.activeOffsetY
        assertTrue(dy < 0f)
        // The requested offset has not been rendered yet and the client still
        // reports the unmoved caret: identical updates and registry callbacks
        // must not subtract a transform that was never on screen.
        update()
        presentation.ownerBoundsChanged(owner, Rect(300f, 200f, 900f, 701f))
        presentation.ownerFocusChanged(owner, false)
        presentation.ownerFocusChanged(owner, true)
        assertEquals(dy, presentation.activeOffsetY)
        assertEquals(baseline.bottom + dy, presentation.caret!!.bottom)
        // Once the offset is placed and the moved caret arrives, the baseline
        // re-derives exactly once.
        presentation.ownerPlaced(owner, dy)
        update(caret = baseline.translate(0f, dy))
        assertEquals(dy, presentation.activeOffsetY)
        update(caret = baseline.translate(0f, dy))
        assertEquals(dy, presentation.activeOffsetY)
    }

    @Test
    fun clampKeepsTheCaretInsideTheOffsetReach() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Portal("request-1")
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(300f, 200f, 900f, 700f))
        presentation.ownerFocusChanged(owner, true)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(700f, 1070f, 702f, 1080f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(-(312f + 12f + 8f), presentation.activeOffsetY)
    }

    @Test
    fun caretWithoutHorizontalOverlapDoesNotMoveTheOwner() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Portal("request-1")
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(300f, 200f, 900f, 700f))
        presentation.ownerFocusChanged(owner, true)
        // Panel spans 480..1440 on this output; the caret is fully to its right.
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(1700f, 960f, 1702f, 980f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(0f, presentation.activeOffsetY)
    }

    @Test
    fun unoccludedCaretDoesNotMoveTheOwner() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Portal("request-1")
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(300f, 200f, 900f, 700f))
        presentation.ownerFocusChanged(owner, true)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = Rect(500f, 500f, 502f, 560f),
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(0f, presentation.activeOffsetY)
    }

    @Test
    fun draggingFocusLossAndHideAllClearTheOffset() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.NotificationShade
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(800f, 100f, 1300f, 1000f))
        presentation.ownerFocusChanged(owner, true)
        val caret = Rect(1000f, 960f, 1002f, 980f)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = caret,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertTrue(presentation.activeOffsetY < 0f)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = caret,
            panelRequested = true,
            dragging = true,
            density = 1f,
        )
        assertEquals(0f, presentation.activeOffsetY)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = caret,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertTrue(presentation.activeOffsetY < 0f)
        presentation.ownerFocusChanged(owner, false)
        assertNull(presentation.activeOwner)
        assertEquals(0f, presentation.activeOffsetY)
        presentation.ownerFocusChanged(owner, true)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = caret,
            panelRequested = false,
            dragging = false,
            density = 1f,
        )
        assertEquals(0f, presentation.activeOffsetY)
    }

    @Test
    fun detachedOrDestroyedOwnerReleasesTheOffset() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.NotificationShade
        presentation.ownerAttached(owner)
        presentation.ownerBoundsChanged(owner, Rect(800f, 100f, 1300f, 1000f))
        presentation.ownerFocusChanged(owner, true)
        val caret = Rect(1000f, 960f, 1002f, 980f)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = caret,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertTrue(presentation.activeOffsetY < 0f)
        presentation.ownerDetached(owner)
        assertNull(presentation.activeOwner)
        assertEquals(0f, presentation.activeOffsetY)
    }

    @Test
    fun nativeOwnerWinsAndUnregisteredOwnerStaysPut() {
        val presentation = InputMethodPresentation()
        val slot = Any() // stands in for a SlotId
        val shade = InputMethodOwner.NotificationShade
        presentation.ownerAttached(shade)
        presentation.ownerFocusChanged(shade, true)
        presentation.ownerAttached(slot)
        val caret = Rect(700f, 960f, 702f, 980f)
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = slot,
            targetBounds = null,
            caret = caret,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(slot, presentation.activeOwner)
        assertTrue(presentation.offsetY(slot) < 0f, "the slot, not the shade, is translated")
        assertEquals(0f, presentation.offsetY(shade))
        // An unregistered native owner resolves to nothing rather than falling back.
        val stray = Any()
        presentation.update(
            outputs = listOf(output),
            pointer = Offset.Zero,
            target = token,
            nativeOwner = stray,
            targetBounds = null,
            caret = caret,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertNull(presentation.activeOwner)
        assertEquals(0f, presentation.activeOffsetY)
    }

    @Test
    fun ownerBoundsRefreshRecomputesWithoutANewCaret() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Portal("request-2")
        presentation.ownerAttached(owner)
        presentation.ownerFocusChanged(owner, true)
        presentation.update(
            outputs = listOf(output, secondOutput),
            pointer = Offset(10f, 10f),
            target = token,
            nativeOwner = null,
            targetBounds = null,
            caret = null,
            panelRequested = true,
            dragging = false,
            density = 1f,
        )
        assertEquals(output, presentation.outputBounds)
        // Only the registered bounds move: the next output claim must happen
        // without another update() call.
        presentation.ownerBoundsChanged(owner, Rect(2000f, 100f, 2600f, 700f))
        assertEquals(secondOutput, presentation.outputBounds)
    }

    // ---------------------------------------------------------------- modifier placement

    @Test
    fun imePresentationTranslatesPlacementAndRestoresTheBaseline() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Applet("clock")
        var innerTop = Float.NaN
        val scene = ImageComposeScene(800, 600) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.size(300.dp).imePresentation(presentation, owner)) {
                    Box(
                        Modifier.fillMaxSize().onGloballyPositioned {
                            innerTop = it.positionInRoot().y
                        },
                    )
                }
            }
        }
        try {
            scene.frame()
            assertEquals(0f, innerTop)
            val caret = Rect(100f, 560f, 101f, 580f)
            fun update(caret: Rect, panelRequested: Boolean) = presentation.update(
                outputs = listOf(Rect(0f, 0f, 800f, 600f)),
                pointer = Offset.Zero,
                target = token,
                nativeOwner = owner,
                targetBounds = null,
                caret = caret,
                panelRequested = panelRequested,
                dragging = false,
                density = 1f,
            )
            update(caret, panelRequested = true)
            scene.frame()
            val expected = 600f - 12f - 248f - 8f - 580f // panel.top - gap - caret.bottom
            assertTrue(abs(innerTop - expected) <= 1f, "translated to $innerTop, expected $expected")
            // Feeding the now-translated reported caret back must not accumulate.
            update(caret.translate(0f, presentation.activeOffsetY), panelRequested = true)
            scene.frame()
            assertTrue(abs(innerTop - expected) <= 1f, "re-fed translated caret must not accumulate")
            update(caret, panelRequested = false)
            scene.frame()
            assertEquals(0f, innerTop, "hiding the panel restores the baseline")
        } finally {
            scene.close()
        }
    }

    @Test
    fun imePresentationLandsRootDyThroughAScaledAncestor() {
        val presentation = InputMethodPresentation()
        val owner = InputMethodOwner.Applet("clock")
        var innerTop = Float.NaN
        val scene = ImageComposeScene(800, 600) {
            Box(Modifier.fillMaxSize()) {
                // Mirrors slotAppearance's graphicsLayer: the owner subtree
                // draws at half size, so a raw placement dy only reaches
                // dy * 0.5 in root coordinates.
                Box(
                    Modifier.size(300.dp).graphicsLayer {
                        scaleX = 0.5f
                        scaleY = 0.5f
                        transformOrigin = TransformOrigin(0f, 0f)
                    }.imePresentation(presentation, owner),
                ) {
                    Box(
                        Modifier.fillMaxSize().onGloballyPositioned {
                            innerTop = it.positionInRoot().y
                        },
                    )
                }
            }
        }
        try {
            scene.frame()
            assertEquals(0f, innerTop)
            presentation.update(
                outputs = listOf(Rect(0f, 0f, 800f, 600f)),
                pointer = Offset.Zero,
                target = token,
                nativeOwner = owner,
                targetBounds = null,
                caret = Rect(100f, 560f, 101f, 580f),
                panelRequested = true,
                dragging = false,
                density = 1f,
            )
            scene.frame()
            val expected = 600f - 12f - 248f - 8f - 580f
            assertTrue(
                abs(innerTop - expected) <= 1.5f,
                "root-space delta must be $expected, got $innerTop",
            )
        } finally {
            scene.close()
        }
    }
}

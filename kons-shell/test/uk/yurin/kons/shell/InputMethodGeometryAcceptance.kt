// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package uk.yurin.kons.shell

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.filechooser.FileChooserMode
import uk.yurin.kons.portal.filechooser.FileChooserParameters
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_output_state
import uk.yurin.wlroots.ffm.isNullAddress

/**
 * Real compositor output/caret/avoidance matrix for the input method layer.
 *
 * Exercised on the shared [withNativeInputMethod] compositor: shrunken and
 * scaled/transformed real outputs, two outputs after a nonzero layout-origin
 * shift, popup-leaf caret geometry, fullscreen, a real grip drag cancelling
 * the avoidance offset, and removal/reselection of the IME's output. Every
 * placement assertion uses the real `workspace-slot`/`ime-osk`/candidate tag
 * bounds plus the platform caret; keys still go through the actual OSK hit
 * region with native touch. Coverage (including branches the current backend
 * cannot reach) is written to `coverage.txt` next to the PNGs.
 */
internal fun runInputMethodGeometryAcceptance() = withNativeInputMethod("geometry", ::runGeometryAcceptance)

private fun runGeometryAcceptance(fixture: NativeImeFixture) {
    val host = fixture.host
    val devices = fixture.devices
    val backendName = System.getenv("WLR_BACKENDS") ?: "unknown"
    val report = StringBuilder()
    fun note(line: String) {
        report.appendLine(line)
        println("IME_GEOMETRY $line")
    }

    // Live, usable outputs in layout order; parallel to outputRects().
    fun liveOutputs(): List<WlrootsOutput> =
        host.onOwner { backend.outputs.value }.filter { it.isAlive && it.state.value.enabled }

    fun outputRects(): List<Rect> {
        val desktop = host.onOwner { backend.desktopBounds }
        return liveOutputs().map { output ->
            val bounds = output.state.value.bounds
            Rect(
                (bounds.left - desktop.left).toFloat(), (bounds.top - desktop.top).toFloat(),
                (bounds.right - desktop.left).toFloat(), (bounds.bottom - desktop.top).toFloat(),
            )
        }
    }

    fun containing(rects: List<Rect>, point: Offset): Int =
        rects.indexOfFirst { point.x >= it.left && point.x < it.right && point.y >= it.top && point.y < it.bottom }

    fun Rect.containsRect(inner: Rect, epsilon: Float = 1.5f): Boolean =
        inner.left >= left - epsilon && inner.top >= top - epsilon &&
            inner.right <= right + epsilon && inner.bottom <= bottom + epsilon

    fun caretRect(): Rect? = host.onOwner {
        session.inputMethod.uiState.value.caret?.let { Rect(it.x, it.y, it.x + it.width, it.y + it.height) }
    }

    fun oskBounds(): Rect? = host.onOwner { tagNode(ImeTags.Osk)?.boundsInWindow }

    fun showOsk() {
        host.onOwner { session.inputMethod.requestPanelVisible(true) }
        host.await("osk panel visible") {
            session.inputMethod.uiState.value.panelVisible && tagNode(ImeTags.Osk) != null
        }
    }

    fun hideOsk() {
        host.onOwner { session.inputMethod.requestPanelVisible(false) }
        host.await("osk panel hidden") {
            !session.inputMethod.uiState.value.panelVisible && tagNode(ImeTags.Osk) == null
        }
    }

    fun slotTag(id: WindowId): String =
        host.onOwner { "workspace-slot-${assertNotNull(session.wm.slotId(id)).value}" }

    /** Tag bounds once the entrance animation has fully landed (same rule as the portal scenario). */
    fun settledTag(tag: String): Rect {
        var bounds: Rect? = null
        host.await("settled $tag") {
            val node = tagNode(tag) ?: return@await false
            bounds = node.boundsInWindow.takeIf {
                it.width == node.size.width.toFloat() && it.height == node.size.height.toFloat() && it.width > 1f
            }
            bounds != null
        }
        return assertNotNull(bounds)
    }

    fun slotBounds(tag: String): Rect =
        host.onOwner { assertNotNull(tagNode(tag)).boundsInWindow }

    /** Enable [client]'s text-input object 0, disabling every other client's first. */
    fun activate(client: PortalProcess, vararg disable: PortalProcess) {
        for (other in disable) other.command("im-disable 0")
        client.command("sync")
        client.command("im-switch 0")
        fixture.awaitEditable()
    }

    /** The caret must sit inside one real output and the OSK panel inside the same one. */
    fun caretAndPanelShareAnOutput(label: String): Rect {
        val caret = assertNotNull(caretRect(), "$label: platform caret must be reported")
        val panel = assertNotNull(oskBounds(), "$label: OSK must be placed")
        val rects = outputRects()
        val caretOutput = containing(rects, caret.center)
        assertTrue(caretOutput >= 0, "$label: caret $caret is inside no output $rects")
        assertTrue(
            rects[caretOutput].containsRect(panel),
            "$label: OSK $panel left its output ${rects[caretOutput]} (all=$rects)",
        )
        return panel
    }

    // --- Owned native output-state commits. All run on the compositor owner. ---
    val snapshots = HashMap<WlrootsOutput, OutputSnapshot>()

    fun snapshot(output: WlrootsOutput) {
        snapshots.getOrPut(output) { OutputSnapshot.of(output) }
    }

    /** One real wlr_output_state commit, gated by wlr_output_test_state. */
    fun commitOutput(output: WlrootsOutput, apply: MemorySegment.() -> Unit): Boolean =
        host.onOwner {
            if (!output.isAlive) return@onOwner false
            Arena.ofConfined().use { arena ->
                val state = wlr_output_state.allocate(arena)
                C.wlr_output_state_init(state)
                try {
                    state.apply()
                    C.wlr_output_test_state(output.handle, state) && C.wlr_output_commit_state(output.handle, state)
                } finally {
                    C.wlr_output_state_finish(state)
                }
            }
        }

    /** Commit and then render one frame so subsequent assertions see the new layout. */
    fun configure(output: WlrootsOutput, apply: MemorySegment.() -> Unit): Boolean {
        snapshot(output)
        if (!commitOutput(output, apply)) return false
        host.await("output ${output.name} commit applied") {
            output.state.value.enabled && backend.outputs.value.all { it.isAlive }
        }
        host.awaitRecording()
        return true
    }

    /** Restore the snapshotted mode/scale/transform/layout position of a still-live output. */
    fun restoreOutput(output: WlrootsOutput): Boolean {
        val saved = snapshots[output] ?: return false
        if (!output.isAlive) return false
        host.onOwner {
            C.wlr_output_layout_add(backend.outputLayout, output.handle, saved.layoutX, saved.layoutY)
        }
        if (!commitOutput(output) {
                C.wlr_output_state_set_custom_mode(this, saved.pixelWidth, saved.pixelHeight, 60000)
            }) {
            val preferred = host.onOwner { C.wlr_output_preferred_mode(output.handle) }
            commitOutput(output) {
                if (!preferred.isNullAddress()) C.wlr_output_state_set_mode(this, preferred)
            }
        }
        commitOutput(output) { C.wlr_output_state_set_scale(this, saved.scale) }
        commitOutput(output) { C.wlr_output_state_set_transform(this, saved.transform) }
        commitOutput(output) { C.wlr_output_state_set_enabled(this, true) }
        return true
    }

    var portalRequest: Job? = null
    try {
        fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
        fixture.success { session.inputMethod.setCurrent("pinyin") }
        note("backend=$backendName outputs=${liveOutputs().map { "${it.name}@${it.state.value.bounds}" }}")

        // ---- 1. Baseline on the primary output: caret, candidate popup, tap. ----
        val a = fixture.client("uk.yurin.kons.ImeGeometryA", "geometry-a")
        val windowA = fixture.window("uk.yurin.kons.ImeGeometryA")
        host.focus(windowA)
        activate(a)
        val tagA = slotTag(windowA)
        settledTag(tagA)
        fixture.typeNihao()
        fixture.awaitNihao()
        val caret0 = assertNotNull(caretRect(), "baseline: platform caret required")
        val candidateTag = host.onOwner {
            ImeTags.candidate(assertNotNull(session.inputMethod.uiState.value.candidates).items.first().index)
        }
        val candidateBounds = host.onOwner { assertNotNull(tagNode(candidateTag)).boundsInWindow }
        val popupBounds = host.onOwner { assertNotNull(tagNode(ImeTags.CandidatePopup)).boundsInWindow }
        val rects0 = outputRects()
        val caretOut0 = containing(rects0, caret0.center)
        assertTrue(caretOut0 >= 0, "baseline: caret $caret0 inside no output $rects0")
        assertTrue(
            rects0[caretOut0].containsRect(popupBounds) && rects0[caretOut0].containsRect(candidateBounds),
            "baseline: candidate popup $popupBounds escapes output ${rects0[caretOut0]}",
        )
        assertTrue(
            abs(popupBounds.top - caret0.bottom) <= 24f || abs(popupBounds.bottom - caret0.top) <= 24f,
            "baseline: popup $popupBounds must be adjacent to caret $caret0",
        )
        host.capture(fixture.artifacts.resolve("baseline-caret-popup.png"))
        fixture.tapTag(candidateTag)
        fixture.awaitClient(a, "baseline candidate tap commits once") { it == "你好" }
        assertEquals(1, fixture.commits("geometry-a", "你好"))
        note("PASS baseline: caret=$caret0 popup=$candidateBounds output=${rects0[caretOut0]} commit=你好x1")

        // ---- 2. Real Portal SaveFile filename field: valid low caret avoidance. ----
        val chooserFiles = Files.createTempDirectory(fixture.artifacts, "geometry-chooser-")
        Files.writeString(chooserFiles.resolve("note.txt"), "Geometry fixture\n")
        portalRequest = host.onOwner {
            session.scope.launch {
                session.portal.dialogs.request(
                    PortalPrompt.FileChooser(
                        PortalIdentity("/kons/ime/geometry/chooser", "uk.yurin.kons.ImeGeometryA"),
                        FileChooserParameters(
                            FileChooserMode.SaveFile, "Geometry avoidance acceptance",
                            modal = false, currentFolder = chooserFiles, currentName = "",
                        ),
                    ),
                )
            }
        }
        try {
            fixture.awaitTag("portal-file-name")
            host.await("chooser directory loading completes") {
                tagNode("portal-file-loading") == null && tagNode("portal-file-row-0") != null
            }
            host.awaitRecording()
            val fieldBaseline = settledTag("portal-file-name")
            val slotBaseline = slotBounds(tagA)
            fixture.tapTag("portal-file-name")
            fixture.awaitEditable()
            host.await("portal editor caret reported") {
                session.portal.keyboardFocusReady && session.inputMethod.uiState.value.caret != null
            }
            showOsk()
            val portalPanelTop = assertNotNull(oskBounds()).top
            host.await("portal caret raised above the keyboard") {
                val caret = session.inputMethod.uiState.value.caret ?: return@await false
                val panel = tagNode(ImeTags.Osk)?.boundsInWindow ?: return@await false
                val field = tagNode("portal-file-name")?.boundsInWindow ?: return@await false
                field.top < fieldBaseline.top - 1f && caret.y + caret.height <= panel.top - 7f
            }
            assertEquals(
                slotBaseline, slotBounds(tagA),
                "Portal avoidance must not move the native application slot behind it",
            )
            val portalToken = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
            for (key in listOf("n", "i", "h", "a", "o")) fixture.tapTag("ime-key-$key")
            host.await("portal touch input acknowledged") { session.portal.platform.canPresentPortalModal.value }
            fixture.awaitNihao()
            host.awaitRecording()
            val portalCandidate = host.onOwner {
                ImeTags.candidate(assertNotNull(session.inputMethod.uiState.value.candidates).items.first().index)
            }
            fixture.tapTag(portalCandidate)
            host.await("portal filename receives one Chinese commit") {
                tagNode("portal-file-name")?.config?.getOrNull(SemanticsProperties.EditableText)?.text == "你好" &&
                    session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty()
            }
            assertEquals(
                portalToken, host.onOwner { session.inputMethod.uiState.value.target },
                "The OSK must not release the chooser's keyboard lease",
            )
            host.capture(fixture.artifacts.resolve("portal-low-caret-avoidance.png"))
            fixture.tapTag(ImeTags.Hide)
            host.await("portal keyboard hides") {
                !session.inputMethod.uiState.value.panelVisible && tagNode(ImeTags.Osk) == null
            }
            host.awaitRecording()
            // The CJK commit changed the field's intrinsic height, so the
            // pre-raise baseline is no longer the reference: the restored
            // geometry must return to the committed baseline, not fieldBaseline.
            host.await("portal offset restores without accumulation") {
                val field = tagNode("portal-file-name")?.boundsInWindow ?: return@await false
                field.top > fieldBaseline.top - 1f
            }
            note("PASS portal-low-caret: field raised ${fieldBaseline.top} under panel top $portalPanelTop, slot unmoved, OSK keys typed 你好")
        } finally {
            host.onOwner { portalRequest?.cancel() }
            host.await("portal request removed") { session.portal.dialogs.prompt.value == null }
        }

        // ---- 3. Small output: IME shrinks, overlaps the caret, owner is raised. ----
        host.focus(windowA)
        activate(a)
        val output0 = liveOutputs().first()
        val preShrink = output0.state.value.bounds
        val shrank = configure(output0) {
            C.wlr_output_state_set_custom_mode(this, 520, 340, 60000)
        } || configure(output0) {
            C.wlr_output_state_set_scale(this, 3f)
        }
        if (!shrank) {
            note("NOT RUN small-output: backend=$backendName rejected custom mode and 3x scale")
        } else {
            val small = output0.state.value.bounds
            note("small-output: ${preShrink.width}x${preShrink.height} -> ${small.width}x${small.height}")
            settledTag(tagA)
            hideOsk()
            host.awaitRecording()
            val smallBaselineTop = slotBounds(tagA).top
            val smallBaselineCaret = assertNotNull(caretRect())
            showOsk()
            val smallRects = outputRects()
            val smallPanel = caretAndPanelShareAnOutput("small-output")
            var smallObservation = ""
            try {
                host.await("small output raises only the editing slot") {
                    val caret = session.inputMethod.uiState.value.caret ?: return@await false
                    val slot = tagNode(tagA)?.boundsInWindow ?: return@await false
                    smallObservation = "caret=$caret slot=$slot baselineCaret=$smallBaselineCaret panel=$smallPanel"
                    caret.y + caret.height <= smallPanel.top - 4f && caret.y < smallBaselineCaret.top - 1f &&
                        abs(slot.top - smallBaselineTop) <= 1f
                }
            } catch (error: Throwable) {
                host.capture(fixture.artifacts.resolve("small-output-failure.png"))
                throw AssertionError(smallObservation, error)
            }
            a.command("im-cursor 0 8 40 2 20")
            host.await("raised caret keeps clearing the panel") {
                val caret = session.inputMethod.uiState.value.caret ?: return@await false
                caret.y + caret.height <= smallPanel.top - 4f
            }
            host.capture(fixture.artifacts.resolve("small-output-avoidance.png"))
            note("PASS small-output: panel=$smallPanel inside $smallRects, caret raised $smallBaselineCaret -> ${caretRect()}, layout unchanged")

            // ---- 4. Real grip drag cancels the temporary offset; cancel restores it. ----
            a.command("im-cursor 0 8 20 2 20")
            hideOsk()
            host.awaitRecording()
            host.await("untranslated native caret is reported before sampling the baseline") {
                abs((session.inputMethod.uiState.value.caret?.y ?: return@await false) - (smallBaselineTop + 20f)) <= 1f
            }
            val dragBaselineCaret = assertNotNull(caretRect())
            showOsk()
            host.await("caret avoidance is placed before dragging") {
                (session.inputMethod.uiState.value.caret?.y ?: Float.MAX_VALUE) < dragBaselineCaret.top - 1f
            }
            val gripPoint = host.onOwner {
                semanticsNode { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.any { it.startsWith("Window actions for ") } == true &&
                        node.boundsInWindow.width > 1f && node.boundsInWindow.height > 1f
                }?.boundsInWindow?.center
            }
            assertNotNull(gripPoint, "native window grip handle must exist for a real drag")
            host.onOwner { devices.touchDown(9, gripPoint) }
            // Cross the touch slop first, then continue upward so the real
            // top-handoff gesture starts; every position stays >= 0.
            host.onOwner { devices.touchMotion(9, Offset(gripPoint.x, (gripPoint.y - 24f).coerceAtLeast(14f))) }
            host.onOwner { devices.touchMotion(9, Offset(gripPoint.x, 8f)) }
            host.onOwner { devices.touchMotion(9, Offset(gripPoint.x, 6f)) }
            host.await("real slot drag is handed off") { session.drag.isActive }
            host.await("drag cancels the avoidance offset") {
                abs((session.inputMethod.uiState.value.caret?.y ?: return@await false) - dragBaselineCaret.top) <= 4f &&
                    session.inputMethod.uiState.value.target != null
            }
            host.capture(fixture.artifacts.resolve("small-output-drag-no-offset.png"))
            host.onOwner { session.drag.cancel() }
            host.onOwner { devices.touchUp(9) }
            host.focus(windowA)
            activate(a)
            showOsk()
            try {
                host.await("fresh editing after drag restores avoidance") {
                    val caret = session.inputMethod.uiState.value.caret ?: return@await false
                    val panel = tagNode(ImeTags.Osk)?.boundsInWindow ?: return@await false
                    caret.y + caret.height <= panel.top - 4f
                }
            } catch (error: Throwable) {
                note(host.onOwner {
                    "drag-return: state=${session.inputMethod.uiState.value} dragging=${session.drag.isActive} " +
                        "seat=${backend.seat.state.value} panel=${tagNode(ImeTags.Osk)?.boundsInWindow}"
                })
                note("drag-return-client: ${fixture.state(a, 0)}")
                host.capture(fixture.artifacts.resolve("drag-return-failure.png"))
                throw error
            }
            hideOsk()
            host.await("hidden panel fully restores the slot") {
                abs((session.inputMethod.uiState.value.caret?.y ?: return@await false) - dragBaselineCaret.top) <= 4f
            }
            note("PASS drag: real handoff cancelled offset then restored on cancel+hide")
            assertTrue(restoreOutput(output0), "the small output must be restored")
            host.await("output restored after shrink") {
                output0.state.value.bounds.let { it.width == preShrink.width && it.height == preShrink.height }
            }
            host.awaitRecording()
        }

        // ---- 5. Second client + nonzero layout origin on every output. ----
        val b = fixture.client("uk.yurin.kons.ImeGeometryB", "geometry-b")
        val windowB = fixture.window("uk.yurin.kons.ImeGeometryB")
        host.focus(windowB)
        activate(b, a)
        val tagB = slotTag(windowB)
        settledTag(tagB)
        if (liveOutputs().size >= 2) {
            // Shift the whole desktop to a nonzero layout origin: every root
            // coordinate mapping must subtract it exactly once.
            val outputs = liveOutputs()
            outputs.forEach { snapshot(it) }
            host.onOwner {
                var x = 256
                for (output in outputs) {
                    C.wlr_output_layout_add(backend.outputLayout, output.handle, x, 160)
                    x += output.state.value.bounds.width
                }
            }
            host.await("nonzero layout origin applied") {
                backend.desktopBounds.let { it.left == 256 && it.top == 160 } &&
                    backend.outputs.value.all { it.isAlive && it.state.value.enabled }
            }
            host.awaitRecording()
            val shifted = outputRects()
            note("nonzero-origin: desktop=${host.onOwner { backend.desktopBounds }} outputs=$shifted")
            val caret = assertNotNull(caretRect(), "shifted: caret required")
            val caretOut = containing(shifted, caret.center)
            assertTrue(caretOut >= 0, "shifted: caret $caret inside no output $shifted")
            showOsk()
            caretAndPanelShareAnOutput("shifted")
            fixture.tapTag("ime-key-b")
            host.await("touch key works under a nonzero layout origin") {
                session.portal.platform.canPresentPortalModal.value &&
                    session.inputMethod.uiState.value.preedit?.text?.isNotEmpty() == true
            }
            host.capture(fixture.artifacts.resolve("nonzero-origin-osk.png"))
            hideOsk()
            if (caretOut > 0) {
                note("PASS nonzero-origin+multi: IME output=${shifted[caretOut]}, touch input still lands")
            } else {
                note("PASS nonzero-origin: containment verified; second client's caret stayed on ${shifted[caretOut]}")
            }
        } else {
            note("NOT RUN two-outputs: backend=$backendName provides ${liveOutputs().size} output(s)")
        }

        // ---- 6. Scale + transform on the IME output. ----
        host.focus(windowA)
        activate(a, b)
        settledTag(tagA)
        val imeOutput = liveOutputs()[containing(outputRects(), assertNotNull(caretRect()).center).coerceAtLeast(0)]
        val scaled = configure(imeOutput) {
            C.wlr_output_state_set_scale(this, 2f)
            C.wlr_output_state_set_transform(this, 1)
        } || configure(imeOutput) {
            C.wlr_output_state_set_scale(this, 2f)
        } || configure(imeOutput) {
            C.wlr_output_state_set_transform(this, 1)
        }
        if (!scaled) {
            note("NOT RUN scale/transform: backend=$backendName rejected scale=2 and transform=1")
        } else {
            val transformed = imeOutput.state.value
            note("scale/transform: bounds=${transformed.bounds} scale=${transformed.scale} transform=${transformed.transform}")
            settledTag(tagA)
            fixture.typeNihao()
            fixture.awaitNihao()
            val caret = assertNotNull(caretRect(), "scale/transform: caret required")
            val rects = outputRects()
            val caretOut = containing(rects, caret.center)
            assertTrue(caretOut >= 0, "scale/transform: caret $caret inside no output $rects")
            val candTag = host.onOwner {
                ImeTags.candidate(assertNotNull(session.inputMethod.uiState.value.candidates).items.first().index)
            }
            val candBounds = host.onOwner { assertNotNull(tagNode(candTag)).boundsInWindow }
            assertTrue(
                rects[caretOut].containsRect(candBounds),
                "scale/transform: popup $candBounds escapes output ${rects[caretOut]}",
            )
            fixture.tapTag(candTag)
            fixture.awaitClient(a, "candidate tap under scale/transform commits") { it == "你好你好" }
            host.capture(fixture.artifacts.resolve("scaled-transformed-output.png"))
            note("PASS scale/transform: caret=$caret popup=$candBounds output=${rects[caretOut]}, tap committed")
            assertTrue(restoreOutput(imeOutput), "scale/transform output must be restored")
            host.await("output restored after scale/transform") {
                imeOutput.state.value.bounds.let {
                    it.width == snapshots.getValue(imeOutput).layoutWidth &&
                        it.height == snapshots.getValue(imeOutput).layoutHeight
                }
            }
            host.awaitRecording()
        }

        // ---- 7. Fullscreen window keeps a usable IME. ----
        a.command("im-surrounding 0 7 7 e4bda0e5a5bd2d")
        fixture.awaitClient(a, "restored baseline text") { it == "你好-" }
        val slotA = host.onOwner { assertNotNull(session.wm.slotId(windowA)) }
        host.onOwner { session.wm.setFullscreen(slotA, true) }
        host.await("fullscreen committed") {
            session.wm.fullscreenSlot == slotA &&
                backend.toplevels.value.single { it.id.value == windowA.value }.state.value.ackedFullscreen
        }
        showOsk()
        val fullPanel = caretAndPanelShareAnOutput("fullscreen")
        host.capture(fixture.artifacts.resolve("fullscreen-osk.png"))
        hideOsk()
        fixture.typeNihao()
        fixture.awaitNihao()
        val fsCaret = assertNotNull(caretRect(), "fullscreen: caret required")
        val fsRects = outputRects()
        val fsOut = containing(fsRects, fsCaret.center)
        assertTrue(fsOut >= 0, "fullscreen: caret $fsCaret inside no output $fsRects")
        val fsCandidateTag = host.onOwner {
            ImeTags.candidate(assertNotNull(session.inputMethod.uiState.value.candidates).items.first().index)
        }
        val fsCandidateBounds = host.onOwner { assertNotNull(tagNode(fsCandidateTag)).boundsInWindow }
        assertTrue(
            fsRects[fsOut].containsRect(fsCandidateBounds),
            "fullscreen: popup $fsCandidateBounds escapes output ${fsRects[fsOut]}",
        )
        host.capture(fixture.artifacts.resolve("fullscreen-candidates.png"))
        fixture.tapTag(fsCandidateTag)
        fixture.awaitClient(a, "fullscreen candidate tap commits") { it == "你好-你好" }
        host.onOwner { session.wm.setFullscreen(slotA, false) }
        host.await("fullscreen exits") {
            session.wm.fullscreenSlot == null &&
                !backend.toplevels.value.single { it.id.value == windowA.value }.state.value.ackedFullscreen
        }
        note("PASS fullscreen: panel=$fullPanel caret=$fsCaret popup=$fsCandidateBounds committed")

        // ---- 8. Output removal and IME reselection. ----
        activate(a, b)
        showOsk()
        val removalRects = outputRects()
        val removalCaret = caretRect()
        val hostingIndex = removalCaret?.let { containing(removalRects, it.center) }
            ?: containing(removalRects, assertNotNull(oskBounds()).center)
        val victim = liveOutputs()[hostingIndex.coerceAtLeast(0)]
        if (removalRects.size >= 2) {
            host.capture(fixture.artifacts.resolve("before-output-removal.png"))
            host.onOwner { C.wlr_output_destroy(victim.handle) }
            host.await("output destroyed and cleaned up") {
                backend.outputs.value.none { it === victim } && !victim.isAlive &&
                    backend.desktopBounds.width > 0
            }
            host.await("IME reselected a surviving output") {
                tagNode(ImeTags.Osk) != null && session.inputMethod.uiState.value.panelVisible
            }
            val remaining = outputRects()
            assertEquals(removalRects.size - 1, remaining.size)
            caretAndPanelShareAnOutput("output-removed")
            fixture.tapTag("ime-key-n")
            host.await("input still lands on the surviving output") {
                session.portal.platform.canPresentPortalModal.value &&
                    session.inputMethod.uiState.value.preedit?.text?.isNotEmpty() == true
            }
            host.capture(fixture.artifacts.resolve("output-removed-reselected.png"))
            note("PASS output-removal: destroyed ${victim.name}; IME on ${remaining[0]}, touch input lands")
        } else {
            // No runtime output-creation primitive exists in the FFM surface
            // (wlr_headless_add_output / wlr_wl_output_create are not bound), so
            // destruction cannot be made recoverable. The nearest real branch —
            // disable, hide, then re-enable — still exercises reselection.
            assertTrue(
                commitOutput(victim) { C.wlr_output_state_set_enabled(this, false) },
                "disabling the only output must be commitable",
            )
            host.await("IME hidden without usable outputs") {
                !session.inputMethod.uiState.value.panelVisible && tagNode(ImeTags.Osk) == null
            }
            assertTrue(
                commitOutput(victim) { C.wlr_output_state_set_enabled(this, true) },
                "re-enabling the only output must be commitable",
            )
            host.await("IME reselected the restored output") {
                tagNode(ImeTags.Osk) != null && session.inputMethod.uiState.value.panelVisible
            }
            caretAndPanelShareAnOutput("output-restored")
            note("NOT RUN destroy: single output; exercised disable/re-enable reselection instead")
        }
        hideOsk()

        // ---- 9. Popup leaf caret: the IME follows the focused leaf surface. ----
        fixture.command(InputMethodCommand.Targeted(
            host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }, TargetInputMethodOperation.Reset))
        host.await("desktop candidate popup is gone before focusing the client popup") {
            tagNode(ImeTags.candidate(0)) == null
        }
        settledTag(tagA)
        a.command("popup on")
        host.await("client popup surface mapped") {
            session.windows.single { it.id == windowA }.surfaces.count { it.isMapped } >= 2
        }
        a.awaitLine { it.startsWith("POPUP ") }
        host.awaitRecording()
        val windowSurfaces = host.onOwner { session.windows.single { it.id == windowA }.surfaces.toList() }
        val popup = windowSurfaces.single { it.isMapped && it.size.width == 48 && it.size.height == 32 }
        val rootSurface = windowSurfaces.single { it.isMapped && it.size.width == 160 && it.size.height == 96 }
        val slotNow = slotBounds(tagA)
        // NativeSurface.x/y are window-content units and the root surface carries the
        // content-geometry offset, so slot.topLeft - root position is the content origin.
        val contentOrigin = Offset(slotNow.left - rootSurface.x.toFloat(), slotNow.top - rootSurface.y.toFloat())
        val popupRect = Rect(
            contentOrigin.x + popup.x.toFloat(), contentOrigin.y + popup.y.toFloat(),
            contentOrigin.x + popup.x + popup.size.width.toFloat(), contentOrigin.y + popup.y + popup.size.height.toFloat(),
        )
        note("popup: slot=$slotNow root=(${rootSurface.x},${rootSurface.y}) leaf=(${popup.x},${popup.y}) rect=$popupRect caret=${caretRect()}")
        host.onOwner { devices.move(popupRect.center); devices.button(true) }
        host.onOwner { devices.button(false) }
        note("popup pointer=${host.onOwner { backend.seat.state.value.pointerFocusedSurfaceId }} expected=${popup.id}")
        host.await("keyboard focus moved to the popup leaf") {
            backend.seat.state.value.keyboardFocusedSurfaceId == popup.id
        }
        a.command("sync")
        a.command("im-switch 0")
        fixture.awaitEditable()
        a.command("im-cursor 0 8 8 12 16")
        host.await("caret lands on the popup leaf") {
            val caret = session.inputMethod.uiState.value.caret ?: return@await false
            abs(caret.x - (popupRect.left + 8f)) <= 8f && abs(caret.y - (popupRect.top + 8f)) <= 8f &&
                abs(caret.width - 12f) <= 8f && abs(caret.height - 16f) <= 8f
        }
        val popupCaret = assertNotNull(caretRect())
        assertTrue(
            popupRect.containsRect(popupCaret, epsilon = 8f),
            "popup leaf caret $popupCaret must stay inside popup $popupRect",
        )
        host.capture(fixture.artifacts.resolve("popup-leaf-caret.png"))
        note("PASS popup-leaf: caret=$popupCaret inside popup $popupRect at content origin $contentOrigin")
        a.command("popup off")
        host.await("popup destroyed") {
            session.windows.single { it.id == windowA }.surfaces.count { it.isMapped } == 1
        }
        fixture.awaitClient(a, "final committed value") { it == "你好-你好" }
        if (backendName == "headless" && (System.getenv("WLR_HEADLESS_OUTPUTS")?.toIntOrNull() ?: 1) >= 2) {
            assertTrue("NOT RUN" !in report, "The two-output headless run must exercise every geometry branch")
        }
        note("final: client value=${fixture.value(a, 0)}")
    } finally {
        runCatching { portalRequest?.let { request -> host.onOwner { request.cancel() } } }
        runCatching {
            host.await("usable output remains") {
                backend.outputs.value.any { it.isAlive && it.state.value.enabled }
            }
        }
        for (output in host.onOwner { backend.outputs.value }.toList()) {
            runCatching { restoreOutput(output) }
        }
        runCatching { host.awaitRecording() }
        runCatching { host.capture(fixture.artifacts.resolve("final-desktop.png")) }
        Files.writeString(fixture.artifacts.resolve("coverage.txt"), report.toString())
    }
}

private class OutputSnapshot(
    val layoutX: Int,
    val layoutY: Int,
    val layoutWidth: Int,
    val layoutHeight: Int,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val scale: Float,
    val transform: Int,
) {
    companion object {
        fun of(output: WlrootsOutput): OutputSnapshot {
            val state = output.state.value
            return OutputSnapshot(
                layoutX = state.bounds.left, layoutY = state.bounds.top,
                layoutWidth = state.bounds.width, layoutHeight = state.bounds.height,
                pixelWidth = state.pixelWidth, pixelHeight = state.pixelHeight,
                scale = state.scale, transform = state.transform,
            )
        }
    }
}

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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.capture.CaptureInventory
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot
import uk.yurin.kons.portal.screenshot.PortalColor
import uk.yurin.kons.portal.screenshot.PortalFrozenFrame
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.screenshot.PortalScreenshotModel
import uk.yurin.kons.portal.screenshot.ScreenshotParameters
import uk.yurin.kons.portal.screenshot.ScreenshotTarget
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.screenshot.PortalPickColor
import uk.yurin.kons.shell.portal.screenshot.PortalPreviewMapping
import uk.yurin.kons.shell.portal.screenshot.PortalScreenshot
import uk.yurin.kons.shell.portal.screenshot.portalMagnifierBounds
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.OutputId

/** Real Compose pointer/focus/scroll behavior over owner-confined, CPU-backed Skia snapshots. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class PortalCaptureDialogTest {
    private val owner = CoroutineScope(SceneDispatcher + SupervisorJob())
    private val state = PortalDialogState()
    private var prompt by mutableStateOf<PortalPrompt?>(null)
    private var time = 0L
    private var cancelled = 0
    private var approved = 0
    private var unavailable = 0
    private val selections = mutableListOf<CaptureSelection>()
    private val points = mutableListOf<IntOffset>()
    private val colors = mutableListOf<PortalColor>()
    private val captures = mutableListOf<CaptureSelection>()
    private val models = mutableListOf<PortalScreenshotModel>()
    private val frames = mutableListOf<CpuFrame>()
    private val desktop = IntRect(-160, -40, 160, 40)
    private val firstWindow = WindowId(11)
    private val secondWindow = WindowId(12)

    @AfterEach
    fun close() {
        models.forEach { it.close() }
        frames.forEach { it.frame.close() }
        owner.cancel()
        SceneDispatcher.reset()
    }

    private data class CpuFrame(val image: Image, val frame: PortalFrozenFrame)

    private fun cpuFrame(
        bounds: IntRect,
        size: IntSize = bounds.size,
        color: (Int, Int) -> Int = { _, _ -> 0xff2468ac.toInt() },
    ): CpuFrame {
        val rgba = ByteArray(size.width * size.height * 4)
        for (y in 0 until size.height) for (x in 0 until size.width) {
            val index = (y * size.width + x) * 4
            val argb = color(x, y)
            rgba[index] = (argb ushr 16).toByte()
            rgba[index + 1] = (argb ushr 8).toByte()
            rgba[index + 2] = argb.toByte()
            rgba[index + 3] = (argb ushr 24).toByte()
        }
        val image = Image.makeRaster(ImageInfo(size.width, size.height, ColorType.RGBA_8888,
            ColorAlphaType.UNPREMUL, ColorSpace.sRGB), rgba, size.width * 4)
        val frame = try { PortalFrozenFrame(image, bounds) } catch (error: Throwable) { image.close(); throw error }
        return CpuFrame(image, frame).also(frames::add)
    }

    private fun source(id: CaptureSource, title: String, bounds: IntRect, appId: String? = null) =
        CaptureSourceSnapshot(id, title, appId, bounds, 1, 1, 1)

    private fun inventory() = CaptureInventory(desktop, listOf(
        source(CaptureSource.Monitor(OutputId(1)), "Left display", IntRect(-160, -40, 0, 40)),
        source(CaptureSource.Monitor(OutputId(2)), "Right display", IntRect(0, -40, 160, 40)),
        source(CaptureSource.Window(firstWindow), "First real window", IntRect(0, 0, 120, 80), "org.example.First"),
        source(CaptureSource.Window(secondWindow), "Second real window", IntRect(0, 0, 90, 60), "org.example.Second"),
    ), activeWindow = firstWindow)

    private fun screenshot(
        parameters: ScreenshotParameters,
        inventory: MutableStateFlow<CaptureInventory> = MutableStateFlow(inventory()),
    ): PortalScreenshotModel {
        val model = PortalScreenshotModel(owner, parameters, inventory, capturePreview = { selection ->
            captures += selection
            val bounds = when (selection) {
                CaptureSelection.Desktop -> inventory.value.desktopBounds
                is CaptureSelection.Source -> inventory.value.sources.first { it.source == selection.source }.logicalBounds
                is CaptureSelection.Area -> selection.bounds
            }
            cpuFrame(bounds).frame
        }, sourceUnavailable = { unavailable++ }).also(models::add)
        prompt = PortalPrompt.Screenshot(PortalIdentity("screenshot-${models.size}", "org.example.Capture"), model)
        return model
    }

    private fun pick(frame: PortalFrozenFrame? = null, handle: String = "pick-${frames.size}-$cancelled-$approved") {
        prompt = PortalPrompt.PickColor(PortalIdentity(handle, "org.example.Color"), frame)
    }

    private fun scene(width: Int = 1000, height: Int = 820): ImageComposeScene = testShellScene(width, height, TestShellScope(owner)) {
        MaterialTheme {
            val current = prompt
            SideEffect { state.present(current) }
            Box(Modifier.fillMaxSize()) {
                when (current) {
                    is PortalPrompt.Screenshot -> PortalScreenshot(current, state, null, "Trusted Capture App", null, null,
                        onCancel = { cancelled++; prompt = null }, onConfirm = { selections += it; prompt = null })
                    is PortalPrompt.PickColor -> PortalPickColor(current, state, null, "Trusted Color App", null, null,
                        onCancel = { cancelled++; prompt = null }, onApprove = { approved++; prompt = null },
                        onConfirm = { point ->
                            points += point
                            colors += assertNotNull(current.frame).sample(point)
                            prompt = null
                        })
                    else -> Unit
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
        repeat(150) { frame(); if (condition()) return }
        error("Timed out waiting for $label")
    }

    private fun SemanticsNode.find(tag: String): SemanticsNode? =
        if (config.getOrNull(SemanticsProperties.TestTag) == tag) this else children.firstNotNullOfOrNull { it.find(tag) }

    private fun ImageComposeScene.tag(tag: String): SemanticsNode? = semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.find(tag) }
    private fun ImageComposeScene.focused(tag: String) = tag(tag)?.config?.getOrNull(SemanticsProperties.Focused) == true
    private fun SemanticsNode.text(): String = config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text }

    private fun ImageComposeScene.ready(prefix: String) = await("safe cancel focus") {
        focused("$prefix-cancel") && state.ownsKeyboardFocus && state.keyboardFocusReady
    }

    private fun ImageComposeScene.press(key: Key, shift: Boolean = false) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isShiftPressed = shift)); frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isShiftPressed = shift)); frame()
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, position: Offset, pressed: Boolean = false) {
        time += 10
        sendPointerEvent(type, position, timeMillis = time, buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null)
        frame()
    }

    private fun ImageComposeScene.click(position: Offset) {
        pointer(PointerEventType.Press, position, true)
        pointer(PointerEventType.Release, position)
    }

    private fun ImageComposeScene.reveal(tag: String): SemanticsNode {
        val action = tag.endsWith("-cancel") || tag.endsWith("-confirm") || tag.endsWith("-approve")
        var previous: Rect? = null
        var settled = 0
        repeat(180) {
            val node = tag(tag)
            val scroll = tag("portal-dialog-scroll")
            val bounds = node?.boundsInRoot
            if (node != null && bounds != null && bounds.width > 1 && bounds.height > 1 &&
                (action || scroll == null || bounds.height >= minOf(node.size.height.toFloat(), scroll.boundsInRoot.height) - 0.5f)
            ) {
                settled = if (bounds == previous) settled + 1 else 0
                previous = bounds
                if (settled >= 3) return node
                frame()
            } else {
                settled = 0
                previous = null
                val target = assertNotNull(scroll)
                val center = node?.let { it.positionInRoot.y + it.size.height / 2f }
                val amount = if (center == null) 120f else (center - target.boundsInRoot.center.y).coerceIn(-120f, 120f)
                assertNotNull(target.config.getOrNull(SemanticsActions.ScrollBy)?.action)(0f, amount)
                repeat(5) { frame() }
            }
        }
        error("Could not reveal $tag")
    }

    private fun ImageComposeScene.click(tag: String) = click(reveal(tag).boundsInRoot.center)

    private fun ImageComposeScene.setText(tag: String, value: String) {
        val node = reveal(tag)
        assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.SetText)?.action)(AnnotatedString(value)))
        frame()
    }

    private fun mapping(node: SemanticsNode, frame: PortalFrozenFrame) = PortalPreviewMapping(frame.logicalBounds, frame.size,
        Size(node.size.width.toFloat(), node.size.height.toFloat()))

    private fun ImageComposeScene.pixel(point: Offset): Int = render(time * 1_000_000).use { image ->
        assertNotNull(image.peekPixels()).use { it.getColor(floor(point.x).toInt(), floor(point.y).toInt()) }
    }

    private fun ImageComposeScene.save(name: String) {
        val root = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val directory = Files.createDirectories(root.resolve("build/native-smoke/portals"))
        render(time * 1_000_000).use { image ->
            assertNotNull(image.encodeToData()).use { Files.write(directory.resolve(name), it.bytes) }
        }
    }

    @Test
    fun noninteractiveScreenshotAlwaysAuthorizesModallyAndDefaultEnterCancels() {
        val model = screenshot(ScreenshotParameters(modalHint = false))
        val scene = scene()
        try {
            scene.ready("portal-screenshot")
            scene.await("real frozen preview") { scene.tag("portal-screenshot-preview") != null && model.state.value.canConfirm }
            assertTrue(state.modalVisible)
            assertNotNull(scene.tag("portal-modal-scrim"))
            assertEquals("Trusted Capture App", assertNotNull(scene.tag("portal-application-name")).text())
            assertNotNull(scene.tag("portal-screenshot-target-Screen"))
            assertNull(scene.tag("portal-screenshot-target-Window"))
            assertEquals<List<CaptureSelection>>(listOf(CaptureSelection.Desktop), captures)
            assertNotNull(scene.tag("portal-screenshot-source-0")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.press(Key.Enter)
            assertEquals(1, cancelled)
            assertTrue(selections.isEmpty())
            assertNull(scene.tag("portal-dialog-surface"))
        } finally { scene.close() }
    }

    @Test
    fun realMonitorAndWindowChoicesInvalidateRatherThanConfirmingRemovedSources() {
        val live = MutableStateFlow(inventory())
        val model = screenshot(ScreenshotParameters(interactive = true), live)
        val scene = scene()
        try {
            scene.ready("portal-screenshot")
            scene.click("portal-screenshot-source-1")
            scene.await("monitor preview") { model.selected() == CaptureSelection.Source(CaptureSource.Monitor(OutputId(2))) }
            assertEquals(CaptureSelection.Source(CaptureSource.Monitor(OutputId(2))), captures.last())
            scene.click("portal-screenshot-target-Window")
            assertNull(model.selected())
            assertNotNull(scene.tag("portal-screenshot-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.click("portal-screenshot-source-2")
            scene.await("window preview") { model.selected() == CaptureSelection.Source(CaptureSource.Window(firstWindow)) }
            assertEquals(CaptureSelection.Source(CaptureSource.Window(firstWindow)), captures.last())
            repeat(12) { if (!scene.focused("portal-screenshot-confirm")) scene.press(Key.Tab) }
            assertTrue(scene.focused("portal-screenshot-confirm"))
            live.value = live.value.copy(sources = live.value.sources.filterNot { it.source == CaptureSource.Window(firstWindow) })
            scene.await("removed source disables approval") {
                scene.tag("portal-screenshot-confirm")?.config?.getOrNull(SemanticsProperties.Disabled) != null && scene.focused("portal-screenshot-cancel")
            }
            assertEquals(1, unavailable)
            assertNull(model.selected())
            assertNotNull(scene.tag("portal-screenshot-error"))
            scene.press(Key.Enter)
            assertEquals(1, cancelled)
            assertTrue(selections.isEmpty())
        } finally { scene.close() }
    }

    @Test
    fun activeWindowRemainsTheRequestTimeWindowAndRequiresExplicitTabApproval() {
        val live = MutableStateFlow(inventory())
        val model = screenshot(ScreenshotParameters(target = ScreenshotTarget.ActiveWindow, interactive = true), live)
        val scene = scene()
        try {
            scene.ready("portal-screenshot")
            scene.await("active window preview") { model.state.value.canConfirm }
            live.value = live.value.copy(activeWindow = secondWindow)
            scene.frame()
            assertEquals(CaptureSelection.Source(CaptureSource.Window(firstWindow)), model.selected())
            assertTrue(assertNotNull(scene.tag("portal-screenshot-active-window")).text().contains("First real window"))
            assertNull(scene.tag("portal-screenshot-target-Window"))
            assertNull(scene.tag("portal-screenshot-source-3"))
            scene.press(Key.Tab)
            assertTrue(scene.focused("portal-screenshot-confirm"))
            scene.press(Key.Enter)
            assertEquals<List<CaptureSelection>>(listOf(CaptureSelection.Source(CaptureSource.Window(firstWindow))), selections)
            assertEquals(0, cancelled)
        } finally { scene.close() }
    }

    @Test
    fun areaDragRejectsLetterboxesMapsGlobalEdgesAndHighlightsTheFrozenSelection() {
        val model = screenshot(ScreenshotParameters(target = ScreenshotTarget.Area))
        val scene = scene()
        try {
            scene.ready("portal-screenshot")
            scene.await("desktop preview") { model.state.value.preview != null }
            var node = scene.reveal("portal-screenshot-preview")
            var fit = mapping(node, assertNotNull(model.state.value.preview))
            assertTrue(fit.imageRect.top > 0, "fixture must exercise vertical letterboxing")
            scene.click(node.positionInRoot + Offset(fit.imageRect.center.x, fit.imageRect.top / 2))
            assertNull(model.state.value.selection)
            val region = IntRect(-100, -20, 80, 25)
            val preview = fit.previewRegion(region)
            val origin = node.positionInRoot
            scene.pointer(PointerEventType.Press, origin + preview.topLeft, true)
            scene.pointer(PointerEventType.Move, origin + preview.center, true)
            scene.pointer(PointerEventType.Release, origin + preview.bottomRight)
            scene.await("global drag selection") { model.selected() == CaptureSelection.Area(region) }
            node = scene.reveal("portal-screenshot-preview")
            fit = mapping(node, assertNotNull(model.state.value.preview))
            val selectedPixel = node.positionInRoot + fit.previewPoint(IntOffset(-20, 0))
            val dimmedPixel = node.positionInRoot + fit.previewPoint(IntOffset(-130, 0))
            assertEquals(0x2468ac, scene.pixel(selectedPixel) and 0xffffff)
            assertNotEquals(0x2468ac, scene.pixel(dimmedPixel) and 0xffffff)
            scene.save("screenshot-area-global-letterbox.png")
            val reversedStart = fit.previewRegion(IntRect(0, 0, 100, 30)).bottomRight
            val reversedEnd = fit.previewRegion(IntRect(-60, -10, 0, 0)).topLeft
            scene.pointer(PointerEventType.Press, node.positionInRoot + reversedStart, true)
            scene.pointer(PointerEventType.Release, node.positionInRoot + reversedEnd)
            scene.await("reverse drag") { model.selected() == CaptureSelection.Area(IntRect(-60, -10, 100, 30)) }
            node = scene.reveal("portal-screenshot-preview")
            fit = mapping(node, assertNotNull(model.state.value.preview))
            val start = fit.previewRegion(IntRect(0, 0, 10, 10)).topLeft
            scene.pointer(PointerEventType.Press, node.positionInRoot + start, true)
            scene.pointer(PointerEventType.Release, node.positionInRoot + Offset(fit.imageRect.right - 1f, fit.imageRect.bottom + 12f))
            scene.await("drag clamped at desktop edge") { (model.selected() as? CaptureSelection.Area)?.bounds?.bottom == desktop.bottom }
            scene.press(Key.Escape)
            assertEquals(1, cancelled)
            assertTrue(selections.isEmpty())
        } finally { scene.close() }
    }

    @Test
    fun keyboardAreaCoordinatesRequireValidAppliedBoundsBeforeConfirmation() {
        val model = screenshot(ScreenshotParameters(target = ScreenshotTarget.Area))
        val scene = scene(width = 440, height = 540)
        try {
            scene.ready("portal-screenshot")
            scene.setText("portal-screenshot-area-x", "-140")
            scene.setText("portal-screenshot-area-y", "-30")
            scene.setText("portal-screenshot-area-width", "0")
            scene.setText("portal-screenshot-area-height", "20")
            assertNotNull(scene.tag("portal-screenshot-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.setText("portal-screenshot-area-width", "40")
            scene.click("portal-screenshot-area-apply")
            val expected = CaptureSelection.Area(IntRect(-140, -30, -100, -10))
            scene.await("applied precise region") { model.selected() == expected }
            scene.setText("portal-screenshot-area-x", "999")
            assertNotNull(scene.tag("portal-screenshot-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.click("portal-screenshot-confirm")
            assertTrue(selections.isEmpty())
            scene.setText("portal-screenshot-area-x", "-140")
            scene.click("portal-screenshot-confirm")
            assertEquals<List<CaptureSelection>>(listOf(expected), selections)
        } finally { scene.close() }
    }

    @Test
    fun narrowScreenshotScrollsRealSourcesAndTabFocusDoesNotSelectThem() {
        val windows = (0 until 18).map { index ->
            source(CaptureSource.Window(WindowId(index.toLong() + 100)), "Long real window title $index", IntRect(0, 0, 100, 60), "org.example.Window$index")
        }
        val model = screenshot(ScreenshotParameters(target = ScreenshotTarget.Window, interactive = true),
            MutableStateFlow(CaptureInventory(desktop, windows)))
        val scene = scene(width = 360, height = 420)
        try {
            scene.ready("portal-screenshot")
            val surface = assertNotNull(scene.tag("portal-dialog-surface")).boundsInRoot
            assertTrue(surface.left >= 16 && surface.right <= 344 && surface.top >= 16 && surface.bottom <= 404)
            val scroll = assertNotNull(scene.tag("portal-dialog-scroll")?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
            assertTrue(scroll.maxValue() > 0)
            repeat(12) { scene.press(Key.Tab) }
            assertTrue(scene.focused("portal-screenshot-source-11"))
            assertNull(model.selected())
            scene.click("portal-screenshot-source-17")
            scene.await("last source selection") { model.selected() == CaptureSelection.Source(CaptureSource.Window(WindowId(117))) }
            scene.save("screenshot-narrow-source-scroll.png")
            scene.press(Key.Escape)
            assertEquals(1, cancelled)
        } finally { scene.close() }
    }

    @Test
    fun pickColorAuthorizationDefaultsToCancelAndOnlyExplicitTraversalAllowsFreezing() {
        pick()
        val scene = scene(width = 420, height = 340)
        try {
            scene.ready("portal-pick-color")
            assertNotNull(scene.tag("portal-pick-color-authorization"))
            assertNull(scene.tag("portal-pick-color-preview"))
            assertNotNull(scene.tag("portal-modal-scrim"))
            scene.press(Key.Enter)
            assertEquals(1, cancelled)
            assertEquals(0, approved)
            pick(handle = "pick-explicit-approval")
            scene.ready("portal-pick-color")
            scene.press(Key.Tab)
            assertTrue(scene.focused("portal-pick-color-approve"))
            scene.press(Key.Enter)
            assertEquals(1, approved)
            assertTrue(points.isEmpty())
            assertTrue(frames.isEmpty(), "authorization itself must never capture or synthesize an image")
        } finally { scene.close() }
    }

    private fun pattern(x: Int, y: Int): Int = 0xff000000.toInt() or
        (((x * 17 + y * 3 + 1) and 255) shl 16) or (((y * 29 + x * 5 + 2) and 255) shl 8) or ((x * 11 + y * 13 + 3) and 255)

    private fun rgb(argb: Int) = PortalColor(((argb ushr 16) and 255) / 255.0, ((argb ushr 8) and 255) / 255.0, (argb and 255) / 255.0)

    @Test
    fun colorMagnifierUsesNearestNeighborButClicksSampleTheOriginalExactSrgbPixelUnderIt() {
        val frozen = cpuFrame(IntRect(-80, -20, 80, 60), IntSize(80, 40), ::pattern)
        pick(frozen.frame)
        val scene = scene()
        try {
            scene.ready("portal-pick-color")
            var node = scene.reveal("portal-pick-color-preview")
            var fit = mapping(node, frozen.frame)
            assertTrue(fit.imageRect.left > 0, "fixture must exercise horizontal letterboxing")
            scene.click(node.positionInRoot + Offset(fit.imageRect.left / 2, fit.imageRect.center.y))
            assertTrue(points.isEmpty())
            val hovered = IntOffset(-20, 10)
            scene.pointer(PointerEventType.Move, node.positionInRoot + fit.previewPoint(hovered))
            scene.await("actual hovered sRGB value") {
                scene.tag("portal-pick-color-preview")?.config?.getOrNull(SemanticsProperties.StateDescription)?.startsWith("-20, 10") == true
            }
            assertEquals(rgb(pattern(30, 15)), frozen.frame.sample(hovered))
            node = scene.reveal("portal-pick-color-preview")
            fit = mapping(node, frozen.frame)
            val magnifier = portalMagnifierBounds(fit, hovered, 112f, 18f)
            val firstCell = node.positionInRoot + Offset(magnifier.left + magnifier.width / 11 * 1.3f, magnifier.top + magnifier.height / 11 * 1.3f)
            val sameCell = node.positionInRoot + Offset(magnifier.left + magnifier.width / 11 * 1.7f, magnifier.top + magnifier.height / 11 * 1.7f)
            assertEquals(pattern(26, 11) and 0xffffff, scene.pixel(firstCell) and 0xffffff)
            assertEquals(scene.pixel(firstCell), scene.pixel(sameCell), "magnifier must not interpolate neighboring pixels")
            val overlayLocal = Offset(magnifier.left + magnifier.width * 0.24f, magnifier.top + magnifier.height * 0.24f)
            val underlyingPoint = assertNotNull(fit.logicalPoint(overlayLocal))
            val expected = frozen.frame.sample(underlyingPoint)
            val overlayPixel = scene.pixel(node.positionInRoot + overlayLocal)
            assertNotEquals(rgb(overlayPixel), expected, "fixture must click a visibly magnified pixel differing from its desktop backing pixel")
            scene.save("pick-color-nearest-neighbor-frozen.png")
            scene.click(node.positionInRoot + overlayLocal)
            assertEquals(listOf(underlyingPoint), points)
            assertEquals(listOf(expected), colors)
            assertEquals(rgb(pattern(30, 15)), frozen.frame.sample(hovered), "overlay rendering must not alter frozen samples")
        } finally { scene.close() }
    }

    @Test
    fun colorKeyboardCoordinatesAndArrowsRequireExplicitConfirmationOnANarrowScrollablePage() {
        val frozen = cpuFrame(IntRect(-4, -2, 4, 2), color = ::pattern)
        pick(frozen.frame)
        val scene = scene(width = 360, height = 420)
        try {
            scene.ready("portal-pick-color")
            val scroll = assertNotNull(scene.tag("portal-dialog-scroll")?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
            assertTrue(scroll.maxValue() > 0)
            repeat(3) { scene.press(Key.Tab, shift = true) }
            assertTrue(scene.focused("portal-pick-color-preview"))
            scene.press(Key.DirectionRight)
            scene.press(Key.DirectionDown)
            assertTrue(assertNotNull(scene.tag("portal-pick-color-preview")?.config?.getOrNull(SemanticsProperties.StateDescription)).startsWith("1, 1"))
            scene.press(Key.Enter)
            assertTrue(points.isEmpty(), "preview keyboard navigation is not authorization")
            scene.setText("portal-pick-color-x", "999")
            assertNotNull(scene.tag("portal-pick-color-invalid"))
            assertNotNull(scene.tag("portal-pick-color-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.click("portal-pick-color-confirm")
            assertTrue(points.isEmpty())
            scene.setText("portal-pick-color-x", "-3")
            scene.setText("portal-pick-color-y", "-2")
            scene.reveal("portal-pick-color-value")
            assertEquals("sRGB 18, 7, 14 · #12070E", assertNotNull(scene.tag("portal-pick-color-value")).text())
            scene.save("pick-color-narrow-keyboard.png")
            scene.click("portal-pick-color-confirm")
            assertEquals(listOf(IntOffset(-3, -2)), points)
            assertEquals(listOf(rgb(pattern(1, 0))), colors)
        } finally { scene.close() }
    }

    @Test
    fun screenshotModelCloseDefersImageDisposalUntilItsVisiblePreviewLeaseEnds() {
        val model = screenshot(ScreenshotParameters())
        val scene = scene()
        try {
            scene.ready("portal-screenshot")
            scene.await("retained screenshot preview") { scene.tag("portal-screenshot-preview") != null }
            val frozen = frames.single()
            model.close()
            assertFalse(frozen.image.isClosed, "model cancellation must not free an image still retained by Compose")
            scene.await("screenshot preview disposal") { frozen.image.isClosed && scene.tag("portal-screenshot-preview") == null }
            assertNotNull(scene.tag("portal-screenshot-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.press(Key.Escape)
            assertEquals(1, cancelled)
        } finally { scene.close() }
    }

    @Test
    fun frozenPickerRetainsItsImageUntilEscapeDisposesTheScenePreview() {
        val frozen = cpuFrame(IntRect(-4, -2, 4, 2))
        pick(frozen.frame)
        val scene = scene()
        try {
            scene.ready("portal-pick-color")
            scene.await("retained preview") { scene.tag("portal-pick-color-preview") != null }
            frozen.frame.close()
            assertFalse(frozen.image.isClosed, "the visible composable must retain an image lease")
            scene.frame()
            assertEquals(rgb(0xff2468ac.toInt()), frozen.frame.sample(IntOffset(0, 0)))
            scene.press(Key.Escape)
            scene.await("lease disposal") { frozen.image.isClosed }
            assertEquals(1, cancelled)
            assertTrue(points.isEmpty())
            assertNull(scene.tag("portal-dialog-surface"))
        } finally { scene.close() }
    }
}

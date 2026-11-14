package uk.yurin.kons.shell

import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.unit.IntRect
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.portal.filechooser.FileChooserFiles
import uk.yurin.kons.portal.filechooser.FileChooserMode
import uk.yurin.kons.portal.filechooser.FileChooserModel
import uk.yurin.kons.portal.filechooser.FileChooserParameters
import uk.yurin.kons.portal.filechooser.FileChooserSelection
import uk.yurin.kons.portal.filechooser.FileChooserSnapshot
import uk.yurin.kons.portal.dialog.PortalChoice
import uk.yurin.kons.portal.dialog.PortalChoiceOption
import uk.yurin.kons.portal.filechooser.PortalFileFilter
import uk.yurin.kons.portal.filechooser.PortalFileFilterRule
import uk.yurin.kons.portal.filechooser.PortalFileFilterType
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.filechooser.PortalFileChooserPage

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class PortalFileChooserTest {
    @TempDir lateinit var directory: Path
    private var time = 0L
    private val ownerJob = SupervisorJob()
    private val owner = CoroutineScope(SceneDispatcher + ownerJob)
    private val fixtures = mutableListOf<Fixture>()

    private inner class Fixture(parameters: FileChooserParameters, width: Int, height: Int) : AutoCloseable {
        val model = FileChooserModel(owner, parameters, FileChooserFiles(directory, Dispatchers.Unconfined))
        val state = PortalDialogState()
        val result = CompletableDeferred<FileChooserSelection>()
        var cancelled = 0
        var shown by mutableStateOf(true)
        private val prompt = PortalPrompt.FileChooser(PortalIdentity("file-request-${fixtures.size}", "org.example.Editor"), parameters)
        val scene = testShellScene(width, height, TestShellScope(owner)) {
            MaterialTheme {
                Box(Modifier.fillMaxSize().background(Color(0xff276b82))) {
                    SideEffect { state.present(if (shown) prompt else null) }
                    if (shown) PortalFileChooserPage(
                        prompt = prompt,
                        model = model,
                        state = state,
                        outputBounds = IntRect(0, 0, width, height),
                        appName = "Trusted Editor",
                        appIcon = null,
                        iconLoader = null,
                        onCancel = { cancelled++; shown = false },
                        onConfirm = { result.complete(it); shown = false },
                    )
                }
            }
        }
        private var closed = false
        override fun close() {
            if (closed) return
            closed = true
            scene.close()
            model.close()
            state.clear()
            result.cancel()
        }
    }

    @AfterEach
    fun dispose() {
        fixtures.forEach(Fixture::close)
        owner.cancel()
        runBlocking { withTimeout(5_000) { ownerJob.join() } }
        SceneDispatcher.reset()
    }

    private fun parameters(mode: FileChooserMode = FileChooserMode.OpenFile) =
        FileChooserParameters(mode, "Choose a document", currentFolder = directory)

    private fun fixture(parameters: FileChooserParameters = parameters(), width: Int = 1000, height: Int = 900): Fixture =
        Fixture(parameters, width, height).also(fixtures::add)

    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        time += 16
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.await(label: String, condition: () -> Boolean) {
        repeat(180) { frame(); if (condition()) return }
        error("Timed out waiting for $label")
    }

    private fun SemanticsNode.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun ImageComposeScene.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.find(predicate) }

    private fun ImageComposeScene.tag(tag: String): SemanticsNode? = find { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    private fun ImageComposeScene.row(path: Path): SemanticsNode? = find {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("portal-file-row-") == true &&
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(path.toString()) == true
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, position: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(type, position, timeMillis = time, buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null)
        frame()
    }

    private fun ImageComposeScene.click(position: Offset) {
        pointer(PointerEventType.Press, position, true)
        pointer(PointerEventType.Release, position, false)
    }

    private fun ImageComposeScene.reveal(tag: String): SemanticsNode {
        val fixedAction = tag in setOf("portal-file-cancel", "portal-file-confirm", "portal-file-overwrite-refuse", "portal-file-overwrite-confirm")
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
                assertNotNull(target.config.getOrNull(SemanticsActions.ScrollBy)?.action, "Missing real ScrollBy action")(0f, amount)
                repeat(6) { frame() }
            }
        }
        error("Could not reveal $tag")
    }

    private fun ImageComposeScene.click(tag: String) = click(reveal(tag).boundsInRoot.center)

    private fun ImageComposeScene.clickRow(path: Path) {
        val row = assertNotNull(row(path), "Missing file row for ${path.toUri()}")
        val node = reveal(assertNotNull(row.config.getOrNull(SemanticsProperties.TestTag)))
        click(Offset(node.boundsInRoot.left + node.boundsInRoot.width * 0.4f, node.boundsInRoot.center.y))
    }

    private fun ImageComposeScene.press(key: Key, shift: Boolean = false) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isShiftPressed = shift)); frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isShiftPressed = shift)); frame()
    }

    private fun ImageComposeScene.setText(tag: String, value: String) {
        val node = reveal(tag)
        assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.SetText)?.action)(AnnotatedString(value)))
        frame()
    }

    private fun Fixture.ready() {
        scene.await("safe default cancel focus") {
            scene.tag("portal-file-cancel")?.config?.getOrNull(SemanticsProperties.Focused) == true && state.ownsKeyboardFocus
        }
    }

    private fun Fixture.waitForModel(predicate: (FileChooserSnapshot) -> Boolean) = runBlocking {
        withTimeout(5_000) { model.snapshot.first(predicate) }
    }

    private fun Fixture.accepted(): FileChooserSelection = runBlocking { withTimeout(5_000) { result.await() } }

    private fun ImageComposeScene.save(name: String) {
        await("settled screenshot") { !Snapshot.current.hasPendingChanges() && !Snapshot.isApplyObserverNotificationPending && !hasInvalidations() }
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val target = Files.createDirectories(repo.resolve("build/offscreen-smoke/portals"))
        render(time * 1_000_000).use { image ->
            assertNotNull(image.encodeToData()).use { encoded -> Files.write(target.resolve(name), encoded.bytes) }
        }
    }

    @Test
    fun enterDefaultsToCancellationAndEscUsesTheSameRequestCancellation() {
        Files.writeString(directory.resolve("document.txt"), "original")
        fixture().use { first ->
            first.ready()
            assertFalse(first.model.snapshot.value.canConfirm)
            first.scene.press(Key.Enter)
            first.scene.await("cancelled chooser") { first.cancelled == 1 && !first.state.ownsKeyboardFocus }
            assertFalse(first.result.isCompleted)
        }
        fixture().use { second ->
            second.ready()
            second.scene.press(Key.Tab)
            second.scene.press(Key.Escape)
            second.scene.await("Esc cancellation") { second.cancelled == 1 }
            assertFalse(second.result.isCompleted)
        }
    }

    @Test
    fun failedSuggestedAndUserDirectoriesDisplayReasonsWithoutFakeEmptySuccess() {
        val file = Files.writeString(directory.resolve("kept.txt"), "kept")
        val missing = directory.resolve("does-not-exist")
        fixture(parameters().copy(currentFolder = missing)).use { chooser ->
            chooser.ready()
            assertEquals(directory, chooser.model.snapshot.value.directory)
            assertNotNull(chooser.scene.tag("portal-file-error"))
            assertNotNull(chooser.scene.row(file))
            chooser.scene.setText("portal-file-path", missing.toString())
            chooser.scene.click("portal-file-go")
            assertEquals(directory, chooser.model.snapshot.value.directory)
            assertNotNull(chooser.scene.tag("portal-file-error"))
            assertNotNull(chooser.scene.row(file))
            chooser.scene.save("file-chooser-error.png")
            chooser.scene.click("portal-file-home")
            assertNull(chooser.model.snapshot.value.error)
            chooser.scene.press(Key.Escape)
            assertEquals(1, chooser.cancelled)
        }
    }

    @Test
    fun listArrowAndEnterSelectTheHighlightedFileWithoutSubmittingTheRequest() {
        val first = Files.writeString(directory.resolve("a.txt"), "first")
        val second = Files.writeString(directory.resolve("b.txt"), "second")
        fixture().use { chooser ->
            chooser.ready()
            chooser.scene.clickRow(first)
            chooser.scene.press(Key.DirectionDown)
            chooser.scene.press(Key.Enter)
            assertEquals(listOf(second), chooser.model.snapshot.value.selectedPaths)
            assertFalse(chooser.result.isCompleted)
            chooser.scene.click("portal-file-confirm")
            assertEquals(listOf(second), chooser.accepted().paths)
        }
    }

    @Test
    fun realRowsFiltersHiddenChoicesAndWritableProduceTheChosenPaths() {
        val first = Files.writeString(directory.resolve("有 空格.txt"), "first")
        val binary = Files.writeString(directory.resolve("binary.bin"), "second")
        val hidden = Files.writeString(directory.resolve(".hidden.txt"), "hidden")
        Files.createDirectory(directory.resolve("folder"))
        val textFilter = PortalFileFilter("Text documents", listOf(PortalFileFilterRule(PortalFileFilterType.Glob, "*.txt")))
        val parameters = parameters().copy(multiple = true, filters = listOf(textFilter), choices = listOf(
            PortalChoice("remember", "Remember selection", emptyList(), "false"),
            PortalChoice("encoding", "Encoding", listOf(PortalChoiceOption("utf8", "UTF-8"), PortalChoiceOption("latin", "Latin-1")), "utf8"),
        ))
        fixture(parameters, height = 1100).use { chooser ->
            chooser.ready()
            assertNull(chooser.scene.row(binary))
            assertNull(chooser.scene.row(hidden))
            chooser.scene.clickRow(first)
            chooser.scene.click("portal-file-hidden")
            assertTrue(chooser.model.snapshot.value.entries.any { it.path == hidden })
            chooser.scene.click("portal-file-filter")
            chooser.scene.click("portal-file-filter-all")
            assertNull(chooser.model.snapshot.value.filter)
            chooser.scene.click("portal-file-choice-remember")
            chooser.scene.click("portal-file-choice-encoding-latin")
            chooser.scene.click("portal-file-writable")
            chooser.scene.reveal("portal-file-hidden")
            chooser.scene.clickRow(binary)
            chooser.scene.save("file-open-multiple.png")
            chooser.scene.click("portal-file-confirm")
            val selected = chooser.accepted()
            assertEquals(listOf(first, binary), selected.paths)
            assertTrue(selected.writable)
            assertEquals(mapOf("remember" to "true", "encoding" to "latin"), selected.choices)
            assertEquals(first, Path.of(selected.paths.first().toUri()))
            assertEquals("first", Files.readString(first))
        }
    }

    @Test
    fun folderModeNavigationUsesPathParentHomeAndExplicitCurrentFolderSelection() {
        val child = Files.createDirectory(directory.resolve("child"))
        fixture(parameters().copy(directory = true)).use { chooser ->
            chooser.ready()
            chooser.scene.clickRow(child)
            assertEquals(listOf(child), chooser.model.snapshot.value.selectedPaths)
            chooser.scene.click("portal-file-open-directory-0")
            assertEquals(child, chooser.model.snapshot.value.directory)
            assertFalse(chooser.model.snapshot.value.canConfirm)
            chooser.scene.click("portal-file-parent")
            assertEquals(directory, chooser.model.snapshot.value.directory)
            chooser.scene.setText("portal-file-path", child.toString())
            chooser.scene.click("portal-file-go")
            assertEquals(child, chooser.model.snapshot.value.directory)
            chooser.scene.click("portal-file-home")
            assertEquals(directory, chooser.model.snapshot.value.directory)
            chooser.scene.click("portal-file-current-directory")
            chooser.scene.save("file-directory.png")
            chooser.scene.click("portal-file-confirm")
            assertEquals(listOf(directory), chooser.accepted().paths)
        }
    }

    @Test
    fun overwriteRefusalLeavesPickerAndRealBytesUntouchedThenEditedSaveCreatesNothing() {
        val existing = Files.writeString(directory.resolve("existing.txt"), "never truncate this content")
        val bytes = Files.readAllBytes(existing)
        fixture(parameters(FileChooserMode.SaveFile).copy(currentFile = existing, currentName = "ignored.txt")).use { chooser ->
            chooser.ready()
            assertEquals("existing.txt", chooser.model.snapshot.value.fileName)
            chooser.scene.click("portal-file-confirm")
            chooser.waitForModel { it.overwriteConflicts.isNotEmpty() }
            chooser.scene.await("grouped replacement question") { chooser.scene.tag("portal-file-overwrite-refuse") != null }
            chooser.scene.save("file-save-overwrite.png")
            chooser.scene.click("portal-file-overwrite-refuse")
            assertTrue(chooser.shown)
            assertFalse(chooser.result.isCompleted)
            assertTrue(chooser.model.snapshot.value.overwriteConflicts.isEmpty())
            assertContentEquals(bytes, Files.readAllBytes(existing))
            chooser.scene.setText("portal-file-name", "新 文件.txt")
            chooser.scene.click("portal-file-confirm")
            val selected = chooser.accepted()
            assertEquals(listOf(directory.resolve("新 文件.txt")), selected.paths)
            assertFalse(selected.overwriteConfirmed)
            assertFalse(Files.exists(selected.paths.single()))
            assertContentEquals(bytes, Files.readAllBytes(existing))
        }
    }

    private fun rawFile(): Path {
        val process = ProcessBuilder("python3", "-c",
            "import os,sys; f=os.open(os.fsencode(sys.argv[1])+b'/raw-\\xff.txt',os.O_CREAT|os.O_EXCL|os.O_WRONLY,0o600); os.write(f,b'raw original'); os.close(f)",
            directory.toString()).redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().use { it.readText() })
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
            process.inputStream.close(); process.errorStream.close(); process.outputStream.close()
        }
        return Files.list(directory).use { stream -> stream.toList().single { it.fileName.toString().startsWith("raw-") } }
    }

    @Test
    fun uneditedNonUtf8CurrentFileSurvivesActualPageConfirmation() {
        val raw = rawFile()
        fixture(parameters(FileChooserMode.SaveFile).copy(currentFile = raw)).use { chooser ->
            chooser.ready()
            chooser.scene.save("file-raw-name.png")
            chooser.scene.click("portal-file-confirm")
            chooser.waitForModel { it.overwriteConflicts.isNotEmpty() }
            chooser.scene.await("raw replacement confirmation") { chooser.scene.tag("portal-file-overwrite-confirm") != null }
            chooser.scene.click("portal-file-overwrite-confirm")
            val selected = chooser.accepted()
            assertEquals(listOf(raw), selected.paths)
            assertTrue(Files.isSameFile(raw, Path.of(selected.paths.single().toUri())))
            assertEquals("raw original", Files.readString(raw))
        }
    }

    @Test
    fun saveFilesShowsOneGroupedQuestionAndKeepsRawNameOrder() {
        val raw = rawFile()
        val second = Files.writeString(directory.resolve("second.txt"), "second original")
        val names = listOf(second.fileName, raw.fileName, Path.of("new.txt"))
        fixture(parameters(FileChooserMode.SaveFiles).copy(files = names)).use { chooser ->
            chooser.ready()
            assertNull(chooser.scene.tag("portal-file-name"))
            chooser.scene.click("portal-file-confirm")
            chooser.waitForModel { it.overwriteConflicts.isNotEmpty() }
            chooser.scene.await("SaveFiles replacement question") { chooser.scene.tag("portal-file-overwrite-refuse") != null }
            assertEquals(listOf(second, raw), chooser.model.snapshot.value.overwriteConflicts)
            chooser.scene.save("file-save-files-overwrite.png")
            chooser.scene.click("portal-file-overwrite-refuse")
            assertFalse(chooser.result.isCompleted)
            assertEquals("raw original", Files.readString(raw))
            assertEquals("second original", Files.readString(second))
            chooser.scene.click("portal-file-confirm")
            chooser.waitForModel { it.overwriteConflicts.isNotEmpty() }
            chooser.scene.await("replacement question again") { chooser.scene.tag("portal-file-overwrite-confirm") != null }
            chooser.scene.click("portal-file-overwrite-confirm")
            assertEquals(names.map(directory::resolve), chooser.accepted().paths)
            assertFalse(Files.exists(directory.resolve("new.txt")))
        }
    }

    @Test
    fun narrowNonModalPageRemainsBoundedScrollableAndEscCancelsAfterInput() {
        val file = Files.writeString(directory.resolve("document.txt"), "document")
        val manyChoices = (0..5).map { PortalChoice("choice-$it", "Additional choice $it", emptyList(), "false") }
        fixture(parameters().copy(modal = false, choices = manyChoices), width = 360, height = 360).use { chooser ->
            chooser.ready()
            assertNull(chooser.scene.tag("portal-modal-scrim"))
            val bounds = assertNotNull(chooser.scene.tag("portal-dialog-surface")).boundsInRoot
            assertTrue(bounds.left >= 16f && bounds.top >= 16f && bounds.right <= 344f && bounds.bottom <= 344f)
            chooser.scene.reveal("portal-file-hidden")
            chooser.scene.clickRow(file)
            chooser.scene.click("portal-file-choice-choice-5")
            chooser.scene.click("portal-file-writable")
            assertTrue(chooser.model.snapshot.value.writable)
            chooser.scene.save("file-chooser-narrow.png")
            chooser.scene.press(Key.Tab, shift = true)
            chooser.scene.press(Key.Escape)
            chooser.scene.await("narrow-page cancellation") { chooser.cancelled == 1 }
            assertFalse(chooser.result.isCompleted)
            assertEquals("document", Files.readString(file))
        }
    }
}

package uk.yurin.kons.portal.filechooser

import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.portal.dialog.PortalChoice
import uk.yurin.kons.portal.dialog.PortalChoiceOption

class FileChooserTest {
    @TempDir lateinit var directory: Path

    private class Owner : AutoCloseable {
        private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val job = SupervisorJob()
        val scope = CoroutineScope(job + dispatcher)
        private val models = mutableListOf<FileChooserModel>()
        private val releaseGates = mutableListOf<CompletableDeferred<Unit>>()
        fun releaseOnClose(gate: CompletableDeferred<Unit>) { releaseGates += gate }

        suspend fun <T> onOwner(block: () -> T): T = withContext(dispatcher) { block() }
        suspend fun model(
            parameters: FileChooserParameters,
            home: Path,
            reader: (suspend (Path) -> List<FileChooserEntry>)? = null,
        ): FileChooserModel = onOwner {
            val files = FileChooserFiles(home)
            (if (reader == null) FileChooserModel(scope, parameters, files) else FileChooserModel(scope, parameters, files, reader))
                .also(models::add)
        }

        override fun close() {
            try {
                runBlocking {
                    onOwner { releaseGates.forEach { it.complete(Unit) }; models.forEach(FileChooserModel::close); scope.cancel() }
                    withTimeout(5_000) { job.join() }
                }
            } finally {
                dispatcher.close()
            }
        }
    }

    private suspend fun FileChooserModel.await(predicate: (FileChooserSnapshot) -> Boolean = { !it.loading }): FileChooserSnapshot =
        withTimeout(5_000) { snapshot.first(predicate) }

    private fun parameters(mode: FileChooserMode = FileChooserMode.OpenFile) =
        FileChooserParameters(mode, "Choose a file", currentFolder = directory)

    private fun rawName(): ByteArray = byteArrayOf('r'.code.toByte(), 'a'.code.toByte(), 'w'.code.toByte(), '-'.code.toByte(), 0xff.toByte(), ' '.code.toByte(), 0xfe.toByte(), '.'.code.toByte(), 't'.code.toByte(), 'x'.code.toByte(), 't'.code.toByte())

    /** Python creates the byte name independently; Files.list supplies the independent NIO identity. */
    private fun createRawFile(): Path {
        val process = ProcessBuilder(
            "python3", "-c",
            "import os,sys; p=os.fsencode(sys.argv[1])+b'/raw-\\xff \\xfe.txt'; f=os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600); os.write(f,b'original raw bytes'); os.close(f)",
            directory.toString(),
        ).redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Python byte-name fixture did not finish")
            assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().use { it.readText() })
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
        return Files.list(directory).use { it.toList().single() }
    }

    @Test
    fun unixBytesMatchAnIndependentlyCreatedNonUtf8FileAndUriIdentity() = runBlocking {
        val actual = createRawFile()
        val decoded = unixPortalPath(directory.toString().toByteArray() + byteArrayOf('/'.code.toByte()) + rawName() + byteArrayOf(0))
        assertEquals(actual, decoded)
        assertTrue(Files.isSameFile(actual, decoded))
        assertContentEquals("original raw bytes".toByteArray(), Files.readAllBytes(decoded))
        assertTrue(decoded.toUri().toASCIIString().contains("%FF%20%FE"))
        assertEquals(actual, Path.of(decoded.toUri()))
        assertEquals(actual.fileName, unixPortalFileName(rawName() + byteArrayOf(0)))
    }

    @Test
    fun nulAndPathShapesAreStrictAndLinuxBackslashRemainsAnOrdinaryName() {
        for (bytes in listOf(byteArrayOf(), "/tmp".toByteArray(), "/tmp\u0000\u0000".toByteArray(), "/t\u0000mp\u0000".toByteArray(), "relative\u0000".toByteArray())) {
            assertFailsWith<IllegalArgumentException> { unixPortalPath(bytes) }
        }
        for (name in listOf("", ".", "..", "/absolute", "one/two", "bad\u0000name")) {
            assertFailsWith<IllegalArgumentException> { unixPortalFileName(name.toByteArray() + byteArrayOf(0)) }
        }
        assertEquals(Path.of("one\\two"), unixPortalFileName("one\\two\u0000".toByteArray()))
        val unicode = Files.writeString(directory.resolve("有 空格.txt"), "unicode")
        val decoded = unixPortalPath(unicode.toString().toByteArray() + byteArrayOf(0))
        assertEquals(unicode, decoded)
        assertEquals(unicode, Path.of(decoded.toUri()))
        assertTrue(decoded.toUri().toASCIIString().contains("%20"))
    }

    @Test
    fun staleAndClosedIoCannotReplaceANewerDirectoryAndOwnerRemainsResponsive() = runBlocking {
        val first = Files.createDirectory(directory.resolve("first"))
        val second = Files.createDirectory(directory.resolve("second"))
        Files.writeString(second.resolve("latest.txt"), "latest")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val files = FileChooserFiles(directory)
        Owner().use { owner ->
            owner.releaseOnClose(release)
            val model = owner.model(parameters(), directory) { path ->
                if (path == first) withContext(NonCancellable) { entered.complete(Unit); release.await(); finished.complete(Unit); emptyList() }
                else files.readDirectory(path)
            }
            model.await()
            owner.onOwner { model.navigate(first) }
            withTimeout(5_000) { entered.await() }
            owner.onOwner { model.navigate(second) }
            val current = model.await { !it.loading && it.directory == second }
            assertEquals(listOf("latest.txt"), current.entries.map { it.name })
            release.complete(Unit)
            withTimeout(5_000) { finished.await() }
            owner.onOwner { assertEquals(second, model.snapshot.value.directory) }
            owner.onOwner { model.close(); model.navigate(first) }
            assertEquals(second, model.snapshot.value.directory)
        }
    }

    @Test
    fun lateInitialIoCannotReplaceAnExplicitNavigation() = runBlocking {
        val destination = Files.createDirectory(directory.resolve("destination"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val files = FileChooserFiles(directory)
        Owner().use { owner ->
            owner.releaseOnClose(release)
            val model = owner.model(parameters(), directory) { path ->
                if (path == directory) withContext(NonCancellable) { entered.complete(Unit); release.await(); finished.complete(Unit); emptyList() }
                else files.readDirectory(path)
            }
            withTimeout(5_000) { entered.await() }
            owner.onOwner { model.navigate(destination) }
            model.await { !it.loading && it.directory == destination }
            release.complete(Unit)
            withTimeout(5_000) { finished.await() }
            owner.onOwner { assertEquals(destination, model.snapshot.value.directory) }
        }
    }

    @Test
    fun closingDuringIoDiscardsLateRowsAndConfirmationAndDoesNotCancelTheOwner() = runBlocking {
        val file = Files.writeString(directory.resolve("kept.txt"), "kept")
        val destination = Files.createDirectory(directory.resolve("destination"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val files = FileChooserFiles(directory)
        Owner().use { owner ->
            owner.releaseOnClose(release)
            val model = owner.model(parameters(), directory) { path ->
                if (path == destination) withContext(NonCancellable) {
                    entered.complete(Unit)
                    release.await()
                    finished.complete(Unit)
                    listOf(FileChooserEntry(destination.resolve("late.txt"), false, false, "text/plain"))
                } else files.readDirectory(path)
            }
            val initial = model.await()
            owner.onOwner { model.navigate(destination) }
            withTimeout(5_000) { entered.await() }
            owner.onOwner { model.close() }
            release.complete(Unit)
            withTimeout(5_000) { finished.await() }
            owner.onOwner {
                assertEquals(initial.directory, model.snapshot.value.directory)
                assertEquals(initial.entries, model.snapshot.value.entries)
            }
            val other = owner.model(parameters(), directory)
            other.await()
            var confirmations = 0
            owner.onOwner {
                other.select(file)
                other.confirm { confirmations++ }
                other.close()
            }
            owner.onOwner { assertEquals(0, confirmations) }
        }
    }

    @Test
    fun initialFailureFallsBackVisiblyAndLaterFailureKeepsTheCurrentDirectory() = runBlocking {
        Files.writeString(directory.resolve("kept.txt"), "kept")
        val missing = directory.resolve("missing")
        Owner().use { owner ->
            val model = owner.model(parameters().copy(currentFolder = missing), directory)
            val fallback = model.await()
            assertEquals(directory, fallback.directory)
            assertTrue(assertNotNull(fallback.error).contains("主目录"))
            assertEquals(listOf("kept.txt"), fallback.entries.map { it.name })
            owner.onOwner { model.navigate(missing) }
            val failed = model.await()
            assertEquals(directory, failed.directory)
            assertNotNull(failed.error)
            assertEquals(fallback.entries, failed.entries)
            val noHome = owner.model(parameters().copy(currentFolder = missing), missing)
            val unavailable = noHome.await()
            assertNull(unavailable.directory)
            assertNotNull(unavailable.error)
            assertFalse(unavailable.canConfirm)
        }
    }

    @Test
    fun permissionFailureIsVisibleWithoutReplacingPreviouslyLoadedRows() = runBlocking {
        val denied = directory.resolve("denied")
        val files = FileChooserFiles(directory)
        Owner().use { owner ->
            val model = owner.model(parameters(), directory) { path ->
                if (path == denied) throw AccessDeniedException(path.toString()) else files.readDirectory(path)
            }
            val original = model.await()
            owner.onOwner { model.navigate(denied) }
            val failed = model.await()
            assertEquals(original.directory, failed.directory)
            assertEquals(original.entries, failed.entries)
            assertTrue(assertNotNull(failed.error).contains("denied"))
        }
    }

    @Test
    fun globIsCaseSensitiveMimeRulesAreOrAndDirectoriesAlwaysRemainNavigable() = runBlocking {
        val subdirectory = Files.createDirectory(directory.resolve("folder.bin"))
        val lower = Files.writeString(directory.resolve("lower.txt"), "lower")
        val upper = Files.writeString(directory.resolve("UPPER.TXT"), "upper")
        val png = Files.write(directory.resolve("picture.png"), byteArrayOf(1, 2, 3))
        val hidden = Files.writeString(directory.resolve(".hidden.txt"), "hidden")
        val glob = PortalFileFilter("Text", listOf(PortalFileFilterRule(PortalFileFilterType.Glob, "*.txt")))
        val mime = PortalFileFilter("Pictures or uppercase", listOf(PortalFileFilterRule(PortalFileFilterType.Mime, "image/*"), PortalFileFilterRule(PortalFileFilterType.Glob, "*.TXT")))
        Owner().use { owner ->
            val model = owner.model(parameters().copy(filters = listOf(glob), currentFilter = mime), directory)
            var state = model.await()
            assertEquals(mime, state.filter)
            assertEquals(setOf(subdirectory, png, upper), state.entries.mapTo(HashSet()) { it.path })
            owner.onOwner { model.selectFilter(glob) }
            state = model.snapshot.value
            assertEquals(setOf(subdirectory, lower), state.entries.mapTo(HashSet()) { it.path })
            owner.onOwner { model.showHidden(true) }
            assertTrue(model.snapshot.value.entries.any { it.path == hidden })
            owner.onOwner { model.selectFilter(null) }
            assertTrue(model.snapshot.value.entries.any { it.path == png })
            owner.onOwner { model.select(subdirectory) }
            model.await { !it.loading && it.directory == subdirectory }
        }
        assertTrue(validateFileSelection(parameters().copy(filters = listOf(glob)), FileChooserSelection(listOf(upper), glob)).isSuccess,
            "Filters are selection aids, not a filesystem authorization boundary")
        val standalone = parameters().copy(currentFilter = glob)
        validateFileChooserParameters(standalone)
        assertEquals(listOf(glob), fileChooserFilters(standalone))
    }

    @Test
    fun choicesAndSingleMultipleDirectoryAndWritableRulesAreEnforced() = runBlocking {
        val first = Files.writeString(directory.resolve("first.txt"), "first")
        val second = Files.writeString(directory.resolve("second.txt"), "second")
        val folder = Files.createDirectory(directory.resolve("folder"))
        val choices = listOf(
            PortalChoice("binary", "Binary", emptyList(), ""),
            PortalChoice("encoding", "Encoding", listOf(PortalChoiceOption("utf8", "UTF-8"), PortalChoiceOption("latin1", "Latin-1")), "latin1"),
        )
        Owner().use { owner ->
            val model = owner.model(parameters().copy(multiple = true, choices = choices), directory)
            val initial = model.await()
            assertFalse(initial.writable)
            assertEquals(mapOf("binary" to "false", "encoding" to "latin1"), initial.choices)
            assertFalse(initial.canConfirm)
            owner.onOwner { model.select(first); model.select(second); model.setWritable(true); model.setChoice("binary", "true"); model.setChoice("encoding", "utf8") }
            assertEquals(listOf(first, second), model.snapshot.value.selectedPaths)
            owner.onOwner { model.select(first) }
            assertEquals(listOf(second), model.snapshot.value.selectedPaths)
            owner.onOwner { model.select(first) }
            assertEquals(listOf(second, first), model.snapshot.value.selectedPaths)
            val accepted = CompletableDeferred<FileChooserSelection>()
            owner.onOwner { model.confirm { accepted.complete(it) } }
            val selection = withTimeout(5_000) { accepted.await() }
            assertTrue(selection.writable)
            assertEquals(mapOf("binary" to "true", "encoding" to "utf8"), selection.choices)
            assertTrue(validateFileSelection(model.parameters, selection).isSuccess)
            assertTrue(validateFileSelection(parameters(), selection.copy(choices = emptyMap())).isFailure)
            assertTrue(validateFileSelection(parameters().copy(directory = true), FileChooserSelection(listOf(first))).isFailure)
            assertTrue(validateFileSelection(parameters(), FileChooserSelection(listOf(folder))).isFailure)
            val directoryModel = owner.model(parameters().copy(directory = true), directory)
            directoryModel.await()
            owner.onOwner { directoryModel.selectCurrentDirectory() }
            assertEquals(listOf(directory), directoryModel.snapshot.value.selectedPaths)
            assertTrue(validateFileSelection(directoryModel.parameters, FileChooserSelection(listOf(directory))).isSuccess)
        }
    }

    @Test
    fun filesystemPermissionChecksRespectReadAndWriteRequests() = runBlocking {
        val file = Files.writeString(directory.resolve("read-only.txt"), "contents")
        Files.setPosixFilePermissions(file, setOf(PosixFilePermission.OWNER_READ))
        assertTrue(validateFileSelection(parameters(), FileChooserSelection(listOf(file))).isSuccess)
        assertEquals(Files.isWritable(file), validateFileSelection(parameters(), FileChooserSelection(listOf(file), writable = true)).isSuccess)
        assertEquals(Files.isWritable(file), validateFileSelection(parameters(FileChooserMode.SaveFile), FileChooserSelection(listOf(file), overwriteConfirmed = true)).isSuccess)
        Files.setPosixFilePermissions(file, emptySet())
        assertEquals(Files.isReadable(file), validateFileSelection(parameters(), FileChooserSelection(listOf(file))).isSuccess)
        Files.setPosixFilePermissions(file, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
    }

    @Test
    fun currentFileRetainsItsRawNameUntilTheUserActuallyEditsIt() = runBlocking {
        val raw = createRawFile()
        val original = Files.readAllBytes(raw)
        Owner().use { owner ->
            val model = owner.model(parameters(FileChooserMode.SaveFile).copy(currentFile = raw, currentName = "ignored.txt"), directory)
            val initial = model.await()
            assertEquals(raw.fileName.toString(), initial.fileName)
            owner.onOwner { model.setFileName(initial.fileName) }
            var approvals = 0
            owner.onOwner { model.confirm { approvals++ } }
            val conflict = model.await { !it.validating && it.overwriteConflicts.isNotEmpty() }
            assertEquals(listOf(raw), conflict.overwriteConflicts)
            owner.onOwner { model.rejectOverwrite() }
            assertEquals(0, approvals)
            assertContentEquals(original, Files.readAllBytes(raw))
            val accepted = CompletableDeferred<FileChooserSelection>()
            owner.onOwner { model.confirm { accepted.complete(it) } }
            model.await { it.overwriteConflicts.isNotEmpty() }
            owner.onOwner { model.confirmOverwrite { accepted.complete(it) } }
            val selection = withTimeout(5_000) { accepted.await() }
            assertEquals(listOf(raw), selection.paths)
            assertTrue(selection.overwriteConfirmed)
            assertTrue(Files.isSameFile(raw, Path.of(selection.paths.single().toUri())))
            assertContentEquals(original, Files.readAllBytes(raw))
            owner.onOwner { model.setFileName("edited.txt") }
            val edited = CompletableDeferred<FileChooserSelection>()
            owner.onOwner { model.confirm { edited.complete(it) } }
            assertEquals(listOf(directory.resolve("edited.txt")), withTimeout(5_000) { edited.await() }.paths)
            assertFalse(Files.exists(directory.resolve("edited.txt")))
        }
    }

    @Test
    fun invalidCurrentFileUsesFolderAndCurrentNameAndReportsWhy() = runBlocking {
        Owner().use { owner ->
            val model = owner.model(parameters(FileChooserMode.SaveFile).copy(currentFile = directory.resolve("missing"), currentName = "suggested.txt"), directory)
            val state = model.await()
            assertEquals(directory, state.directory)
            assertEquals("suggested.txt", state.fileName)
            assertNotNull(state.error)
            val result = CompletableDeferred<FileChooserSelection>()
            owner.onOwner { model.confirm { result.complete(it) } }
            assertEquals(directory.resolve("suggested.txt"), withTimeout(5_000) { result.await() }.paths.single())
            assertFalse(Files.exists(directory.resolve("suggested.txt")))
        }
    }

    @Test
    fun saveFilesPreservesByteNamesAndOrderAndGroupsEveryOverwriteWithoutTouchingFiles() = runBlocking {
        val raw = createRawFile()
        val other = Files.writeString(directory.resolve("other.txt"), "other original")
        val requested = listOf(other.fileName, raw.fileName, Path.of("new.txt"))
        val params = parameters(FileChooserMode.SaveFiles).copy(files = requested)
        val expected = requested.map(directory::resolve)
        Owner().use { owner ->
            val model = owner.model(params, directory)
            model.await()
            val accepted = CompletableDeferred<FileChooserSelection>()
            owner.onOwner { model.confirm { accepted.complete(it) } }
            val conflicts = model.await { it.overwriteConflicts.isNotEmpty() }
            assertEquals(listOf(other, raw), conflicts.overwriteConflicts)
            owner.onOwner { model.rejectOverwrite() }
            assertFalse(accepted.isCompleted)
            assertEquals("other original", Files.readString(other))
            assertEquals("original raw bytes", Files.readString(raw))
            assertFalse(Files.exists(directory.resolve("new.txt")))
            owner.onOwner { model.confirm { accepted.complete(it) } }
            model.await { it.overwriteConflicts.isNotEmpty() }
            owner.onOwner { model.confirmOverwrite { accepted.complete(it) } }
            val selection = withTimeout(5_000) { accepted.await() }
            assertEquals(expected, selection.paths)
            assertTrue(validateFileSelection(params, selection).isSuccess)
            assertTrue(validateFileSelection(params, selection.copy(paths = expected.reversed())).isFailure)
            assertTrue(validateFileSelection(params, selection.copy(paths = expected.dropLast(1))).isFailure)
            assertTrue(validateFileSelection(params, selection.copy(overwriteConfirmed = false)).isFailure)
            assertFalse(Files.exists(directory.resolve("new.txt")))
        }
    }

    @Test
    fun parameterAndSaveValidationRejectTraversalAndInvalidValuesWithoutCreatingAnything() = runBlocking {
        for (name in listOf(Path.of(".."), Path.of("."), Path.of(""), Path.of("one/two"), Path.of("/absolute"))) {
            assertFailsWith<IllegalArgumentException> { validateFileChooserParameters(parameters(FileChooserMode.SaveFiles).copy(files = listOf(name))) }
        }
        assertFailsWith<IllegalArgumentException> { validateFileChooserParameters(parameters().copy(currentFolder = Path.of("relative"))) }
        assertFailsWith<IllegalArgumentException> { validateFileChooserParameters(parameters().copy(filters = listOf(PortalFileFilter("bad", listOf(PortalFileFilterRule(PortalFileFilterType.Glob, "[")))))) }
        assertFailsWith<IllegalArgumentException> { validateFileChooserParameters(parameters().copy(choices = listOf(PortalChoice("x", "", emptyList(), "false")))) }
        assertTrue(validateFileSelection(parameters(FileChooserMode.SaveFile), FileChooserSelection(listOf(directory))).isFailure)
        assertTrue(validateFileSelection(parameters(FileChooserMode.SaveFile), FileChooserSelection(listOf(directory.resolve("missing/child.txt")))).isFailure)
        assertTrue(validateFileSelection(parameters(FileChooserMode.SaveFile), FileChooserSelection(listOf(Path.of("relative.txt")))).isFailure)
        Owner().use { owner ->
            val model = owner.model(parameters(FileChooserMode.SaveFile), directory)
            model.await()
            for (name in listOf("../escape", "folder/name", "trailing/", ".", "..", "", "/absolute")) {
                owner.onOwner { model.setFileName(name) }
                assertFalse(model.snapshot.value.canConfirm, name)
            }
            owner.onOwner { model.setFileName("one\\two") }
            assertTrue(model.snapshot.value.canConfirm)
            val result = CompletableDeferred<FileChooserSelection>()
            owner.onOwner { model.confirm { result.complete(it) } }
            assertEquals(directory.resolve("one\\two"), withTimeout(5_000) { result.await() }.paths.single())
            assertFalse(Files.exists(directory.resolve("one\\two")))
        }
    }
}

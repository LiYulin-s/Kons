package uk.yurin.kons.portal.wire

import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import org.xml.sax.InputSource
import uk.yurin.kons.apps.DesktopAppScanner
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.portal.appchooser.AppChooserParameters
import uk.yurin.kons.portal.appchooser.PortalAppChooserSnapshot
import uk.yurin.kons.portal.appchooser.PortalApplicationChoice
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.dialog.PortalChoice
import uk.yurin.kons.portal.dialog.PortalChoiceOption
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.filechooser.FileChooserFiles
import uk.yurin.kons.portal.filechooser.FileChooserMode
import uk.yurin.kons.portal.filechooser.FileChooserModel
import uk.yurin.kons.portal.filechooser.FileChooserSelection
import uk.yurin.kons.portal.filechooser.FileChooserSnapshot
import uk.yurin.kons.portal.filechooser.PortalFileFilter
import uk.yurin.kons.portal.filechooser.PortalFileFilterRule
import uk.yurin.kons.portal.filechooser.PortalFileFilterType
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.support.PortalBusClient
import uk.yurin.kons.portal.support.PortalWireMessage
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.support.PrivatePortalClients

/** Real external libdbus calls into the production backend; only the consent action is local. */
class ChooserPortalWireTest {
    @TempDir lateinit var directory: Path

    @Test
    fun chooserIntrospectionHasExactSignaturesTwoOutputsAndNoInventedVersionProperty() = chooserWireTest(directory) {
        runningBackend(metadataScanner(directory))
        val xml = introspect(ChooserRoot)
        val files = assertNotNull(chooserInterface(xml, FileChooserInterface))
        for (mode in FileChooserMode.entries) {
            assertMethod(files, mode.name, listOf("o", "s", "s", "s", "a{sv}"), listOf("u", "a{sv}"))
        }
        val apps = assertNotNull(chooserInterface(xml, AppChooserInterface))
        assertMethod(apps, "ChooseApplication", listOf("o", "s", "s", "as", "a{sv}"), listOf("u", "a{sv}"))
        assertMethod(apps, "UpdateChoices", listOf("o", "as"), emptyList())
        for (iface in listOf(files, apps)) {
            assertTrue(iface.chooserChildren("property").isEmpty(), "These XML interfaces declare no version property")
            expectChooserError("org.freedesktop.DBus.Error.UnknownProperty") {
                call(frontend, ChooserRoot, "org.freedesktop.DBus.Properties", "Get", "ss", listOf(iface.getAttribute("name"), "version"))
            }
        }
    }

    @Test
    fun openFileDecodesTypedFiltersChoicesAndWritableAndReturnsReadableUnicodeUri() = chooserWireTest(directory) {
        runningBackend()
        val text = Files.writeString(directory.resolve("有 空格.txt"), "selected Unicode contents")
        val uppercase = Files.writeString(directory.resolve("UPPER.TXT"), "uppercase")
        val picture = Files.write(directory.resolve("picture.png"), byteArrayOf(1, 2, 3))
        val folder = Files.createDirectory(directory.resolve("folder.bin"))
        val hidden = Files.writeString(directory.resolve(".hidden.txt"), "hidden")
        val glob = PortalFileFilter("Text", listOf(PortalFileFilterRule(PortalFileFilterType.Glob, "*.txt")))
        val mime = PortalFileFilter("Images or uppercase", listOf(
            PortalFileFilterRule(PortalFileFilterType.Mime, "image/*"),
            PortalFileFilterRule(PortalFileFilterType.Glob, "*.TXT"),
        ))
        val handle = chooserPath("typed_open")
        val reply = file(handle, options = buildJsonObject {
            put("modal", false)
            put("accept_label", "Use selected files")
            put("multiple", false)
            put("directory", false)
            put("current_folder", unixBytes(directory))
            put("filters", buildJsonArray { add(filterJson(glob)) })
            put("current_filter", filterJson(mime))
            put("choices", chooserChoices())
        }, appId = "", parent = "wayland:parent-handle")
        val prompt = awaitFile(handle)
        assertEquals(PortalIdentity(handle, "", "wayland:parent-handle"), prompt.identity)
        assertEquals("Choose test files", prompt.parameters.title)
        assertFalse(prompt.parameters.modal)
        assertEquals("Use selected files", prompt.parameters.acceptLabel)
        assertEquals(directory, prompt.parameters.currentFolder)
        assertEquals(listOf(glob), prompt.parameters.filters)
        assertEquals(mime, prompt.parameters.currentFilter)
        assertEquals(listOf(
            PortalChoice("remember", "Remember", emptyList(), "false"),
            PortalChoice("quality", "Quality", listOf(PortalChoiceOption("low", "Low"), PortalChoiceOption("high", "High")), "low"),
        ), prompt.parameters.choices)
        val model = fileModel(prompt)
        val initial = awaitFiles(model)
        assertFalse(initial.writable, "Write access is opt-in, not inferred from filesystem permissions")
        assertEquals(setOf(folder, uppercase, picture), initial.entries.mapTo(HashSet()) { it.path })
        onOwner { model.selectFilter(glob) }
        assertEquals(setOf(folder, text), onOwner { model.snapshot.value.entries.mapTo(HashSet()) { it.path } })
        onOwner { model.showHidden(true) }
        assertEquals(setOf(folder, text, hidden), onOwner { model.snapshot.value.entries.mapTo(HashSet()) { it.path } })
        onOwner {
            model.select(text)
            model.setChoice("remember", "true")
            model.setChoice("quality", "high")
            model.setWritable(true)
            model.confirm { dialogs.complete(handle, PortalDecision.FileChooser(it)) }
        }
        val result = terminal(handle, reply, 0u)
        assertEquals(setOf("uris", "choices", "current_filter", "writable"), result.results.keys)
        assertEquals(mapOf("uris" to "as", "choices" to "a(ss)", "current_filter" to "(sa(us))", "writable" to "b"), result.variantTypes)
        assertEquals(listOf(text), result.paths)
        assertTrue(Files.isSameFile(text, Path.of(URI.create(result.uris.single()))))
        assertEquals("selected Unicode contents", Files.readString(result.paths.single()))
        assertTrue(result.uris.single().contains("%20"))
        assertTrue(result.uris.single().contains("%E6%9C%89"))
        assertEquals(filterJson(glob), result.results.getValue("current_filter"))
        assertEquals(listOf(listOf("remember", "true"), listOf("quality", "high")), result.returnedChoices)
        assertEquals("true", result.results.getValue("writable").jsonPrimitive.content)
    }

    @Test
    fun allChooserModesPreserveIndependentlyCreatedNonUtf8UnixFileIdentity() = chooserWireTest(directory) {
        val rawDirectory = Files.createDirectory(directory.resolve("raw"))
        val raw = createByteNamedFile(rawDirectory)
        val rawName = byteArrayOf(114, 97, 119, 45, 0xff.toByte(), 32, 0xfe.toByte(), 46, 116, 120, 116)
        val rawAbsolute = rawDirectory.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(47) + rawName + byteArrayOf(0)
        val original = Files.readAllBytes(raw)
        runningBackend()

        val openHandle = chooserPath("raw_open")
        val open = file(openHandle, options = buildJsonObject { put("current_folder", unixBytes(rawDirectory)) })
        val openModel = fileModel(awaitFile(openHandle))
        assertEquals(raw, awaitFiles(openModel).entries.single().path)
        onOwner {
            openModel.select(raw)
            openModel.confirm { dialogs.complete(openHandle, PortalDecision.FileChooser(it)) }
        }
        val opened = terminal(openHandle, open, 0u)
        assertRawUri(raw, opened.uris.single())
        assertEquals("false", opened.results.getValue("writable").jsonPrimitive.content)

        val saveHandle = chooserPath("raw_save")
        val save = file(saveHandle, FileChooserMode.SaveFile, buildJsonObject {
            put("current_folder", unixBytes(directory))
            put("current_file", byteJson(rawAbsolute))
            put("current_name", "must-not-replace-current-file.txt")
        })
        val savePrompt = awaitFile(saveHandle)
        assertEquals(raw, savePrompt.parameters.currentFile)
        val saveModel = fileModel(savePrompt)
        val saveState = awaitFiles(saveModel)
        assertEquals(rawDirectory, saveState.directory)
        assertEquals(raw.fileName.toString(), saveState.fileName)
        onOwner { saveModel.confirm { dialogs.complete(saveHandle, PortalDecision.FileChooser(it)) } }
        assertEquals(listOf(raw), awaitFiles(saveModel) { it.overwriteConflicts.isNotEmpty() }.overwriteConflicts)
        onOwner { saveModel.confirmOverwrite { dialogs.complete(saveHandle, PortalDecision.FileChooser(it)) } }
        assertRawUri(raw, terminal(saveHandle, save, 0u).uris.single())

        val batchHandle = chooserPath("raw_batch")
        val newRawName = byteArrayOf(110, 101, 119, 45, 0xfe.toByte(), 46, 116, 120, 116)
        val batch = file(batchHandle, FileChooserMode.SaveFiles, buildJsonObject {
            put("current_folder", unixBytes(rawDirectory))
            put("files", JsonArray(listOf(byteJson(rawName + byteArrayOf(0)), byteJson(newRawName + byteArrayOf(0)))))
        })
        val batchPrompt = awaitFile(batchHandle)
        assertEquals(raw.fileName, batchPrompt.parameters.files.first())
        onOwner {
            dialogs.complete(batchHandle, PortalDecision.FileChooser(FileChooserSelection(
                batchPrompt.parameters.files.map(rawDirectory::resolve), overwriteConfirmed = true,
            )))
        }
        val batchResult = terminal(batchHandle, batch, 0u)
        assertRawUri(raw, batchResult.uris.first())
        assertTrue(batchResult.uris[1].endsWith("/new-%FE.txt"))
        assertTrue(Files.notExists(batchResult.paths[1]), "Returning a save URI must not create a byte-named target")
        assertContentEquals(original, Files.readAllBytes(raw))
    }

    @Test
    fun openFileRevalidatesSingleMultipleAndDirectorySelectionShapes() = chooserWireTest(directory) {
        runningBackend()
        val first = Files.writeString(directory.resolve("first.txt"), "first")
        val second = Files.writeString(directory.resolve("second.txt"), "second")
        val firstDirectory = Files.createDirectory(directory.resolve("first-dir"))
        val secondDirectory = Files.createDirectory(directory.resolve("second-dir"))
        data class Case(val name: String, val multiple: Boolean, val folders: Boolean, val paths: List<Path>, val response: UInt)
        val cases = listOf(
            Case("single", false, false, listOf(first), 0u),
            Case("multi", true, false, listOf(second, first), 0u),
            Case("folder", false, true, listOf(firstDirectory), 0u),
            Case("folders", true, true, listOf(secondDirectory, firstDirectory), 0u),
            Case("too_many", false, false, listOf(first, second), 2u),
            Case("too_many_dirs", false, true, listOf(firstDirectory, secondDirectory), 2u),
            Case("directory_as_file", false, false, listOf(firstDirectory), 2u),
            Case("file_as_directory", false, true, listOf(first), 2u),
            Case("mixed", true, false, listOf(first, firstDirectory), 2u),
            Case("empty", true, false, emptyList(), 2u),
            Case("relative", false, false, listOf(Path.of("first.txt")), 2u),
            Case("missing", false, false, listOf(directory.resolve("missing")), 2u),
        )
        for (case in cases) {
            val handle = chooserPath("shape_${case.name}")
            val pending = file(handle, options = buildJsonObject {
                put("current_folder", unixBytes(directory)); put("multiple", case.multiple); put("directory", case.folders)
            })
            val prompt = awaitFile(handle)
            assertEquals(case.multiple, prompt.parameters.multiple)
            assertEquals(case.folders, prompt.parameters.directory)
            onOwner { dialogs.complete(handle, PortalDecision.FileChooser(FileChooserSelection(case.paths))) }
            val result = terminal(handle, pending, case.response)
            if (case.response == 0u) {
                assertEquals(case.paths, result.paths)
                assertEquals("false", result.results.getValue("writable").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun saveFileAndSaveFilesReturnOrderedNonexistentTargetsWithoutCreatingThem() = chooserWireTest(directory) {
        runningBackend()
        val glob = PortalFileFilter("Text", listOf(PortalFileFilterRule(PortalFileFilterType.Glob, "*.txt")))
        val singleHandle = chooserPath("new_save")
        val single = file(singleHandle, FileChooserMode.SaveFile, buildJsonObject {
            put("modal", false)
            put("accept_label", "Save it")
            put("current_folder", unixBytes(directory))
            put("current_file", unixBytes(directory.resolve("nonexistent-suggestion.txt")))
            put("current_name", "新 文件.txt")
            put("filters", buildJsonArray { add(filterJson(glob)) })
            put("current_filter", filterJson(glob))
            put("choices", chooserChoices())
        })
        val singlePrompt = awaitFile(singleHandle)
        assertFalse(singlePrompt.parameters.modal)
        assertEquals("Save it", singlePrompt.parameters.acceptLabel)
        val singleModel = fileModel(singlePrompt)
        val singleState = awaitFiles(singleModel)
        assertEquals(directory, singleState.directory)
        assertEquals("新 文件.txt", singleState.fileName)
        assertNotNull(singleState.error, "An unusable current_file needs a visible fallback reason")
        onOwner {
            singleModel.setFileName("user edit.txt")
            singleModel.confirm { dialogs.complete(singleHandle, PortalDecision.FileChooser(it)) }
        }
        val saved = terminal(singleHandle, single, 0u)
        assertEquals(listOf(directory.resolve("user edit.txt")), saved.paths)
        assertFalse("writable" in saved.results)
        assertEquals("(sa(us))", saved.variantTypes["current_filter"])
        assertEquals(listOf(listOf("remember", "false"), listOf("quality", "low")), saved.returnedChoices)
        assertTrue(Files.notExists(saved.paths.single()))
        assertTrue(Files.notExists(directory.resolve("nonexistent-suggestion.txt")))

        val names = listOf("z-last.txt", "有 空格.txt", "a-first.txt")
        val batchHandle = chooserPath("new_batch")
        val batch = file(batchHandle, FileChooserMode.SaveFiles, buildJsonObject {
            put("modal", false)
            put("accept_label", "Save all")
            put("current_folder", unixBytes(directory))
            put("files", JsonArray(names.map { byteJson(it.toByteArray(Charsets.UTF_8) + byteArrayOf(0)) }))
            put("choices", chooserChoices())
        })
        val batchPrompt = awaitFile(batchHandle)
        assertFalse(batchPrompt.parameters.modal)
        assertEquals("Save all", batchPrompt.parameters.acceptLabel)
        assertEquals(names.map { Path.of(it) }, batchPrompt.parameters.files)
        val batchModel = fileModel(batchPrompt)
        awaitFiles(batchModel)
        onOwner {
            batchModel.setChoice("quality", "high")
            batchModel.confirm { dialogs.complete(batchHandle, PortalDecision.FileChooser(it)) }
        }
        val savedBatch = terminal(batchHandle, batch, 0u)
        assertEquals(names.map(directory::resolve), savedBatch.paths)
        assertEquals(setOf("uris", "choices"), savedBatch.results.keys)
        assertEquals(mapOf("uris" to "as", "choices" to "a(ss)"), savedBatch.variantTypes)
        assertEquals(listOf(listOf("remember", "false"), listOf("quality", "high")), savedBatch.returnedChoices)
        savedBatch.paths.forEach { assertTrue(Files.notExists(it), "The backend must not create $it") }
    }

    @Test
    fun saveBatchRevalidatesRequestedNameOrderCountCommonFolderAndWriteFlags() = chooserWireTest(directory) {
        runningBackend()
        val other = Files.createDirectory(directory.resolve("other"))
        val expected = listOf(directory.resolve("one.txt"), directory.resolve("two.txt"))
        val selections = listOf(
            FileChooserSelection(expected.reversed()),
            FileChooserSelection(expected.take(1)),
            FileChooserSelection(listOf(expected.first(), other.resolve("two.txt"))),
            FileChooserSelection(listOf(directory.resolve("renamed.txt"), expected.last())),
            FileChooserSelection(expected, writable = true),
        )
        for ((index, selection) in selections.withIndex()) {
            val handle = chooserPath("invalid_batch_$index")
            val reply = file(handle, FileChooserMode.SaveFiles, buildJsonObject {
                put("current_folder", unixBytes(directory)); put("files", fileNamesJson("one.txt", "two.txt"))
            })
            awaitFile(handle)
            onOwner { dialogs.complete(handle, PortalDecision.FileChooser(selection)) }
            terminal(handle, reply, 2u)
        }
        assertTrue(Files.list(directory).use { it.toList() }.all { it == other })
        assertTrue(Files.list(other).use { it.findAny().isEmpty })
    }

    @Test
    fun overwriteRefusalLeavesTheRealRequestPendingAndCancellationNeverModifiesFiles() = chooserWireTest(directory) {
        runningBackend()
        val first = Files.writeString(directory.resolve("existing one.txt"), "first original")
        val second = Files.writeString(directory.resolve("existing two.txt"), "second original")
        val originals = listOf(first, second).associateWith { Files.readAllBytes(it) }
        for (mode in listOf(FileChooserMode.SaveFile, FileChooserMode.SaveFiles)) {
            val handle = chooserPath("refused_${mode.name}")
            val reply = file(handle, mode, buildJsonObject {
                put("current_folder", unixBytes(directory))
                if (mode == FileChooserMode.SaveFile) put("current_file", unixBytes(first))
                else put("files", fileNamesJson(first.fileName.toString(), second.fileName.toString()))
            })
            val model = fileModel(awaitFile(handle))
            awaitFiles(model)
            onOwner { model.confirm { dialogs.complete(handle, PortalDecision.FileChooser(it)) } }
            val conflicts = awaitFiles(model) { it.overwriteConflicts.isNotEmpty() }
            assertEquals(if (mode == FileChooserMode.SaveFile) listOf(first) else listOf(first, second), conflicts.overwriteConflicts)
            onOwner {
                model.rejectOverwrite()
                assertTrue(model.snapshot.value.overwriteConflicts.isEmpty())
                assertTrue(model.snapshot.value.canConfirm)
                model.confirmOverwrite { error("A rejected overwrite must not retain an approvable selection") }
                assertEquals(handle, dialogs.prompt.value?.identity?.handle)
            }
            barrier()
            assertFalse(reply.isCompleted, "Rejecting replacement is not consent and must leave the picker open")
            originals.forEach { (path, bytes) -> assertContentEquals(bytes, Files.readAllBytes(path)) }
            closeRequest(handle)
            terminal(handle, reply, 1u)
            onOwner { dialogs.complete(handle, PortalDecision.FileChooser(FileChooserSelection(listOf(first), overwriteConfirmed = true))) }
            barrier()
            originals.forEach { (path, bytes) -> assertContentEquals(bytes, Files.readAllBytes(path)) }
        }
        val absent = directory.resolve("cancelled new.txt")
        val handle = chooserPath("cancelled_new_save")
        val reply = file(handle, FileChooserMode.SaveFile, buildJsonObject {
            put("current_folder", unixBytes(directory)); put("current_name", absent.fileName.toString())
        })
        awaitFile(handle)
        onOwner { dialogs.cancel(handle) }
        terminal(handle, reply, 1u)
        assertTrue(Files.notExists(absent))
    }

    @Test
    fun backendRejectsUnconfirmedOverwriteAndInvalidChoiceResultsWithoutTouchingTargets() = chooserWireTest(directory) {
        runningBackend()
        val existing = Files.writeString(directory.resolve("existing.txt"), "keep these bytes")
        for (mode in listOf(FileChooserMode.SaveFile, FileChooserMode.SaveFiles)) {
            for (confirmed in listOf(false, true)) {
                val handle = chooserPath("overwrite_${mode.name}_$confirmed")
                val reply = file(handle, mode, buildJsonObject {
                    put("current_folder", unixBytes(directory))
                    if (mode == FileChooserMode.SaveFile) put("current_file", unixBytes(existing))
                    else put("files", fileNamesJson(existing.fileName.toString()))
                })
                awaitFile(handle)
                onOwner { dialogs.complete(handle, PortalDecision.FileChooser(FileChooserSelection(listOf(existing), overwriteConfirmed = confirmed))) }
                terminal(handle, reply, if (confirmed) 0u else 2u)
                assertEquals("keep these bytes", Files.readString(existing))
            }
        }
        val selections = listOf(
            emptyMap(),
            mapOf("remember" to "true"),
            mapOf("remember" to "true", "quality" to "missing"),
            mapOf("remember" to "not-boolean", "quality" to "high"),
            mapOf("remember" to "true", "quality" to "high", "injected" to "value"),
        )
        for ((index, choices) in selections.withIndex()) {
            val handle = chooserPath("invalid_result_choices_$index")
            val reply = file(handle, options = buildJsonObject { put("choices", chooserChoices()) })
            awaitFile(handle)
            onOwner { dialogs.complete(handle, PortalDecision.FileChooser(FileChooserSelection(listOf(existing), choices = choices))) }
            terminal(handle, reply, 2u)
            assertEquals("keep these bytes", Files.readString(existing))
        }
    }

    @Test
    fun effectiveReadWriteAndDirectorySearchPermissionsAreRevalidatedOnTheWire() = chooserWireTest(directory) {
        val unreadable = Files.writeString(directory.resolve("unreadable.txt"), "private")
        val readOnly = Files.writeString(directory.resolve("read-only.txt"), "readable")
        val deniedFolder = Files.createDirectory(directory.resolve("read-only-folder"))
        val unsearchable = Files.createDirectory(directory.resolve("unsearchable"))
        val restored = PosixFilePermissions.fromString("rw-------")
        val restoredDirectory = PosixFilePermissions.fromString("rwx------")
        try {
            Files.setPosixFilePermissions(unreadable, emptySet())
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r--------"))
            Files.setPosixFilePermissions(deniedFolder, PosixFilePermissions.fromString("r-x------"))
            Files.setPosixFilePermissions(unsearchable, PosixFilePermissions.fromString("r--------"))
            assumeFalse(Files.isReadable(unreadable) || Files.isWritable(readOnly) || Files.isWritable(deniedFolder) || Files.isExecutable(unsearchable),
                "This test needs an unprivileged effective UID; DAC-bypassing root cannot demonstrate denied filesystem access")
            runningBackend()
            data class Case(val mode: FileChooserMode, val path: Path, val writable: Boolean = false, val folders: Boolean = false, val response: UInt = 2u)
            val cases = listOf(
                Case(FileChooserMode.OpenFile, unreadable),
                Case(FileChooserMode.OpenFile, readOnly, response = 0u),
                Case(FileChooserMode.OpenFile, readOnly, writable = true),
                Case(FileChooserMode.OpenFile, unsearchable, folders = true),
                Case(FileChooserMode.SaveFile, readOnly),
                Case(FileChooserMode.SaveFile, deniedFolder.resolve("new.txt")),
                Case(FileChooserMode.SaveFiles, deniedFolder.resolve("new.txt")),
            )
            for ((index, case) in cases.withIndex()) {
                val handle = chooserPath("permissions_$index")
                val reply = file(handle, case.mode, buildJsonObject {
                    put("directory", case.folders)
                    if (case.mode == FileChooserMode.SaveFiles) put("files", fileNamesJson("new.txt"))
                })
                awaitFile(handle)
                onOwner { dialogs.complete(handle, PortalDecision.FileChooser(FileChooserSelection(listOf(case.path), writable = case.writable, overwriteConfirmed = true))) }
                terminal(handle, reply, case.response)
            }
            assertTrue(Files.notExists(deniedFolder.resolve("new.txt")))
        } finally {
            Files.setPosixFilePermissions(unreadable, restored)
            Files.setPosixFilePermissions(readOnly, restored)
            Files.setPosixFilePermissions(deniedFolder, restoredDirectory)
            Files.setPosixFilePermissions(unsearchable, restoredDirectory)
        }
        assertEquals("private", Files.readString(unreadable))
        assertEquals("readable", Files.readString(readOnly))
    }

    @Test
    fun fileChooserRejectsWrongOptionVariantTypesAndWrongTopLevelSignaturesBeforeExport() = chooserWireTest(directory) {
        runningBackend()
        val common = mapOf<String, JsonElement>(
            "modal" to JsonPrimitive("true"), "accept_label" to JsonPrimitive(false),
            "current_folder" to JsonPrimitive(directory.toString()), "choices" to explicitVariant("a(ss)", JsonArray(emptyList())),
        )
        for (mode in FileChooserMode.entries) {
            val invalid = common + when (mode) {
                FileChooserMode.OpenFile -> mapOf(
                    "multiple" to JsonPrimitive("true"), "directory" to JsonPrimitive("true"),
                    "filters" to explicitVariant("as", JsonArray(emptyList())), "current_filter" to JsonPrimitive("Text"),
                )
                FileChooserMode.SaveFile -> mapOf(
                    "current_file" to JsonPrimitive("/tmp/file"), "current_name" to JsonPrimitive(false),
                    "filters" to JsonPrimitive("*.txt"), "current_filter" to explicitVariant("as", JsonArray(emptyList())),
                )
                FileChooserMode.SaveFiles -> mapOf("files" to explicitVariant("as", buildJsonArray { add("one.txt") }))
            }
            for ((option, value) in invalid) {
                val handle = chooserPath("type_${mode.name}_$option")
                rejected(handle, file(handle, mode, buildJsonObject {
                    if (mode == FileChooserMode.SaveFiles) put("files", fileNamesJson("one.txt"))
                    put(option, value)
                }))
            }
            val handle = chooserPath("signature_${mode.name}")
            rejected(handle, file(handle, mode, buildJsonObject {
                if (mode == FileChooserMode.SaveFiles) put("files", fileNamesJson("one.txt"))
            }, signature = "ssssa{sv}"), InvalidChooserArgs)
        }
    }

    @Test
    fun malformedUnixBytesNamesFiltersAndChoicesFailAsProtocolArguments() = chooserWireTest(directory) {
        runningBackend()
        val invalidPaths = listOf(
            byteArrayOf(), "/tmp".toByteArray(), "/tmp\u0000\u0000".toByteArray(),
            "/t\u0000mp\u0000".toByteArray(), "relative\u0000".toByteArray(),
        )
        for ((index, bytes) in invalidPaths.withIndex()) {
            for ((mode, option) in listOf(FileChooserMode.OpenFile to "current_folder", FileChooserMode.SaveFile to "current_file")) {
                val handle = chooserPath("bad_path_${mode.name}_$index")
                rejected(handle, file(handle, mode, buildJsonObject { put(option, byteJson(bytes)) }))
            }
        }
        val invalidNames = listOf(
            byteArrayOf(), byteArrayOf(0), ".\u0000".toByteArray(), "..\u0000".toByteArray(),
            "/absolute\u0000".toByteArray(), "one/two\u0000".toByteArray(),
            "missing-nul".toByteArray(), "bad\u0000name\u0000".toByteArray(), "double\u0000\u0000".toByteArray(),
        )
        rejected(chooserPath("missing_names"), file(chooserPath("missing_names"), FileChooserMode.SaveFiles))
        rejected(chooserPath("empty_names"), file(chooserPath("empty_names"), FileChooserMode.SaveFiles, buildJsonObject { put("files", JsonArray(emptyList())) }))
        for ((index, bytes) in invalidNames.withIndex()) {
            val handle = chooserPath("bad_name_$index")
            rejected(handle, file(handle, FileChooserMode.SaveFiles, buildJsonObject { put("files", JsonArray(listOf(byteJson(bytes)))) }))
        }
        for ((index, name) in listOf(".", "..", "one/two").withIndex()) {
            val handle = chooserPath("bad_current_name_$index")
            rejected(handle, file(handle, FileChooserMode.SaveFile, buildJsonObject { put("current_name", name) }))
        }
        val badFilters = listOf(
            buildJsonArray { add(buildJsonArray { add("Unknown rule"); add(buildJsonArray { add(buildJsonArray { add(2); add("*.txt") }) }) }) },
            buildJsonArray { add(buildJsonArray { add("Empty pattern"); add(buildJsonArray { add(buildJsonArray { add(0); add("") }) }) }) },
            buildJsonArray { add(buildJsonArray { add("Bad glob"); add(buildJsonArray { add(buildJsonArray { add(0); add("[") }) }) }) },
            buildJsonArray { add(buildJsonArray { add("Bad MIME"); add(buildJsonArray { add(buildJsonArray { add(1); add("image") }) }) }) },
        )
        for ((index, filters) in badFilters.withIndex()) {
            val handle = chooserPath("bad_filter_$index")
            rejected(handle, file(handle, options = buildJsonObject { put("filters", filters) }))
        }
        val invalidChoices = listOf(
            buildJsonArray { add(choiceJson("", "Empty ID")) },
            buildJsonArray { add(choiceJson("same", "First")); add(choiceJson("same", "Second")) },
            buildJsonArray { add(choiceJson("id", "")) },
            buildJsonArray { add(choiceJson("id", "Bad boolean", selected = "maybe")) },
            buildJsonArray { add(choiceJson("id", "Unknown enum", listOf("one" to "One"), "two")) },
            buildJsonArray { add(choiceJson("id", "Repeated option", listOf("one" to "One", "one" to "Again"), "one")) },
            buildJsonArray { add(choiceJson("id", "Empty option", listOf("" to "Empty"))) },
        )
        for ((index, choices) in invalidChoices.withIndex()) {
            val handle = chooserPath("bad_choices_$index")
            rejected(handle, file(handle, options = buildJsonObject { put("choices", choices) }))
        }
    }

    @Test
    fun appChooserUsesRealDesktopMetadataAndReturnsTheOriginalFrontendIdAndTypedToken() = chooserWireTest(directory) {
        val scanner = metadataScanner(directory)
        assertEquals(listOf("visible.desktop"), scanner.scan().map { it.id }, "Targeted lookup must not relax launcher visibility")
        runningBackend(scanner)
        val ids = listOf("no-display", "visible.desktop", "org.example.DBusOnly", "nested-with-hyphen-tool-name", "missing", "masked")
        for ((index, selectedId) in listOf("no-display", "org.example.DBusOnly", "nested-with-hyphen-tool-name").withIndex()) {
            val handle = chooserPath("metadata_$index")
            val reply = app(handle, ids, buildJsonObject {
                put("modal", false); put("last_choice", selectedId); put("content_type", "text/plain")
                put("uri", "https://example.test/a%20b?q=完整"); put("filename", "有 空格.txt")
                put("activation_token", "incoming-token-is-not-an-approval")
            }, appId = "", parent = "wayland:real-parent-is-tested-by-native-slice")
            val prompt = awaitApp(handle)
            assertEquals(PortalIdentity(handle, "", "wayland:real-parent-is-tested-by-native-slice"), prompt.identity)
            assertEquals(AppChooserParameters(false, selectedId, "text/plain", "https://example.test/a%20b?q=完整", "有 空格.txt", "incoming-token-is-not-an-approval"), prompt.parameters)
            val state = awaitApplications(prompt)
            assertEquals(ids, state.candidates.map { it.id })
            assertEquals(listOf("Shared name", "Shared name"), state.candidates.take(2).map { it.application?.name })
            assertEquals(listOf("no-display-icon", "visible-icon"), state.candidates.take(2).map { it.application?.icon })
            assertEquals("D-Bus only", state.candidates[2].application?.name)
            assertEquals("Nested handler", state.candidates[3].application?.name)
            assertFalse(state.candidates[4].available)
            assertFalse(state.candidates[5].available, "The high-precedence Hidden entry must mask the installed lower entry")
            assertEquals(selectedId, state.selectedId)
            onOwner {
                prompt.model.select("missing")
                prompt.model.select("masked")
                assertEquals(selectedId, prompt.model.selectedChoice()?.id)
                dialogs.complete(handle, PortalDecision.AppChooser(selectedId, WireOnlyToken))
            }
            val result = terminal(handle, reply, 0u)
            assertEquals(setOf("choice", "activation_token"), result.results.keys)
            assertEquals(mapOf("choice" to "s", "activation_token" to "s"), result.variantTypes)
            assertEquals(selectedId, result.results.getValue("choice").jsonPrimitive.content, "A suffix fallback must never change the returned wire ID")
            assertEquals(WireOnlyToken, result.results.getValue("activation_token").jsonPrimitive.content)
        }
    }

    @Test
    fun updateChoicesRemovalRejectsBothStaleApprovalAndImplicitReplacementFirstChoice() = chooserWireTest(directory) {
        runningBackend(metadataScanner(directory))
        for ((index, attemptedId) in listOf("no-display", "visible.desktop").withIndex()) {
            val handle = chooserPath("removed_$index")
            val reply = app(handle, listOf("no-display", "visible.desktop"), buildJsonObject { put("last_choice", "no-display") })
            val prompt = awaitApp(handle)
            assertEquals("no-display", awaitApplications(prompt).selectedId)
            updateChoices(handle, listOf("visible.desktop", "org.example.DBusOnly"))
            onOwner {
                assertNull(prompt.model.state.value.selectedId)
                assertNull(prompt.model.selectedChoice())
                assertFalse(prompt.model.state.value.canConfirm)
            }
            val changed = awaitApplications(prompt)
            assertEquals(listOf("visible.desktop", "org.example.DBusOnly"), changed.candidates.map { it.id })
            assertNull(changed.selectedId, "Enter must not auto-approve the new first row")
            onOwner { dialogs.complete(handle, PortalDecision.AppChooser(attemptedId, WireOnlyToken)) }
            terminal(handle, reply, 2u)
            onOwner {
                prompt.model.select("visible.desktop")
                assertNull(prompt.model.selectedChoice(), "A completed request's model must not accept a late selection")
                dialogs.complete(handle, PortalDecision.AppChooser("visible.desktop", WireOnlyToken))
            }
            barrier()
            onOwner { assertNull(dialogs.prompt.value) }
            expectChooserError(InvalidChooserArgument) { updateChoices(handle, listOf("visible.desktop")) }
        }
    }

    @Test
    fun emptyUnavailableAndUnselectedCandidatesAndBlankActivationTokensCannotSucceed() = chooserWireTest(directory) {
        runningBackend(metadataScanner(directory))
        data class Case(val ids: List<String>, val lastChoice: String?, val attemptedId: String, val token: String = WireOnlyToken)
        val cases = listOf(
            Case(emptyList(), null, "visible.desktop"),
            Case(listOf("missing", "masked"), "missing", "missing"),
            Case(listOf("visible.desktop"), "missing", "visible.desktop"),
            Case(listOf("visible.desktop"), null, "visible.desktop"),
            Case(listOf("visible.desktop"), "visible.desktop", "visible.desktop", "  "),
        )
        for ((index, case) in cases.withIndex()) {
            val handle = chooserPath("unapprovable_$index")
            val reply = app(handle, case.ids, buildJsonObject { case.lastChoice?.let { put("last_choice", it) } })
            val prompt = awaitApp(handle)
            val state = awaitApplications(prompt)
            if (case.token == WireOnlyToken) {
                assertNull(state.selectedId)
                assertFalse(state.canConfirm)
            }
            onOwner { dialogs.complete(handle, PortalDecision.AppChooser(case.attemptedId, case.token)) }
            terminal(handle, reply, 2u)
        }
        val handle = chooserPath("emptied_by_update")
        val reply = app(handle, listOf("visible.desktop"), buildJsonObject { put("last_choice", "visible.desktop") })
        val prompt = awaitApp(handle)
        assertTrue(awaitApplications(prompt).canConfirm)
        updateChoices(handle, emptyList())
        assertTrue(awaitApplications(prompt).candidates.isEmpty())
        onOwner {
            assertNull(prompt.model.selectedChoice())
            dialogs.complete(handle, PortalDecision.AppChooser("visible.desktop", WireOnlyToken))
        }
        terminal(handle, reply, 2u)
    }

    @Test
    fun onlyFrontendMayChooseUpdateOrCloseAndQueuedCloseCannotApproveAnotherRequest() = chooserWireTest(directory) {
        runningBackend(metadataScanner(directory))
        rejected(chooserPath("forged_file"), file(chooserPath("forged_file"), caller = stranger), ChooserAccessDenied)
        rejected(chooserPath("forged_app"), app(chooserPath("forged_app"), listOf("visible.desktop"), caller = stranger), ChooserAccessDenied)
        val activeHandle = chooserPath("active")
        val active = app(activeHandle, listOf("no-display", "visible.desktop"), buildJsonObject { put("last_choice", "no-display") })
        val prompt = awaitApp(activeHandle)
        assertEquals("no-display", awaitApplications(prompt).selectedId)
        expectChooserError(ChooserAccessDenied) { updateChoices(activeHandle, listOf("visible.desktop"), stranger) }
        expectChooserError(ChooserAccessDenied) { closeRequest(activeHandle, stranger) }
        assertEquals("no-display", onOwner { prompt.model.selectedChoice()?.id })

        val queuedHandle = chooserPath("queued")
        val queued = app(queuedHandle, listOf("visible.desktop"), buildJsonObject { put("last_choice", "visible.desktop") })
        awaitRequestExport(queuedHandle)
        expectChooserError(ChooserAccessDenied) { updateChoices(queuedHandle, emptyList(), stranger) }
        expectChooserError(ChooserAccessDenied) { closeRequest(queuedHandle, stranger) }
        updateChoices(queuedHandle, listOf("org.example.DBusOnly"))
        onOwner {
            dialogs.complete(queuedHandle, PortalDecision.AppChooser("org.example.DBusOnly", WireOnlyToken))
            assertEquals(activeHandle, dialogs.prompt.value?.identity?.handle)
        }
        closeRequest(queuedHandle)
        terminal(queuedHandle, queued, 1u)
        onOwner {
            dialogs.complete(queuedHandle, PortalDecision.AppChooser("visible.desktop", WireOnlyToken))
            assertEquals(activeHandle, dialogs.prompt.value?.identity?.handle)
        }
        closeRequest(activeHandle)
        terminal(activeHandle, active, 1u)
        onOwner {
            prompt.model.select("no-display")
            assertNull(prompt.model.selectedChoice())
            dialogs.complete(activeHandle, PortalDecision.AppChooser("no-display", WireOnlyToken))
        }
        barrier()
        onOwner { assertNull(dialogs.prompt.value) }
        expectChooserError(InvalidChooserArgument) { updateChoices(queuedHandle, listOf("visible.desktop")) }
    }

    @Test
    fun appChooserRejectsWrongTypedOptionsAndMalformedChooseAndUpdateSignatures() = chooserWireTest(directory) {
        runningBackend(metadataScanner(directory))
        val invalid = mapOf<String, JsonElement>(
            "modal" to JsonPrimitive("true"), "last_choice" to JsonPrimitive(false),
            "content_type" to JsonPrimitive(false), "uri" to JsonPrimitive(false),
            "filename" to JsonPrimitive(false), "activation_token" to JsonPrimitive(false),
        )
        for ((option, value) in invalid) {
            val handle = chooserPath("bad_app_$option")
            rejected(handle, app(handle, listOf("visible.desktop"), buildJsonObject { put(option, value) }))
        }
        val malformed = chooserPath("bad_app_signature")
        rejected(malformed, app(malformed, listOf("visible.desktop"), signature = "sssasa{sv}"), InvalidChooserArgs)
        expectChooserError(InvalidChooserArgument) { updateChoices(chooserPath("nonexistent_update"), emptyList()) }
        val handle = chooserPath("bad_update_signature")
        val reply = app(handle, listOf("visible.desktop"), buildJsonObject { put("last_choice", "visible.desktop") })
        val prompt = awaitApp(handle)
        assertEquals("visible.desktop", awaitApplications(prompt).selectedId)
        expectChooserError(InvalidChooserArgs) { updateChoices(handle, emptyList(), signature = "sas") }
        assertEquals("visible.desktop", onOwner { prompt.model.selectedChoice()?.id })
        closeRequest(handle)
        terminal(handle, reply, 1u)
    }
}

private class ChooserWireFixture private constructor(
    private val home: Path,
    private val bus: PrivatePortalBus,
    private val wire: PrivatePortalClients,
) {
    val frontend = wire.frontend
    val stranger = wire.stranger
    private val dispatcher = Executors.newSingleThreadExecutor { task -> Thread(task, "chooser-wire-owner") }.asCoroutineDispatcher()
    private val ownerJob = SupervisorJob()
    private val ownerScope = CoroutineScope(dispatcher + ownerJob)
    val dialogs = PortalDialogHost(ownerScope)
    private val models = mutableListOf<FileChooserModel>()
    private var backend: PortalBackendService? = null

    suspend fun <T> onOwner(block: suspend () -> T): T = withContext(dispatcher) { block() }

    suspend fun runningBackend(scanner: DesktopAppScanner? = null) {
        check(backend == null)
        assertEquals(1u, frontend.requestName("org.freedesktop.portal.Desktop"))
        val lookup: suspend (List<String>) -> Map<String, PortalApplicationChoice> = { ids ->
            withContext(Dispatchers.IO) {
                checkNotNull(scanner).lookupMetadata(ids).mapValues { (_, metadata) ->
                    PortalApplicationChoice(metadata.id, metadata.name, metadata.icon)
                }
            }
        }
        onOwner {
            val service = PortalBackendService(ownerScope, dialogs, applicationLookup = if (scanner == null) null else lookup, connectionFactory = bus::connect)
            backend = service
            assertTrue(service.start().isSuccess)
            assertEquals(PortalBackendState.Running, service.state.value)
        }
    }

    fun file(
        handle: String,
        mode: FileChooserMode = FileChooserMode.OpenFile,
        options: JsonObject = JsonObject(emptyMap()),
        caller: PortalBusClient = frontend,
        appId: String = ChooserAppId,
        parent: String = "",
        signature: String = "osssa{sv}",
    ): Deferred<PortalWireMessage> = caller.command("file_chooser") {
        put("mode", mode.name); put("handle", handle); put("app_id", appId); put("parent", parent)
        put("title", "Choose test files"); put("options", options); put("signature", signature)
    }

    fun app(
        handle: String,
        choices: List<String>,
        options: JsonObject = JsonObject(emptyMap()),
        caller: PortalBusClient = frontend,
        appId: String = ChooserAppId,
        parent: String = "",
        signature: String = "ossasa{sv}",
    ): Deferred<PortalWireMessage> = caller.command("app_chooser") {
        put("handle", handle); put("app_id", appId); put("parent", parent)
        put("choices", buildJsonArray { choices.forEach { add(it) } }); put("options", options); put("signature", signature)
    }

    suspend fun updateChoices(handle: String, choices: List<String>, caller: PortalBusClient = frontend, signature: String = "oas") {
        val reply = caller.command("update_choices") {
            put("handle", handle); put("choices", buildJsonArray { choices.forEach { add(it) } }); put("signature", signature)
        }.await()
        assertEquals("", reply.signature)
        assertTrue(reply.values.isEmpty())
    }

    suspend fun awaitFile(handle: String): PortalPrompt.FileChooser = onOwner {
        assertIs<PortalPrompt.FileChooser>(dialogs.prompt.first { it?.identity?.handle == handle })
    }

    suspend fun awaitApp(handle: String): PortalPrompt.AppChooser = onOwner {
        assertIs<PortalPrompt.AppChooser>(dialogs.prompt.first { it?.identity?.handle == handle })
    }

    suspend fun awaitApplications(prompt: PortalPrompt.AppChooser): PortalAppChooserSnapshot = onOwner {
        prompt.model.state.first { !it.loading }
    }

    suspend fun fileModel(prompt: PortalPrompt.FileChooser): FileChooserModel = onOwner {
        FileChooserModel(ownerScope, prompt.parameters, FileChooserFiles(home)).also(models::add)
    }

    suspend fun awaitFiles(model: FileChooserModel, predicate: (FileChooserSnapshot) -> Boolean = { !it.loading }): FileChooserSnapshot = onOwner {
        model.snapshot.first(predicate)
    }

    suspend fun call(
        caller: PortalBusClient,
        path: String,
        iface: String,
        member: String,
        signature: String = "",
        arguments: List<String> = emptyList(),
    ): PortalWireMessage = caller.command("call") {
        put("path", path); put("interface", iface); put("member", member); put("signature", signature)
        put("args", buildJsonArray { arguments.forEach { add(it) } })
    }.await()

    suspend fun closeRequest(handle: String, caller: PortalBusClient = frontend) {
        val reply = call(caller, handle, ChooserRequestInterface, "Close")
        assertEquals("", reply.signature)
        assertTrue(reply.values.isEmpty())
    }

    suspend fun introspect(path: String): String {
        val reply = call(wire.observer, path, "org.freedesktop.DBus.Introspectable", "Introspect")
        assertEquals("s", reply.signature)
        return reply.values.single().jsonPrimitive.content
    }

    suspend fun barrier() {
        assertEquals("", call(frontend, ChooserRoot, "org.freedesktop.DBus.Peer", "Ping").signature)
    }

    suspend fun awaitRequestExport(handle: String) {
        while (true) {
            val xml = try { introspect(handle) } catch (error: DbusFailure) {
                if (error.name !in MissingChooserObject) throw error
                continue
            }
            if (chooserInterface(xml, ChooserRequestInterface) != null) return
        }
    }

    suspend fun assertRequestGone(handle: String) {
        val xml = try { introspect(handle) } catch (error: DbusFailure) {
            assertTrue(error.name in MissingChooserObject, "Unexpected introspection failure: $error")
            null
        }
        if (xml != null) assertNull(chooserInterface(xml, ChooserRequestInterface))
        expectChooserError(*MissingChooserObject.toTypedArray()) { closeRequest(handle) }
    }

    suspend fun terminal(handle: String, pending: Deferred<PortalWireMessage>, response: UInt): PortalWireMessage {
        val reply = pending.await()
        assertEquals("ua{sv}", reply.signature, "The result must be two top-level arguments, never a struct")
        assertEquals(2, reply.values.size)
        assertEquals(response, reply.values[0].jsonPrimitive.content.toUInt())
        if (response != 0u) assertTrue(reply.results.isEmpty(), "A failed or cancelled chooser must not return an approval payload")
        barrier()
        assertEquals(1, wire.replyCount(reply.requestId), "A chooser must emit exactly one terminal method reply")
        assertRequestGone(handle)
        onOwner { assertTrue(dialogs.prompt.value?.identity?.handle != handle) }
        return reply
    }

    suspend fun rejected(handle: String, pending: Deferred<PortalWireMessage>, errorName: String = InvalidChooserArgument) {
        val presented = ownerScope.async { dialogs.prompt.first { it?.identity?.handle == handle } }
        try {
            expectChooserError(errorName) {
                select<PortalWireMessage> {
                    pending.onAwait { it }
                    presented.onAwait { error("A rejected chooser call presented a consent prompt: $handle") }
                }
            }
        } finally {
            presented.cancelAndJoin()
        }
        assertRequestGone(handle)
        onOwner { assertNull(dialogs.prompt.value) }
    }

    suspend fun close() {
        var failure: Throwable? = null
        suspend fun clean(action: suspend () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        clean { onOwner { models.forEach(FileChooserModel::close); backend?.close() ?: dialogs.close() } }
        clean { backend?.let { withTimeout(30.seconds) { it.awaitClosed() } } }
        clean { ownerJob.cancelAndJoin() }
        clean { dispatcher.close() }
        clean { withContext(Dispatchers.IO) { bus.close() } }
        failure?.let { throw it }
    }

    companion object {
        suspend fun open(home: Path): ChooserWireFixture {
            val bus = PrivatePortalBus.start()
            try {
                return ChooserWireFixture(home, bus, PrivatePortalClients.start(bus))
            } catch (error: Throwable) {
                runCatching { bus.close() }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
        }
    }
}

private fun chooserWireTest(home: Path, block: suspend ChooserWireFixture.() -> Unit) = runBlocking {
    val fixture = ChooserWireFixture.open(home)
    var failure: Throwable? = null
    try {
        withTimeout(30.seconds) { fixture.block() }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        withContext(NonCancellable) {
            try { fixture.close() } catch (cleanup: Throwable) {
                if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
            }
        }
    }
}

private val PortalWireMessage.results: JsonObject get() = values[1].jsonObject
private val PortalWireMessage.uris: List<String> get() = results.getValue("uris").jsonArray.map { it.jsonPrimitive.content }
private val PortalWireMessage.paths: List<Path> get() = uris.map { Path.of(URI.create(it)) }
private val PortalWireMessage.variantTypes: Map<String, String> get() = variants.mapValues { it.value.jsonPrimitive.content }
private val PortalWireMessage.returnedChoices: List<List<String>> get() = results.getValue("choices").jsonArray.map { choice -> choice.jsonArray.map { it.jsonPrimitive.content } }

private fun unixBytes(path: Path): JsonArray = byteJson(path.toString().toByteArray(Charsets.UTF_8) + byteArrayOf(0))
private fun byteJson(bytes: ByteArray): JsonArray = JsonArray(bytes.map { JsonPrimitive(it.toInt() and 0xff) })
private fun fileNamesJson(vararg names: String): JsonArray = JsonArray(names.map { byteJson(it.toByteArray(Charsets.UTF_8) + byteArrayOf(0)) })
private fun explicitVariant(signature: String, value: JsonElement): JsonObject = buildJsonObject { put("wire_signature", signature); put("value", value) }

private fun filterJson(filter: PortalFileFilter): JsonArray = buildJsonArray {
    add(filter.name)
    add(buildJsonArray {
        filter.rules.forEach { rule -> add(buildJsonArray { add(if (rule.type == PortalFileFilterType.Glob) 0 else 1); add(rule.pattern) }) }
    })
}

private fun choiceJson(id: String, label: String, options: List<Pair<String, String>> = emptyList(), selected: String = ""): JsonArray = buildJsonArray {
    add(id); add(label)
    add(buildJsonArray { options.forEach { (key, text) -> add(buildJsonArray { add(key); add(text) }) } })
    add(selected)
}

private fun chooserChoices(): JsonArray = buildJsonArray {
    add(choiceJson("remember", "Remember", selected = "false"))
    add(choiceJson("quality", "Quality", listOf("low" to "Low", "high" to "High"), "low"))
}

private fun metadataScanner(root: Path): DesktopAppScanner {
    val user = Files.createDirectories(root.resolve("user-data/applications"))
    val system = Files.createDirectories(root.resolve("system-data/applications"))
    fun entry(base: Path, relative: String, body: String) {
        val target = base.resolve(relative)
        Files.createDirectories(target.parent)
        Files.writeString(target, "[Desktop Entry]\nType=Application\n$body\n")
    }
    entry(user, "visible.desktop", "Name=Shared name\nIcon=visible-icon\nExec=/bin/true")
    entry(user, "no-display.desktop", "Name=Shared name\nIcon=no-display-icon\nExec=/bin/true\nNoDisplay=true")
    entry(user, "org.example.DBusOnly.desktop", "Name=D-Bus only\nDBusActivatable=true\nNoDisplay=true")
    entry(user, "nested-with-hyphen/tool-name.desktop", "Name=Nested handler\nExec=/bin/true\nNoDisplay=true")
    entry(user, "masked.desktop", "Hidden=true")
    entry(system, "masked.desktop", "Name=Must not appear\nExec=/bin/true")
    return DesktopAppScanner(XdgDirs(mapOf(
        "HOME" to root.resolve("home").toString(), "XDG_DATA_HOME" to user.parent.toString(),
        "XDG_DATA_DIRS" to system.parent.toString(), "PATH" to "/usr/bin:/bin", "LANG" to "C",
    )), desktops = listOf("Kons")).also { it.scan() }
}

/** Python, not the implementation's Unix-byte decoder, creates the reference inode. */
private fun createByteNamedFile(directory: Path): Path {
    val process = ProcessBuilder(
        "/usr/bin/python", "-c",
        "import os,sys; p=os.fsencode(sys.argv[1])+b'/raw-\\xff \\xfe.txt'; f=os.open(p,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600); os.write(f,b'original raw bytes'); os.close(f)",
        directory.toString(),
    ).redirectErrorStream(true).start()
    try {
        assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Independent byte-name fixture did not exit")
        assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().use { it.readText() })
    } finally {
        if (process.isAlive) {
            process.destroyForcibly()
            check(process.waitFor(5, TimeUnit.SECONDS)) { "Owned byte-name fixture did not exit" }
        }
        process.inputStream.close()
        process.errorStream.close()
        process.outputStream.close()
    }
    return Files.list(directory).use { it.toList().single() }
}

private fun assertRawUri(expected: Path, uri: String) {
    assertTrue(uri.endsWith("/raw-%FF%20%FE.txt"), "The non-UTF8 filename must survive as original percent-encoded bytes: $uri")
    assertFalse('\ufffd' in uri, "A display replacement character must never become filesystem identity")
    val decoded = Path.of(URI.create(uri))
    assertEquals(expected, decoded)
    assertTrue(Files.isSameFile(expected, decoded))
    assertContentEquals("original raw bytes".toByteArray(), Files.readAllBytes(decoded))
}

private suspend fun expectChooserError(vararg names: String, block: suspend () -> Any?): DbusFailure {
    val failure = try { block(); null } catch (error: Throwable) { error }
    val dbus = assertIs<DbusFailure>(failure, "Expected a real wire error ${names.toList()}")
    assertTrue(dbus.name in names, "Expected ${names.toList()}, got $dbus")
    return dbus
}

private fun assertMethod(iface: Element, name: String, inputTypes: List<String>, outputTypes: List<String>) {
    val method = iface.chooserChildren("method").single { it.getAttribute("name") == name }
    val args = method.chooserChildren("arg")
    assertEquals(inputTypes, args.filter { it.getAttribute("direction") == "in" }.map { it.getAttribute("type") })
    val output = args.filter { it.getAttribute("direction") == "out" }
    assertEquals(outputTypes, output.map { it.getAttribute("type") })
    if (outputTypes.isNotEmpty()) assertEquals(listOf("response", "results"), output.map { it.getAttribute("name") })
}

private fun chooserInterface(xml: String, name: String): Element? {
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }
    val root = factory.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
    return root.chooserChildren("interface").firstOrNull { it.getAttribute("name") == name }
}

private fun Element.chooserChildren(tag: String): List<Element> = buildList {
    var child = firstChild
    while (child != null) {
        if (child is Element && child.tagName == tag) add(child)
        child = child.nextSibling
    }
}

private fun chooserPath(name: String) = "/org/freedesktop/portal/desktop/request/chooser_wire/$name"
private const val ChooserRoot = "/org/freedesktop/portal/desktop"
private const val ChooserAppId = "org.example.ChooserWireClient"
private const val FileChooserInterface = "org.freedesktop.impl.portal.FileChooser"
private const val AppChooserInterface = "org.freedesktop.impl.portal.AppChooser"
private const val ChooserRequestInterface = "org.freedesktop.impl.portal.Request"
private const val InvalidChooserArgument = "org.freedesktop.portal.Error.InvalidArgument"
private const val InvalidChooserArgs = "org.freedesktop.DBus.Error.InvalidArgs"
private const val ChooserAccessDenied = "org.freedesktop.DBus.Error.AccessDenied"
private val MissingChooserObject = setOf("org.freedesktop.DBus.Error.UnknownObject", "org.freedesktop.DBus.Error.UnknownMethod")
// This fixture checks wire shape only. Native activation validity belongs to the native slice.
private const val WireOnlyToken = "wire-only-not-a-native-activation-proof"

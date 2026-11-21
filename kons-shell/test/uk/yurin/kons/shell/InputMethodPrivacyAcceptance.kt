// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package uk.yurin.kons.shell

import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputPurpose
import uk.yurin.kons.inputmethod.ui.ImeTags

/** Captures the real helper's stdin reads without changing protocol bytes or input deadlines. */
internal fun runInputMethodPrivacyAcceptance() {
    assumeTrue(System.getenv("KONS_IME_NATIVE_SMOKE") == "1")
    val originalHome = checkNotNull(System.getProperty("kons.fcitx.home"))
    val source = Path.of(originalHome).toRealPath()
    val protectedContexts = linkedSetOf<Long>()
    val marker = "73914628190542"
    var normalContext = -1L
    val repository = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("gradlew")) }
    val probe = InputMethodCaptureRuntime(source, repository.resolve("kons-shell/test/fixtures/inputmethod/record-helper-input.c"))
    val artifactRoot = System.getenv("KONS_IME_ARTIFACTS")?.let(Path::of)
        ?: repository.resolve("build/native-smoke/input-method")
    val artifacts = Files.createDirectories(artifactRoot.resolve("protected-input"))
    try {
        System.setProperty("kons.fcitx.home", probe.prefix.toString())
        withNativeInputMethod("protected-input") { fixture ->
            val host = fixture.host
            val devices = fixture.devices
            fixture.success { session.inputMethod.setCurrent("pinyin") }
            fixture.command(InputMethodCommand.Global(GlobalInputMethodOperation.Save))
            val client = fixture.client("uk.yurin.kons.ImeProtected", "protected-client")
            val window = fixture.window("uk.yurin.kons.ImeProtected")
            host.focus(window)

            fun recordProtected(): Long {
                host.await("protected target excludes engine input") {
                    session.inputMethod.uiState.value.let {
                        it.target != null && it.contentType.protected && it.preedit == null && it.candidates == null
                    }
                }
                return host.onOwner { assertNotNull(session.inputMethod.uiState.value.target).contextId }
                    .also(protectedContexts::add)
            }
            fun typeMarker() {
                for (digit in marker) host.onOwner {
                    val code = if (digit == '0') 11 else digit - '1' + 2
                    devices.key(code, true)
                    devices.key(code, false)
                }
            }
            fun clearWithRealKeys() {
                fixture.physicalChord(29, 30)
                fixture.physicalChord(14)
            }
            fun tapPrivateKey(): String {
                host.onOwner { session.inputMethod.requestPanelVisible(true) }
                val numeric = host.onOwner {
                    session.inputMethod.uiState.value.contentType.purpose in setOf(InputPurpose.Pin, InputPurpose.Number, InputPurpose.Digits)
                }
                fixture.tapTag(if (numeric) "ime-keypad-${0xffb7}" else "ime-key-q")
                return if (numeric) "7" else "q"
            }

            // Actual v3 password, PIN, hidden-text and sensitive-data declarations.
            for ((hints, purpose) in listOf(0 to 8, 0 to 9, 64 to 0, 128 to 0)) {
                client.command("im-content 0 $hints $purpose")
                client.command("im-enable 0")
                fixture.awaitEditable()
                recordProtected()
                clearWithRealKeys()
                fixture.awaitClient(client, "protected native editor cleared") { it.isEmpty() }
                typeMarker()
                fixture.awaitClient(client, "protected native physical text") { it == marker }
                val suffix = tapPrivateKey()
                fixture.awaitClient(client, "protected native OSK text") { it == marker + suffix }
                host.onOwner { assertTrue(session.inputMethod.uiState.value.candidates == null) }
                fixture.tapTag(ImeTags.Hide)
            }

            // Both real Compose edit APIs, including all protected numeric variants.
            val types = listOf(KeyboardType.Password, KeyboardType.NumberPassword, KeyboardType.PasswordVisible,
                KeyboardType.DecimalPassword, KeyboardType.NumberPasswordSigned, KeyboardType.DecimalPasswordSigned)
            for (type in types) {
                host.onOwner { fixture.editors.keyboardType = type; fixture.editors.shown = true }
                for (modern in listOf(false, true)) {
                    host.awaitRecording()
                    val tag = if (modern) "ime-native-state" else "ime-native-legacy"
                    val previous = host.onOwner { session.inputMethod.uiState.value.target }
                    host.clickTag(tag, devices)
                    host.await("protected $type/$modern editor owns the new session") {
                        tagNode(tag)?.config?.getOrNull(SemanticsProperties.Focused) == true &&
                            session.inputMethod.uiState.value.target != null && session.inputMethod.uiState.value.target != previous
                    }
                    host.awaitRecording()
                    recordProtected()
                    fixture.physicalChord(29, 30)
                    host.await("Ctrl+A selects the protected $type/$modern editor") {
                        val selection = if (modern) fixture.editors.modern.selection else fixture.editors.legacy.selection
                        val length = if (modern) fixture.editors.modern.text.length else fixture.editors.legacy.text.length
                        selection.min == 0 && selection.max == length
                    }
                    // Legacy controlled fields receive their new selection during recomposition.
                    host.awaitRecording()
                    fixture.physicalChord(14)
                    host.await("protected $type/$modern Compose editor cleared") {
                        if (modern) fixture.editors.modern.text.isEmpty() else fixture.editors.legacy.text.isEmpty()
                    }
                    typeMarker()
                    host.await("protected Compose physical text") {
                        if (modern) fixture.editors.modern.text.toString() == marker else fixture.editors.legacy.text == marker
                    }
                    val suffix = tapPrivateKey()
                    host.await("protected Compose OSK text") {
                        if (modern) fixture.editors.modern.text.toString() == marker + suffix
                        else fixture.editors.legacy.text == marker + suffix
                    }
                    fixture.tapTag(ImeTags.Hide)
                }
            }

            host.onOwner { fixture.editors.shown = false }
            host.awaitRecording()
            host.focus(window)
            client.command("sync")
            client.command("im-enable 0")
            fixture.awaitEditable()
            recordProtected()
            clearWithRealKeys()
            fixture.awaitClient(client, "secret removed before changing content purpose") { it.isEmpty() }
            fixture.command(InputMethodCommand.Global(GlobalInputMethodOperation.Save))

            // Positive control: the recorder must observe real non-protected key frames.
            client.command("im-content 0 0 0")
            fixture.awaitEditable()
            host.await("ordinary target restored") { !session.inputMethod.uiState.value.contentType.protected }
            normalContext = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target).contextId }
            fixture.typeNihao()
            fixture.awaitNihao()
            fixture.selectFirstCandidate()
            assertEquals("你好", fixture.value(client, 0))
            host.capture(fixture.artifacts.resolve("protected-input-positive-control.png"))
        }
        val destination = assertNotNull(artifacts)
        val requests = readCapturedInputRequests(probe.capture)
        val barriers = requests.indices.filter { requests[it]["type"]?.jsonPrimitive?.content == "save" }
        assertEquals(2, barriers.size, "Both transport barriers must be captured")
        for (request in requests.subList(barriers[0] + 1, barriers[1])) {
            assertEquals(0L, request.getValue("contextId").jsonPrimitive.long,
                "No context/key/surrounding operation may be serialized during protected editing")
        }
        assertTrue(requests.none { it.getValue("contextId").jsonPrimitive.long in protectedContexts })
        assertTrue(requests.any {
            it["type"]?.jsonPrimitive?.content == "key" && it.getValue("contextId").jsonPrimitive.long == normalContext
        }, "Positive control must include actual helper key requests")
        assertFalse(requests.any { containsSecret(it, marker) })
        val markerBytes = marker.toByteArray()
        val history = Files.createTempDirectory(destination, "private-history-")
        Files.walk(probe.data).use { paths ->
            paths.filter { Files.isRegularFile(it) }.forEach { path ->
                check(!Files.isSymbolicLink(path)) { "Unexpected link in private history: $path" }
                assertFalse(Files.readAllBytes(path).containsBytes(markerBytes), "Protected text appeared in private history: $path")
                val copy = history.resolve(probe.data.relativize(path))
                Files.createDirectories(copy.parent)
                Files.copy(path, copy)
            }
        }
        Files.writeString(destination.resolve("protected-input-evidence.json"), buildJsonObject {
            put("protectedContexts", JsonArray(protectedContexts.map(::JsonPrimitive)))
            put("normalContext", normalContext)
            put("requests", JsonArray(requests))
            put("protectedRequestCount", 0)
            put("helper", probe.realHelper.toString())
            put("helperSource", source.resolve("bin/kons-fcitx5").toString())
            put("privateHistory", history.toString())
        }.toString())
    } finally {
        System.setProperty("kons.fcitx.home", originalHome)
        try {
            if (Files.isRegularFile(probe.capture)) {
                Files.copy(probe.capture, artifacts.resolve("helper-stdin.bin"), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { probe.close() }
    }
}

private class InputMethodCaptureRuntime(source: Path, recorderSource: Path) : AutoCloseable {
    private val root = Files.createTempDirectory("kons-ime-capture-")
    val prefix: Path = Files.createDirectory(root.resolve("runtime"))
    val data: Path = Files.createDirectory(root.resolve("data"))
    val capture: Path = root.resolve("stdin.bin")
    val realHelper: Path = prefix.resolve("bin/kons-fcitx5-real")

    init {
        val recorder = root.resolve("record-helper-input.so")
        runPortalCommand(listOf("cc", "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-Werror",
            recorderSource.toString(), "-o", recorder.toString(), "-ldl"))
        val config = Files.createDirectory(root.resolve("config"))
        val cache = Files.createDirectory(root.resolve("cache"))
        for (path in listOf(root, prefix, config, data, cache)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        }
        Files.createSymbolicLink(prefix.resolve("lib"), source.resolve("lib"))
        Files.createSymbolicLink(prefix.resolve("share"), source.resolve("share"))
        val executable = Files.createDirectory(prefix.resolve("bin")).resolve("kons-fcitx5")
        Files.copy(source.resolve("bin/kons-fcitx5"), realHelper)
        Files.setPosixFilePermissions(realHelper, PosixFilePermissions.fromString("rwx------"))
        Files.writeString(executable, """
            #!/bin/sh
            export XDG_CONFIG_HOME=${quote(config)} FCITX_CONFIG_HOME=${quote(config.resolve("fcitx5"))}
            export XDG_DATA_HOME=${quote(data)} FCITX_DATA_HOME=${quote(data.resolve("fcitx5"))}
            export XDG_CACHE_HOME=${quote(cache)}
            export LD_PRELOAD=${quote(recorder)} KONS_IME_INPUT_CAPTURE=${quote(capture)}
            exec ${quote(realHelper)} "${'$'}@"
        """.trimIndent() + "\n")
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"))
    }

    override fun close() {
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
    private fun quote(path: Path): String = "'" + path.toString().replace("'", "'\"'\"'") + "'"
}

private fun readCapturedInputRequests(path: Path): List<JsonObject> {
    val input = DataInputStream(ByteArrayInputStream(Files.readAllBytes(path)))
    val requests = ArrayList<JsonObject>()
    while (input.available() != 0) {
        check(input.available() >= 4) { "Truncated helper frame header" }
        val size = input.readInt()
        check(size in 1..1_048_576 && size <= input.available()) { "Truncated helper frame body" }
        val bytes = ByteArray(size)
        input.readFully(bytes)
        val request = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
        check(request["kind"]?.jsonPrimitive?.content == "request")
        requests += request
    }
    return requests
}

private fun containsSecret(value: JsonElement, marker: String): Boolean = when (value) {
    is JsonObject -> value.values.any { containsSecret(it, marker) }
    is JsonArray -> value.any { containsSecret(it, marker) }
    is JsonPrimitive -> value.isString && marker in value.content
}

private fun ByteArray.containsBytes(needle: ByteArray): Boolean {
    if (size < needle.size) return false
    for (start in 0..size - needle.size) {
        var offset = 0
        while (offset < needle.size && this[start + offset] == needle[offset]) offset++
        if (offset == needle.size) return true
    }
    return false
}

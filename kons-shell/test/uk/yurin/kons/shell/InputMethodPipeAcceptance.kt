// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodError
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.shell.applets.inputmethod.InputMethodApplet

/**
 * Interposes only the test-owned helper pipe: a relay forwards every real byte
 * verbatim until a parent-controlled gate, then releases just two bytes of the
 * next helper frame's actual four-byte header. The live compositor must surface
 * the truncation as Unavailable while native routing keeps working.
 */
internal fun runInputMethodPipeAcceptance() {
    // Routine suite runs opt out before staging any private prefix.
    assumeTrue(System.getenv("KONS_IME_NATIVE_SMOKE") == "1")
    check(System.getenv("WLR_BACKENDS") in setOf("headless", "wayland"))
    val originalHome = checkNotNull(System.getProperty("kons.fcitx.home"))
    val source = Path.of(originalHome).toRealPath()
    val repository = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("gradlew")) }
    val python = Path.of(System.getenv("KONS_IME_PIPE_PYTHON") ?: "/usr/bin/python3")
    check(Files.isExecutable(python)) {
        "Pipe acceptance needs a real Python interpreter; set KONS_IME_PIPE_PYTHON: $python"
    }
    val relay = System.getenv("KONS_IME_FIXTURES")?.let { Path.of(it).resolve("helper-stdout-relay.py") }
        ?: repository.resolve("kons-shell/test/fixtures/inputmethod/helper-stdout-relay.py")
    check(Files.isRegularFile(relay)) { "Missing input-method relay fixture: $relay" }
    val artifactRoot = System.getenv("KONS_IME_ARTIFACTS")?.let(Path::of)
        ?: repository.resolve("build/native-smoke/input-method")
    val artifacts = Files.createDirectories(artifactRoot.resolve("pipe-truncation"))
    val runtime = InputMethodPipeRuntime(source, python, relay)
    val baseline = ProcessHandle.current().descendants().use { descendants ->
        descendants.map(ProcessHandle::pid).toList().toSet()
    }
    var failure: InputMethodError? = null
    var liveContext = -1L
    try {
        System.setProperty("kons.fcitx.home", runtime.prefix.toString())
        withNativeInputMethod("pipe-truncation") { fixture ->
            val host = fixture.host
            val devices = fixture.devices
            fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
            fixture.success { session.inputMethod.setCurrent("pinyin") }
            val client = fixture.client("uk.yurin.kons.ImePipe", "pipe-client")
            val window = fixture.window("uk.yurin.kons.ImePipe")
            host.focus(window)
            client.command("sync")
            client.command("im-enable 0")
            fixture.awaitEditable()
            fixture.typeNihao()
            fixture.awaitNihao()
            host.capture(fixture.artifacts.resolve("composing-nihao.png"))

            // Extend the real composition with a held physical key while the
            // live Pinyin candidates remain visible.
            val heldPreedit = host.onOwner {
                session.inputMethod.uiState.value.preedit?.text.also { devices.key(23, true) }
            }
            host.await("held physical key extends the live composition") {
                session.inputMethod.uiState.value.preedit?.text?.isNotEmpty() == true &&
                    session.inputMethod.uiState.value.preedit?.text != heldPreedit &&
                    session.inputMethod.uiState.value.candidates != null
            }
            host.capture(fixture.artifacts.resolve("held-key-candidates.png"))
            liveContext = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target).contextId }

            // Flush the prior global exchange, then arm the relay's gate: the
            // next frame out of the real helper is the input frame for this key.
            fixture.command(InputMethodCommand.Global(GlobalInputMethodOperation.Save))
            runtime.arm()
            host.onOwner { devices.key(24, true) }

            host.await("the truncated helper frame reports Unavailable") {
                val state = session.inputMethod.uiState.value
                if (state.availability == InputMethodAvailability.Unavailable) {
                    failure = state.error
                    true
                } else false
            }
            host.await("the fault clears live candidates and preedit") {
                session.inputMethod.uiState.value.candidates?.items.isNullOrEmpty() &&
                    session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty()
            }
            host.onOwner { devices.key(24, false); devices.key(23, false) }
            host.await("the orphan releases leave the delivery barrier") {
                session.portal.platform.canPresentPortalModal.value
            }

            fixture.tapTag("topbar-applet-${InputMethodApplet.id}")
            fixture.awaitTag("applet-popover-surface")
            host.await("the engine selector shows the truncation reason") {
                semanticsNode { node ->
                    node.config.getOrNull(SemanticsProperties.Text)
                        ?.any { it.text.contains(assertNotNull(failure?.message)) } == true
                } != null
            }
            host.capture(fixture.artifacts.resolve("unavailable-selector.png"))
            fixture.tapTag("topbar-applet-${InputMethodApplet.id}")
            host.await("the engine selector closes") { tagNode("applet-popover-surface") == null }

            // The compositor keeps raw routing: a fresh key's press/release pair
            // is native, and plain text resumes without any stale character.
            host.onOwner { devices.key(48, true); devices.key(48, false) }
            fixture.awaitClient(client, "a new raw key resumes plain text") { it == "b" }
            val editor = fixture.state(client, 0)
            assertEquals("b", editor.getValue("value").jsonPrimitive.content)
            assertEquals("", editor.getValue("preedit").jsonPrimitive.content)
            host.capture(fixture.artifacts.resolve("post-truncation-frame.png"))

            val log = Files.readString(fixture.artifacts.resolve("pipe-client.log.stdout"))
            assertTrue(log.lineSequence().any { it == "KEY 48 1" },
                "The new raw press must reach the client after the failure")
            assertTrue(log.lineSequence().any { it == "KEY 48 0" },
                "The new raw release must reach the client after the failure")
            for (code in listOf(23, 24)) {
                assertFalse(log.lineSequence().any { it.startsWith("KEY $code ") },
                    "An engine-held key $code leaked to the client around the truncation")
            }
            assertEquals(0, fixture.commits("pipe-client", "b"), "The raw key must not double as a commit")
        }

        // The relay must have retained the complete real frame it truncated.
        val frame = assertNotNull(
            if (Files.isRegularFile(runtime.evidenceFile)) Files.readAllBytes(runtime.evidenceFile) else null,
            "The relay must retain the complete helper frame it truncated")
        assertTrue(frame.size > 4, "The retained frame must include its full four-byte header")
        val declared = ByteBuffer.wrap(frame, 0, 4).int
        assertEquals(frame.size - 4, declared, "The retained frame's declared length must match its real body")
        val envelope = Json.parseToJsonElement(frame.decodeToString(4)).jsonObject
        assertEquals(liveContext, envelope.getValue("contextId").jsonPrimitive.long,
            "The truncated frame must belong to the live input context")
        assertEquals(InputMethodErrorCode.InvalidMessage, failure?.code)
        Files.writeString(artifacts.resolve("pipe-truncation-evidence.json"), buildJsonObject {
            put("truncatedFrame", Json.parseToJsonElement(frame.decodeToString(4)))
            put("declaredLength", declared)
            put("forwardedHeaderBytes", 2)
            put("contextId", liveContext)
            put("failureCode", failure?.code?.name)
            put("failureMessage", failure?.message)
            put("realHelper", runtime.realHelper.toString())
            put("relayScript", relay.toString())
        }.toString())

        // Neither the owned relay nor the real helper may linger past teardown.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        var descendants: List<ProcessHandle>
        do {
            descendants = ProcessHandle.current().descendants().use { stream ->
                stream.filter { process ->
                    process.pid() !in baseline && process.info().command().orElse("").let { command ->
                        command.contains(runtime.realHelper.toString()) || command.contains("helper-stdout-relay")
                    }
                }.toList()
            }
            if (descendants.isEmpty()) break
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        assertTrue(descendants.isEmpty(), "The relay and real helper must be reaped: $descendants")
    } finally {
        System.setProperty("kons.fcitx.home", originalHome)
        try {
            if (Files.isRegularFile(runtime.evidenceFile)) {
                Files.copy(runtime.evidenceFile, artifacts.resolve("truncated-helper-frame.bin"),
                    StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { runtime.close() }
    }
}

/**
 * Private staging: the real helper ELF runs at bin/kons-fcitx5-real under a
 * temporary prefix so /proc/self/exe still validates against --prefix, while
 * bin/kons-fcitx5 is this test's relay wrapper over its stdout.
 */
private class InputMethodPipeRuntime(source: Path, python: Path, relay: Path) : AutoCloseable {
    private val root = Files.createTempDirectory("kons-ime-pipe-")
    val prefix: Path = Files.createDirectory(root.resolve("prefix"))
    private val config: Path = Files.createDirectory(root.resolve("config"))
    private val data: Path = Files.createDirectory(root.resolve("data"))
    private val cache: Path = Files.createDirectory(root.resolve("cache"))
    val gate: Path = root.resolve("truncate.gate")
    val evidenceFile: Path = root.resolve("truncated-frame.bin")
    val realHelper: Path = prefix.resolve("bin/kons-fcitx5-real")

    init {
        for (path in listOf(root, prefix, config, data, cache)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        }
        Files.createSymbolicLink(prefix.resolve("lib"), source.resolve("lib"))
        Files.createSymbolicLink(prefix.resolve("share"), source.resolve("share"))
        val executable = Files.createDirectory(prefix.resolve("bin")).resolve("kons-fcitx5")
        Files.setPosixFilePermissions(executable.parent, PosixFilePermissions.fromString("rwx------"))
        Files.copy(source.resolve("bin/kons-fcitx5"), realHelper)
        Files.setPosixFilePermissions(realHelper, PosixFilePermissions.fromString("rwx------"))
        Files.writeString(executable, """
            #!/bin/sh
            export XDG_CONFIG_HOME=${quote(config)} FCITX_CONFIG_HOME=${quote(config.resolve("fcitx5"))}
            export XDG_DATA_HOME=${quote(data)} FCITX_DATA_HOME=${quote(data.resolve("fcitx5"))}
            export XDG_CACHE_HOME=${quote(cache)}
            export KONS_IM_RELAY_GATE=${quote(gate)} KONS_IM_RELAY_EVIDENCE=${quote(evidenceFile)}
            exec ${quote(python)} ${quote(relay)} ${quote(realHelper)} "${'$'}@"
        """.trimIndent() + "\n")
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"))
    }

    fun arm() = Files.writeString(gate, "truncate the next helper frame after two header bytes\n")

    override fun close() {
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }

    private fun quote(path: Path): String = "'" + path.toString().replace("'", "'\"'\"'") + "'"
}

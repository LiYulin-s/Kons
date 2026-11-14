package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.freedesktop.dbus.types.UInt32
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.LocalCaptureService
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.wlroots.WlrootsBackend

/** Real installed Flatpak identity, host input and Documents/PipeWire isolation.
 * --sandbox requires driver.py prepare first; missing prerequisites never pass
 * through the host Registry or become an explicit-run assumption/skip.
 */
@OptIn(InternalComposeUiApi::class)
class PortalSandboxNativeSmokeTest {
    @Test
    fun installedFlatpakReadsOnlyConsentedDocumentsAndItsRestrictedRealVideoNode() {
        assumeTrue(System.getenv("KONS_PORTAL_SANDBOX_SMOKE") == "1")
        val environment = sandboxEnvironment()
        val prepared = Path.of(checkNotNull(environment["KONS_PORTAL_SANDBOX_PREPARED"]) {
            "--sandbox must run sandbox/driver.py prepare and provide KONS_PORTAL_SANDBOX_PREPARED"
        }).toAbsolutePath()
        check(Files.isRegularFile(prepared)) { "Missing prepared private Flatpak deployment: $prepared" }
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val fixtures = repo.resolve("kons-shell/test/fixtures/portal")
        val sandbox = fixtures.resolve("sandbox")
        val artifactRoot = Files.createDirectories(repo.resolve("build/native-smoke/portals/sandbox"))
        val artifacts = Files.createTempDirectory(artifactRoot, "run-")
        Files.writeString(artifactRoot.resolve("latest.txt"), "$artifacts\n")
        val processes = ArrayList<PortalProcess>()
        val ownedFiles = ArrayList<Path>()
        val ownerFailure = AtomicReference<Throwable?>()
        val nativeBackend = AtomicReference<WlrootsBackend?>()
        val ready = CompletableFuture<SandboxHost>()
        val draws = AtomicLong()
        var owner: Thread? = null
        var host: SandboxHost? = null
        var input: NativePortalDevices? = null
        var observer: DesktopBus? = null
        var wire: PortalProcess? = null
        var decoyPath: String? = null
        var decoyStream: JsonArray? = null
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        try {
            val client = compilePortalClient(repo, artifacts)
            val inputs = Files.createTempDirectory(Path.of(environment.getValue("HOME")), "portal-sandbox-inputs-")
            ownedFiles.add(inputs)
            val selected = Files.writeString(inputs.resolve("有 空格.txt"), "Actual selected host document: 文档 with spaces\n", CREATE_NEW)
                .also(ownedFiles::add)
            val unselected = Files.writeString(inputs.resolve("not-selected.txt"), "This host secret must stay inaccessible\n", CREATE_NEW)
                .also(ownedFiles::add)
            val selectedBytes = Files.readAllBytes(selected)
            val unselectedBytes = Files.readAllBytes(unselected)
            val applications = Files.createDirectories(Path.of(environment.getValue("XDG_DATA_HOME")).resolve("applications"))
            for ((id, label) in listOf(SOURCE to "Native sandbox video source", DECOY to "Separate host capture requester")) {
                val entry = applications.resolve("$id.desktop")
                Files.writeString(entry, "[Desktop Entry]\nType=Application\nName=$label\nExec=$client $id\nTerminal=false\n", CREATE_NEW)
                ownedFiles.add(entry)
            }
            val routing = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "sandbox-portals-")
                .also(ownedFiles::add)
            for ((from, to) in listOf("kons-sandbox.portal" to "kons.portal", "portals.conf" to "portals.conf")) {
                val target = routing.resolve(to)
                Files.copy(sandbox.resolve(from), target)
                ownedFiles.add(target)
            }
            environment["XDG_DESKTOP_PORTAL_DIR"] = routing.toString()
            val bus = DesktopBus.connect(environment.getValue("DBUS_SESSION_BUS_ADDRESS")).also { observer = it }
            for (name in listOf(FRONTEND, BACKEND, DOCUMENTS, PERMISSION_STORE)) {
                assertNull(bus.getNameOwner(name), "Sandbox acceptance must not reuse or replace an existing $name owner")
            }
            owner = thread(name = "kons-portal-sandbox-owner") {
                try {
                    runCompose {
                        val backend = LocalWlroots.current
                        nativeBackend.set(backend)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val capture = LocalCaptureService.current
                        val session = rememberShellSession()
                        SideEffect { ready.complete(SandboxHost(NativePortalHost(backend, graphics, session, draws, ownerFailure), capture)) }
                        Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                            KonsShell(ShellPreview.None, session)
                        }
                    }
                } catch (error: Throwable) {
                    ownerFailure.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                }
            }
            val media = ready.get(30, TimeUnit.SECONDS).also { host = it }
            val native = media.native
            native.await("sandbox backend and real input readiness") {
                session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value
            }
            val devices = native.onOwner { NativePortalDevices(backend) }.also { input = it }
            environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
            fun service(executable: String, name: String, label: String) {
                val observed = CompletableFuture<String>()
                bus.subscribeSignal("org.freedesktop.DBus", "NameOwnerChanged", "/org/freedesktop/DBus", "org.freedesktop.DBus") { call ->
                    if (call.string(0) == name && call.string(2).isNotEmpty()) observed.complete(call.string(2))
                }.use {
                    assertNull(bus.getNameOwner(name))
                    val process = PortalProcess(listOf(executable), environment, artifacts.resolve("$label.log")).also(processes::add)
                    val unique = observed.get(30, TimeUnit.SECONDS)
                    bus.callBlocking("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetConnectionUnixProcessID", "s", listOf(unique)).use { reply ->
                        assertEquals(process.pid, (reply.values.single() as UInt32).toLong(), "Only the explicitly owned official process may acquire $name")
                    }
                }
            }
            service("/usr/lib/xdg-permission-store", PERMISSION_STORE, "permission-store")
            service("/usr/lib/xdg-document-portal", DOCUMENTS, "documents")
            service("/usr/lib/xdg-desktop-portal", FRONTEND, "frontend")
            val source = PortalProcess(listOf(client.toString(), SOURCE), environment, artifacts.resolve("source.log")).also(processes::add)
            source.awaitLine { it == "READY $SOURCE" }
            native.await("real native sandbox capture source") { session.windows.any { it.appId == SOURCE && it.isMapped } }
            val window = native.onOwner { session.windows.single { it.appId == SOURCE }.id }
            native.focus(window)
            source.command("color ff123456")
            source.command("animate on")
            val captureSource = CaptureSource.Window(window)
            native.await("actual source tree in the capture inventory") { media.capture.inventory.value.sources.any { it.source == captureSource } }

            fun chooseStream(handle: String, appId: String, label: String) {
                native.await("$appId source-selection UI and real preview") {
                    val prompt = session.portal.dialogs.prompt.value as? PortalPrompt.ScreenCast
                    prompt?.identity?.handle == handle && prompt.identity.appId == appId && session.portal.keyboardFocusReady &&
                        prompt.model.state.value.choices.any { it.snapshot.source == captureSource && it.preview != null }
                }
                native.capture(artifacts.resolve("$label-consent.png"))
                native.revealAndClickTag("portal-screencast-choice-window-${window.value}", devices)
                native.revealAndClickTag("portal-screencast-confirm", devices)
                native.await("$appId sharing consent removed") { session.portal.dialogs.prompt.value == null }
            }
            fun success(process: PortalProcess, id: String): JsonObject = process.awaitJson("response", id).also {
                assertEquals(0, it.getValue("response").jsonPrimitive.int)
            }
            fun decoyAlive(arguments: JsonObject): JsonObject {
                val stream = assertNotNull(decoyStream)
                val serial = stream[1].jsonObject.getValue("pipewire-serial").jsonPrimitive.content
                assertEquals(stream[0].jsonPrimitive.content, arguments.getValue("node_id").jsonPrimitive.content)
                assertEquals(serial, arguments.getValue("serial").jsonPrimitive.content)
                native.onOwner { assertTrue(session.portal.sharing.value.any { it.sessionHandle == decoyPath }) }
                // Inspect the runner's private daemon, not the sandbox FD, to prove
                // that absence from the restricted registry isn't a dead-node test.
                val nodes = Json.parseToJsonElement(runPortalCommand(listOf("pw-dump"), environment)).jsonArray
                assertTrue(nodes.any { value ->
                    val node = value.jsonObject
                    node["id"]?.jsonPrimitive?.content == stream[0].jsonPrimitive.content &&
                        node["type"]?.jsonPrimitive?.content == "PipeWire:Interface:Node" &&
                        node["info"]?.jsonObject?.get("props")?.jsonObject?.get("object.serial")?.jsonPrimitive?.content == serial
                }, "The other application's unapproved source must really exist in the private PipeWire core")
                return buildJsonObject { put("active", true); put("node_id", stream[0]); put("serial", stream[1].jsonObject.getValue("pipewire-serial")) }
            }
            PortalProcess(listOf("/usr/bin/python", sandbox.resolve("driver.py").toString(), "run",
                "--prepared", prepared.toString(), "--artifacts", artifacts.toString(),
                "--selected-file", selected.toString(), "--unselected-file", unselected.toString()), environment,
                artifacts.resolve("sandbox-driver.log")).use { driver ->
                var completed = false
                while (!completed) {
                    val message = Json.parseToJsonElement(driver.awaitLine { true }).jsonObject
                    when (message.getValue("event").jsonPrimitive.content) {
                        "error" -> error("Sandbox driver failed: $message")
                        "sandbox-result" -> {
                            assertTrue(message.getValue("ok").jsonPrimitive.boolean)
                            assertTrue(message.getValue("executed").jsonPrimitive.boolean)
                            assertFalse(message.getValue("host_registry_used").jsonPrimitive.boolean)
                            Files.writeString(artifacts.resolve("observed-result.json"), message.toString())
                            completed = true
                        }
                        "action" -> {
                            val arguments = message.getValue("arguments").jsonObject
                            try {
                                val result = when (message.getValue("action").jsonPrimitive.content) {
                                    "start-decoy" -> {
                                        check(wire == null) { "Decoy must be created exactly once" }
                                        val frontend = PortalProcess(listOf("/usr/bin/python", fixtures.resolve("media-frontend-client.py").toString(),
                                            "--consumer", arguments.getValue("consumer_binary").jsonPrimitive.content), environment,
                                            artifacts.resolve("decoy-client.log")).also { wire = it; processes.add(it) }
                                        frontend.awaitJson("ready")
                                        frontend.send(buildJsonObject { put("op", "register"); put("id", "decoy_register"); put("app_id", DECOY) }.toString())
                                        assertFalse(frontend.awaitJson("registered", "decoy_register").getValue("registry_is_sandbox_proof").jsonPrimitive.boolean)
                                        frontend.send(buildJsonObject { put("op", "create"); put("id", "decoy_create"); put("session", "decoy_session") }.toString())
                                        decoyPath = success(frontend, "decoy_create").getValue("results").jsonObject.getValue("session_handle").jsonPrimitive.content
                                        frontend.send(buildJsonObject {
                                            put("op", "select"); put("id", "decoy_select"); put("session", "decoy_session")
                                            put("options", buildJsonObject { put("types", 2); put("multiple", false); put("cursor_mode", 1) })
                                        }.toString())
                                        success(frontend, "decoy_select")
                                        frontend.send(buildJsonObject { put("op", "start"); put("id", "decoy_start"); put("session", "decoy_session") }.toString())
                                        val sent = frontend.awaitJson("sent", "decoy_start")
                                        chooseStream(sent.getValue("handle").jsonPrimitive.content, DECOY, "decoy")
                                        val streams = success(frontend, "decoy_start").getValue("results").jsonObject.getValue("streams").jsonArray
                                        assertEquals(1, streams.size)
                                        decoyStream = streams.single().jsonArray
                                        val live = decoyAlive(buildJsonObject {
                                            put("node_id", decoyStream!![0]); put("serial", decoyStream!![1].jsonObject.getValue("pipewire-serial"))
                                        })
                                        buildJsonObject { put("app_id", DECOY); put("active", true); put("node_id", live.getValue("node_id")); put("serial", live.getValue("serial")) }
                                    }
                                    "select-file" -> {
                                        val handle = arguments.getValue("request_path").jsonPrimitive.content
                                        native.await("real Flatpak identity in the frontend FileChooser prompt") {
                                            val prompt = session.portal.dialogs.prompt.value as? PortalPrompt.FileChooser
                                            prompt?.identity?.handle == handle && prompt.identity.appId == APP && session.portal.keyboardFocusReady
                                        }
                                        // Native navigation starts from HOME even when the frontend
                                        // intentionally does not forward a sandbox's folder hint.
                                        native.revealAndClickTag("portal-file-home", devices)
                                        var directoryTag: String? = null
                                        native.await("actual unshared host input directory") {
                                            directoryTag = semanticsNode {
                                                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("portal-file-row-") == true &&
                                                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(inputs.toString()) == true
                                            }?.config?.getOrNull(SemanticsProperties.TestTag)
                                            directoryTag != null
                                        }
                                        native.revealAndClickTag(assertNotNull(directoryTag).replace("portal-file-row-", "portal-file-open-directory-"), devices)
                                        native.clickFile(selected, devices)
                                        native.await("only the chosen document selected") {
                                            semanticsNode { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(selected.toString()) == true }
                                                ?.config?.getOrNull(SemanticsProperties.Selected) == true
                                        }
                                        native.capture(artifacts.resolve("file-consent.png"))
                                        native.revealAndClickTag("portal-file-confirm", devices)
                                        buildJsonObject { put("app_id", APP); put("input", "native-pointer") }
                                    }
                                    "approve-screenshot" -> {
                                        native.await("real Flatpak screenshot authorization") {
                                            session.portal.dialogs.prompt.value?.identity?.appId == APP && session.portal.keyboardFocusReady
                                        }
                                        if (native.onOwner { session.portal.dialogs.prompt.value is PortalPrompt.Access }) {
                                            native.capture(artifacts.resolve("screenshot-access-consent.png"))
                                            native.revealAndClickTag("portal-grant", devices)
                                        }
                                        native.await("real sandbox screenshot preview") {
                                            val prompt = session.portal.dialogs.prompt.value as? PortalPrompt.Screenshot
                                            prompt?.identity?.appId == APP && prompt.model.state.value.canConfirm && session.portal.keyboardFocusReady
                                        }
                                        native.capture(artifacts.resolve("screenshot-consent.png"))
                                        native.revealAndClickTag("portal-screenshot-confirm", devices)
                                        buildJsonObject { put("app_id", APP); put("input", "native-pointer") }
                                    }
                                    "select-stream" -> {
                                        chooseStream(arguments.getValue("request_path").jsonPrimitive.content, APP, "sandbox")
                                        buildJsonObject { put("app_id", APP); put("input", "native-pointer") }
                                    }
                                    "assert-decoy-alive" -> decoyAlive(arguments)
                                    else -> error("Unknown sandbox native action: $message")
                                }
                                driver.send(buildJsonObject { put("id", message.getValue("id")); put("ok", true); put("result", result) }.toString())
                            } catch (error: Throwable) {
                                driver.send(buildJsonObject { put("id", message.getValue("id")); put("ok", false); put("message", error.message ?: error.javaClass.name) }.toString())
                                throw error
                            }
                        }
                    }
                }
                driver.awaitJson("sandbox-cleanup")
            }
            native.await("sandbox Session.Close leaves only the independent live decoy") {
                session.portal.dialogs.prompt.value == null && session.portal.sharing.value.size == 1 &&
                    session.portal.sharing.value.single().sessionHandle == decoyPath
            }
            assertTrue(Files.readAllBytes(selected).contentEquals(selectedBytes))
            assertTrue(Files.readAllBytes(unselected).contentEquals(unselectedBytes))
            assertScreenshotContainsRealSource(artifacts.resolve("sandbox-screenshot.png"))
            val frontend = assertNotNull(wire)
            frontend.send(buildJsonObject { put("op", "close-session"); put("id", "decoy_close"); put("session", "decoy_session") }.toString())
            frontend.awaitJson("session-close-returned", "decoy_close")
            native.await("both real sessions and sharing indicators revoked") { session.portal.sharing.value.isEmpty() }
            native.capture(artifacts.resolve("desktop-after-sandbox.png"))
        } catch (error: Throwable) {
            failure = error
            Files.writeString(artifacts.resolve("sandbox-failure.txt"), error.stackTraceToString())
        } finally {
            processes.asReversed().forEach { process -> clean { process.close() } }
            clean { observer?.close() }
            host?.native?.let { native -> clean { native.onOwner { input?.close() } } }
            clean { nativeBackend.get()?.requestStop() }
            clean { owner?.join(45_000); assertFalse(owner?.isAlive == true, "Sandbox compositor and owned producer must finish teardown") }
            ownedFiles.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
            clean {
                Files.writeString(artifacts.resolve("cleanup.json"), runPortalCommand(
                    listOf("/usr/bin/python", sandbox.resolve("driver.py").toString(), "cleanup", "--prepared", prepared.toString()), environment))
            }
            ownerFailure.get()?.let { error -> clean { throw AssertionError("Sandbox native compositor failed", error) } }
        }
        failure?.let { throw it }
    }

    private fun sandboxEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("KONS_PORTAL_NATIVE_SMOKE") == "1" && get("WLR_BACKENDS") in setOf("headless", "wayland")) {
            "Explicit --sandbox requires the isolated native portal runner"
        }
        val home = Path.of(getValue("HOME")).toAbsolutePath().normalize()
        val root = assertNotNull(home.parent)
        check(root != Path.of("/") && Files.isDirectory(home))
        for (name in listOf("XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME")) {
            val path = Path.of(getValue(name)).toAbsolutePath().normalize()
            check(path.startsWith(root) && Files.isDirectory(path)) { "Sandbox acceptance requires isolated $name" }
        }
        val bus = Regex("(?:^|;)unix:path=([^,;]+)").find(getValue("DBUS_SESSION_BUS_ADDRESS"))?.groupValues?.get(1)?.let(Path::of)
        check(bus != null && bus.toAbsolutePath().normalize().startsWith(root)) { "Never run sandbox acceptance on the user's session bus" }
        check(Files.getPosixFilePermissions(Path.of(getValue("XDG_RUNTIME_DIR"))) == PosixFilePermissions.fromString("rwx------"))
        check(get("PIPEWIRE_REMOTE") == "pipewire-0" && Files.isDirectory(Path.of(getValue("PIPEWIRE_RUNTIME_DIR"))))
        for (path in listOf("/usr/bin/python", "/usr/bin/pw-dump", "/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-document-portal", "/usr/lib/xdg-permission-store")) {
            check(Files.isExecutable(Path.of(path))) { "Missing sandbox native prerequisite: $path" }
        }
        put("XDG_CURRENT_DESKTOP", "Kons")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
    }

    private fun assertScreenshotContainsRealSource(path: Path) {
        Image.makeFromEncoded(Files.readAllBytes(path)).use { image ->
            assertTrue(image.width > 0 && image.height > 0)
            Bitmap().use { raster ->
                assertTrue(raster.allocPixels(ImageInfo.makeN32Premul(image.width, image.height)))
                assertTrue(image.readPixels(raster))
                assertNotNull(raster.peekPixels()).use { pixels ->
                    assertTrue((0 until image.height).any { y -> (0 until image.width).any { x ->
                        (pixels.getColor(x, y) and 0xffffff) == 0x123456
                    } }, "The sandbox must read actual native source pixels from its exported screenshot")
                }
            }
        }
    }

    private data class SandboxHost(val native: NativePortalHost, val capture: CaptureService)
    private companion object {
        const val APP = "uk.yurin.kons.PortalSandboxSmoke"
        const val DECOY = "uk.yurin.kons.PortalSandboxDecoy"
        const val SOURCE = "uk.yurin.kons.PortalSandboxSource"
        const val FRONTEND = "org.freedesktop.portal.Desktop"
        const val BACKEND = "org.freedesktop.impl.portal.desktop.kons"
        const val DOCUMENTS = "org.freedesktop.portal.Documents"
        const val PERMISSION_STORE = "org.freedesktop.impl.portal.PermissionStore"
    }
}

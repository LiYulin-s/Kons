package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.WlrootsBackend

/** Host-Registry coverage, deliberately not a claim about sandbox/Documents authorization. */
@OptIn(InternalComposeUiApi::class)
class PortalChooserNativeSmokeTest {
    @Test
    fun officialFrontendChoosersLaunchTheSelectedUriReceiverWithNativeActivation() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        check(System.getenv("WLR_BACKENDS") in setOf("headless", "wayland")) { "Use the isolated native portal runner" }
        val environment = isolatedChooserEnvironment()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val fixtures = repo.resolve("kons-shell/test/fixtures/portal")
        val artifactRoot = Files.createDirectories(repo.resolve("build/native-smoke/portals/chooser"))
        val artifacts = Files.createTempDirectory(artifactRoot, "run-")
        Files.writeString(artifactRoot.resolve("latest.txt"), "$artifacts\n")
        val client = try { compilePortalClient(repo, artifacts) } catch (error: Throwable) {
            Files.writeString(artifacts.resolve("chooser-failure.txt"), error.stackTraceToString())
            throw error
        }
        val runtime = Path.of(environment.getValue("XDG_RUNTIME_DIR"))
        val inputDirectory = Files.createTempDirectory(Path.of(environment.getValue("XDG_CACHE_HOME")), "chooser-files-")
        val processes = ArrayList<PortalProcess>()
        val responses = ArrayList<JsonObject>()
        val ready = CompletableFuture<NativePortalHost>()
        val ownerFailure = AtomicReference<Throwable?>()
        val nativeBackend = AtomicReference<WlrootsBackend?>()
        val draws = AtomicLong()
        var owner: Thread? = null
        var host: NativePortalHost? = null
        var devices: NativePortalDevices? = null
        var activationObserver: AutoCloseable? = null
        var entries: ChooserDesktopEntries? = null
        var collector: ChooserLaunchCollector? = null
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        try {
            val unicode = Files.writeString(inputDirectory.resolve("有 空格.txt"), "native frontend Unicode document\n")
            val second = Files.writeString(inputDirectory.resolve("second.txt"), "second document\n")
            val existing = Files.writeString(inputDirectory.resolve("existing.txt"), "never truncate this file\n")
            val existingBytes = Files.readAllBytes(existing)
            val directory = Files.createDirectory(inputDirectory.resolve("chosen-directory"))
            val newSave = inputDirectory.resolve("new-save.txt")
            val saveFiles = listOf(inputDirectory.resolve("first-new.txt"), inputDirectory.resolve("第二 个.txt"))
            val launches = ChooserLaunchCollector(runtime, artifacts).also { collector = it }
            val installation = ChooserDesktopEntries(Path.of(environment.getValue("XDG_DATA_HOME")), fixtures, client, launches.socket, artifacts, environment)
                .also { entries = it }
            val routing = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "chooser-portals-")
            installation.ownDirectory(routing)
            Files.copy(fixtures.resolve("kons-chooser.portal"), routing.resolve("kons.portal"))
            Files.copy(fixtures.resolve("chooser-portals.conf"), routing.resolve("portals.conf"))
            environment["XDG_DESKTOP_PORTAL_DIR"] = routing.toString()
            val wire = PortalProcess(listOf("/usr/bin/python", fixtures.resolve("chooser-frontend-client.py").toString()), environment,
                artifacts.resolve("frontend-client.log")).also(processes::add)
            wire.awaitJson("ready")
            wire.send(buildJsonObject {
                put("op", "assert-unowned"); put("id", "initial")
                put("names", JsonArray(listOf(FRONTEND, DOCUMENTS, PERMISSION_STORE, BACKEND).map(::JsonPrimitive)))
            }.toString())
            wire.awaitJson("unowned", "initial")

            // Desktop entries precede repository startup; no watcher delay can fabricate a candidate.
            owner = thread(name = "kons-portal-chooser-owner") {
                try {
                    runCompose {
                        val backend = LocalWlroots.current
                        nativeBackend.set(backend)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val session = rememberShellSession()
                        SideEffect { ready.complete(NativePortalHost(backend, graphics, session, draws, ownerFailure)) }
                        Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                            KonsShell(ShellPreview.None, session)
                        }
                    }
                } catch (error: Throwable) {
                    ownerFailure.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                }
            }
            val native = ready.get(30, TimeUnit.SECONDS).also { host = it }
            native.await("backend, repository and native input readiness") {
                session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value &&
                    listOf(REQUESTER, RECEIVER_A, RECEIVER_B).all { "$it.desktop" in session.applications.snapshot.byId }
            }
            val input = native.onOwner { NativePortalDevices(backend) }.also { devices = it }
            environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
            val parent = PortalProcess(listOf(client.toString(), REQUESTER), environment, artifacts.resolve("parent-window.log")).also(processes::add)
            val foreignHandle = parent.awaitLine { it.startsWith("HANDLE ") }.removePrefix("HANDLE ")
            parent.awaitLine { it == "READY $REQUESTER" }
            native.await("existing requester window") { session.windows.any { it.appId == REQUESTER && it.isMapped } }
            val parentId = native.onOwner { session.windows.single { it.appId == REQUESTER }.id }
            native.focus(parentId)
            val activations = ArrayList<WindowId>()
            activationObserver = native.onOwner { session.portal.platform.subscribeActivationRequests { activations += it } }

            fun service(executable: String, name: String, path: String, id: String): PortalProcess {
                wire.send(buildJsonObject { put("op", "watch"); put("id", id); put("name", name); put("path", path) }.toString())
                wire.awaitJson("watching", id)
                val process = PortalProcess(listOf(executable), environment, artifacts.resolve("$id.log")).also(processes::add)
                val observed = wire.awaitJson("owner", id)
                assertEquals(process.pid, observed.getValue("pid").jsonPrimitive.long, "Only the explicitly owned official process may acquire $name")
                assertTrue(process.isAlive)
                return process
            }
            val permissionStore = service("/usr/lib/xdg-permission-store", PERMISSION_STORE, "/org/freedesktop/impl/portal/PermissionStore", "permission-store")
            val documents = service("/usr/lib/xdg-document-portal", DOCUMENTS, "/org/freedesktop/portal/documents", "documents")
            val frontend = service("/usr/lib/xdg-desktop-portal", FRONTEND, ROOT, "frontend")
            wire.send(buildJsonObject { put("op", "register"); put("id", "requester"); put("app_id", REQUESTER) }.toString())
            val registration = wire.awaitJson("registered", "requester")

            val originalSettings = native.onOwner { session.settings.state }
            val settingsEvidence = ArrayList<JsonObject>()
            try {
                native.onOwner { session.settings.update(session.settings.state.copy(darkTheme = true)) }
                native.await("dark theme publication") { session.portal.appearance.value?.darkTheme == true }
                wire.send(buildJsonObject { put("op", "settings-watch"); put("id", "appearance") }.toString())
                wire.awaitJson("settings-watching", "appearance")
                native.onOwner {
                    session.settings.update(session.settings.state.copy(darkTheme = false, dynamicColor = false, reduceTransparency = true))
                }
                val light = wire.awaitJson("setting-changed", "color-scheme")
                assertEquals(2, light.getValue("value").jsonPrimitive.int)
                wire.send(buildJsonObject { put("op", "settings-read"); put("id", "light") }.toString())
                val settings = wire.awaitJson("settings", "light")
                val values = settings.getValue("values").jsonObject.getValue("org.freedesktop.appearance").jsonObject
                assertEquals(2, values.getValue("color-scheme").jsonPrimitive.int)
                assertEquals(0, values.getValue("contrast").jsonPrimitive.int)
                assertEquals(0, values.getValue("reduced-motion").jsonPrimitive.int)
                val rgb = values.getValue("accent-color").jsonArray.map { it.jsonPrimitive.double }
                for ((actual, expected) in rgb.zip(listOf(76.0 / 255, 107.0 / 255, 138.0 / 255))) assertEquals(expected, actual, 0.000001)
                settingsEvidence += light
                settingsEvidence += settings
                native.capture(artifacts.resolve("settings-light.png"))
                native.onOwner {
                    session.settings.update(session.settings.state)
                    session.settings.update(session.settings.state.copy(reduceTransparency = false))
                    session.settings.update(session.settings.state.copy(darkTheme = true))
                }
                val dark = wire.awaitJson("setting-changed", "color-scheme")
                assertEquals(1, dark.getValue("value").jsonPrimitive.int, "Unchanged snapshots must not produce duplicate scheme signals")
                settingsEvidence += dark
                native.capture(artifacts.resolve("settings-dark.png"))
            } finally {
                val restored = CompletableFuture<Unit>()
                native.onOwner {
                    session.settings.update(originalSettings)
                    session.scope.launch {
                        try { session.settings.awaitIdle(); restored.complete(Unit) }
                        catch (error: Throwable) { restored.completeExceptionally(error) }
                    }
                }
                restored.get(30, TimeUnit.SECONDS)
            }

            fun request(id: String, method: String, options: JsonObject, uri: String? = null): String {
                wire.send(buildJsonObject {
                    put("op", "request"); put("id", id); put("method", method); put("parent", "wayland:$foreignHandle")
                    put("title", "Native frontend $id"); put("options", options)
                    if (uri != null) put("uri", uri)
                }.toString())
                val handle = wire.awaitJson("sent", id).getValue("handle").jsonPrimitive.content
                native.await("official frontend prompt $id") {
                    val prompt = session.portal.dialogs.prompt.value
                    prompt?.identity?.handle == handle && prompt.identity.appId == REQUESTER && session.portal.keyboardFocusReady
                }
                return handle
            }
            fun response(id: String, code: Int, handle: String): JsonObject {
                val result = wire.awaitJson("response", id)
                assertEquals(handle, result.getValue("handle").jsonPrimitive.content)
                assertEquals(code, result.getValue("response").jsonPrimitive.int)
                responses += result
                native.await("request $id removed and parent focus restored") {
                    session.portal.dialogs.prompt.value == null && session.windows.any { it.id == parentId && it.isFocused }
                }
                return result
            }
            fun enabled(tag: String) = native.await("enabled $tag") {
                tagNode(tag)?.config?.let { it.getOrNull(SemanticsProperties.Disabled) == null } == true
            }
            fun selected(path: Path) = native.await("selected file $path") {
                semanticsNode {
                    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("portal-file-row-") == true &&
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(path.toString()) == true
                }?.config?.getOrNull(SemanticsProperties.Selected) == true
            }
            fun openOptions(multiple: Boolean = false, selectDirectory: Boolean = false) = buildJsonObject {
                put("current_folder", inputDirectory.toString()); put("modal", true)
                put("multiple", multiple); put("directory", selectDirectory)
            }
            fun acceptFile() {
                enabled("portal-file-confirm")
                native.revealAndClickTag("portal-file-confirm", input)
            }

            val open = request("open_unicode", "OpenFile", openOptions())
            native.clickFile(unicode, input); selected(unicode)
            native.capture(artifacts.resolve("chooser-open-unicode.png"))
            acceptFile()
            assertFiles(response("open_unicode", 0, open), listOf(unicode), existing = true)

            val folder = request("open_directory", "OpenFile", openOptions(selectDirectory = true))
            native.clickFile(directory, input); selected(directory)
            native.capture(artifacts.resolve("chooser-directory.png"))
            acceptFile()
            assertFiles(response("open_directory", 0, folder), listOf(directory), existing = true)

            val multiple = request("open_multiple", "OpenFile", openOptions(multiple = true))
            native.clickFile(unicode, input); selected(unicode)
            native.clickFile(second, input); selected(second)
            native.capture(artifacts.resolve("chooser-multiple.png"))
            acceptFile()
            assertFiles(response("open_multiple", 0, multiple), listOf(unicode, second), existing = true)

            val overwrite = request("refuse_overwrite", "SaveFile", buildJsonObject {
                put("modal", true); put("current_folder", inputDirectory.toString()); put("current_name", existing.fileName.toString())
            })
            native.clickFile(existing, input)
            acceptFile()
            enabled("portal-file-overwrite-refuse")
            native.capture(artifacts.resolve("chooser-overwrite.png"))
            native.revealAndClickTag("portal-file-overwrite-refuse", input)
            native.await("overwrite refusal restores safe native keyboard focus") {
                tagNode("portal-file-cancel")?.config?.getOrNull(SemanticsProperties.Focused) == true &&
                    session.portal.keyboardFocusReady
            }
            native.onOwner { assertEquals(overwrite, session.portal.dialogs.prompt.value?.identity?.handle) }
            wire.send(buildJsonObject { put("op", "status"); put("id", "refuse_overwrite") }.toString())
            assertEquals(0, wire.awaitJson("status", "refuse_overwrite").getValue("responses").jsonPrimitive.int)
            assertContentEquals(existingBytes, Files.readAllBytes(existing))
            native.capture(artifacts.resolve("chooser-overwrite-refused.png"))
            native.onOwner { input.key(1, true) }
            native.onOwner { input.key(1, false) }
            response("refuse_overwrite", 1, overwrite)
            assertContentEquals(existingBytes, Files.readAllBytes(existing))

            val save = request("new_save", "SaveFile", buildJsonObject {
                put("modal", true); put("current_folder", inputDirectory.toString()); put("current_name", newSave.fileName.toString())
            })
            enabled("portal-file-confirm")
            native.capture(artifacts.resolve("chooser-new-save.png"))
            acceptFile()
            assertFiles(response("new_save", 0, save), listOf(newSave), existing = false)
            assertFalse(Files.exists(newSave), "A save selection must not create its target")

            val saves = request("new_save_files", "SaveFiles", buildJsonObject {
                put("modal", true); put("current_folder", inputDirectory.toString())
                put("files", JsonArray(saveFiles.map { JsonPrimitive(it.fileName.toString()) }))
            })
            enabled("portal-file-confirm")
            native.capture(artifacts.resolve("chooser-save-files.png"))
            acceptFile()
            val savedFiles = response("new_save_files", 0, saves)
            assertFiles(savedFiles, saveFiles, existing = false)
            assertEquals(saveFiles.map { it.toUri().toASCIIString() }, savedFiles.getValue("results").jsonObject.getValue("uris").jsonArray.map { it.jsonPrimitive.content })
            saveFiles.forEach { assertFalse(Files.exists(it)) }

            val uri = "kons-portal-smoke://receiver/%E6%9C%89%20%E7%A9%BA%E6%A0%BC?first=one%20two&second=%23value#fragment"
            val openUri = request("open_uri", "OpenURI", buildJsonObject { put("ask", true) }, uri)
            native.await("two real desktop handlers from frontend") {
                val model = (session.portal.dialogs.prompt.value as? PortalPrompt.AppChooser)?.model?.state?.value
                model != null && !model.loading && listOf(RECEIVER_A, RECEIVER_B).all { expected ->
                    model.candidates.any { it.id.removeSuffix(".desktop") == expected && it.available }
                }
            }
            val receiverChoice = native.onOwner {
                val prompt = session.portal.dialogs.prompt.value as PortalPrompt.AppChooser
                prompt.model.state.value.candidates.single { it.id.removeSuffix(".desktop") == RECEIVER_B }.id
            }
            native.revealAndClickTag("portal-app-choice-$receiverChoice", input)
            native.await("receiver B selected only by native click") {
                (session.portal.dialogs.prompt.value as? PortalPrompt.AppChooser)?.model?.state?.value?.selectedId == receiverChoice
            }
            enabled("portal-app-confirm")
            native.capture(artifacts.resolve("chooser-open-uri.png"))
            native.revealAndClickTag("portal-app-confirm", input)
            val launch = launches.awaitLaunch()
            assertEquals(RECEIVER_B, launch.getValue("app_id").jsonPrimitive.content)
            assertEquals(uri, launch.getValue("uri").jsonPrimitive.content, "The official frontend must expand %u without losing any URI component")
            val launchedEnvironment = launch.getValue("environment").jsonObject
            assertEquals(native.backend.socketName, launchedEnvironment.getValue("WAYLAND_DISPLAY").jsonPrimitive.content)
            assertEquals(JsonNull, launchedEnvironment.getValue("DISPLAY"), "A receiver must not inherit the host X display")
            assertEquals("Kons", launchedEnvironment.getValue("XDG_CURRENT_DESKTOP").jsonPrimitive.content)
            val token = launchedEnvironment.getValue("XDG_ACTIVATION_TOKEN").jsonPrimitive.content
            assertTrue(token.isNotBlank() && token != "null", "Only a fresh backend-issued token may reach the real child")
            response("open_uri", 0, openUri)
            native.onOwner {
                assertTrue(session.windows.any { it.id == parentId && it.isFocused })
                assertTrue(session.windows.none { it.appId == RECEIVER_B }, "Collector must hold the child before it maps")
                assertTrue(activations.isEmpty(), "No inherited token may pre-activate any target")
            }
            launches.allowMapping()
            awaitReceiverLine(artifacts.resolve("receiver-b.log"), "ACTIVATED_ENV $token")
            awaitReceiverLine(artifacts.resolve("receiver-b.log"), "READY $RECEIVER_B")
            native.await("token activation and placement-confirmed receiver focus") {
                val receiver = session.windows.singleOrNull { it.appId == RECEIVER_B }
                receiver != null && receiver.isMapped && receiver.isFocused && activations == listOf(receiver.id) &&
                    !session.portal.ownsFocus && session.portal.activationWindow == null && session.wm.slotFocusRequest == null
            }
            val receiverId = native.onOwner { session.windows.single { it.appId == RECEIVER_B }.id }
            assertTrue(launches.isAlive(launch.getValue("pid").jsonPrimitive.long), "--no-stdin must keep the frontend-launched Wayland client alive")
            native.capture(artifacts.resolve("chooser-receiver-focused.png"))
            native.onOwner { assertEquals(listOf(receiverId), activations) }
            wire.send(buildJsonObject { put("op", "audit"); put("id", "final") }.toString())
            val audit = wire.awaitJson("audit", "final")
            assertTrue(listOf(frontend, documents, permissionStore).all { it.isAlive })
            assertContentEquals(existingBytes, Files.readAllBytes(existing))
            Files.writeString(artifacts.resolve("chooser-results.json"), buildJsonObject {
                put("status", "passed"); put("registry_is_sandbox_proof", false)
                put("registration", registration); put("frontend_pid", frontend.pid); put("documents_pid", documents.pid)
                put("permission_store_pid", permissionStore.pid); put("responses", JsonArray(responses)); put("uri_receiver", launch)
                put("activation_target", receiverId.toString()); put("audit", audit)
                put("settings", JsonArray(settingsEvidence))
            }.toString())
        } catch (error: Throwable) {
            failure = error
            clean { Files.writeString(artifacts.resolve("chooser-failure.txt"), error.stackTraceToString()) }
            host?.let { native -> clean { native.capture(artifacts.resolve("chooser-failure.png")) } }
        } finally {
            clean { collector?.close() }
            processes.asReversed().forEach { process -> clean { process.close() } }
            host?.let { native ->
                clean { native.onOwner { activationObserver?.close() } }
                clean { native.onOwner { devices?.close() } }
            }
            clean { (host?.backend ?: nativeBackend.get())?.requestStop() }
            clean {
                owner?.join(45_000)
                assertFalse(owner?.isAlive == true, "The compositor and its owned services must finish teardown")
            }
            ownerFailure.get()?.let { error -> clean { throw AssertionError("Native chooser compositor failed", error) } }
            clean { entries?.close() }
            clean { inputDirectory.toFile().deleteRecursively().also { check(it) { "Unable to remove owned chooser inputs" } } }
        }
        failure?.let { throw it }
    }

    private fun assertFiles(response: JsonObject, expected: List<Path>, existing: Boolean) {
        val uris = response.getValue("results").jsonObject.getValue("uris").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(expected.size, uris.size)
        val remaining = expected.toMutableList()
        for ((index, uri) in uris.withIndex()) {
            val actual = Path.of(URI(uri))
            assertTrue(actual.isAbsolute)
            val original = assertNotNull(remaining.firstOrNull { if (existing) Files.isSameFile(it, actual) else it == actual })
            remaining.remove(original)
            val inspected = response.getValue("uri_files").jsonArray[index].jsonObject
            assertEquals(existing, inspected.getValue("exists").jsonPrimitive.boolean)
            if (existing && Files.isRegularFile(original)) {
                assertContentEquals(Files.readAllBytes(original), Files.readAllBytes(actual))
                assertEquals(Base64.getEncoder().encodeToString(Files.readAllBytes(original)), inspected.getValue("content_base64").jsonPrimitive.content,
                    "The persistent Registry-registered requester must itself read the frontend URI")
            } else if (existing) {
                assertTrue(inspected.getValue("directory").jsonPrimitive.boolean)
            }
        }
        assertTrue(remaining.isEmpty())
    }

    private fun awaitReceiverLine(path: Path, expected: String) {
        path.fileSystem.newWatchService().use { changes ->
            path.parent.register(changes, ENTRY_MODIFY)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!Files.readString(path).lineSequence().any { it == expected }) {
                val key = changes.poll((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                    ?: error("Receiver did not cross native event barrier '$expected': ${Files.readString(path)}")
                key.pollEvents()
                check(key.reset()) { "Receiver log directory disappeared" }
            }
        }
    }

    private fun isolatedChooserEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("DBUS_SESSION_BUS_ADDRESS")?.startsWith("unix:") == true) { "A private session bus is required" }
        val realHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
        for (name in listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME", "XDG_RUNTIME_DIR")) {
            val value = Path.of(checkNotNull(get(name)) { "Missing isolated $name" }).toAbsolutePath().normalize()
            check(Files.isDirectory(value) && !value.startsWith(realHome)) { "$name must be an existing isolated directory outside the user's home" }
        }
        check(Files.getPosixFilePermissions(Path.of(getValue("XDG_RUNTIME_DIR"))) == PosixFilePermissions.fromString("rwx------")) {
            "The private runtime must have mode 0700"
        }
        for (executable in listOf("/usr/bin/python", "/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-document-portal", "/usr/lib/xdg-permission-store")) {
            check(Files.isExecutable(Path.of(executable))) { "Native chooser prerequisite missing: $executable" }
        }
        put("XDG_CURRENT_DESKTOP", "Kons")
        put("XDG_DATA_DIRS", getValue("XDG_DATA_HOME"))
        put("GSETTINGS_SCHEMA_DIR", "/usr/share/glib-2.0/schemas")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
    }

    private companion object {
        const val REQUESTER = "uk.yurin.kons.PortalChooserRequester"
        const val RECEIVER_A = "uk.yurin.kons.PortalChooserReceiverA"
        const val RECEIVER_B = "uk.yurin.kons.PortalChooserReceiverB"
        const val FRONTEND = "org.freedesktop.portal.Desktop"
        const val BACKEND = "org.freedesktop.impl.portal.desktop.kons"
        const val DOCUMENTS = "org.freedesktop.portal.Documents"
        const val PERMISSION_STORE = "org.freedesktop.impl.portal.PermissionStore"
        const val ROOT = "/org/freedesktop/portal/desktop"
    }
}

private class ChooserDesktopEntries(
    dataHome: Path,
    fixtures: Path,
    client: Path,
    socket: Path,
    artifacts: Path,
    environment: Map<String, String>,
) : AutoCloseable {
    private val applications = Files.createDirectories(dataHome.resolve("applications"))
    private val mimeCache = applications.resolve("mimeinfo.cache")
    private val previousCache = if (Files.exists(mimeCache)) Files.readAllBytes(mimeCache) else null
    private val owned = ArrayList<Path>()
    private val directories = ArrayList<Path>()
    private var closed = false
    init {
        try {
            fun desktop(id: String, name: String, command: String, receiver: Boolean = false) {
                val path = applications.resolve("$id.desktop")
                Files.newBufferedWriter(path, CREATE_NEW).use { writer ->
                    owned.add(path)
                    writer.write("[Desktop Entry]\nType=Application\nName=$name\nExec=$command\nTerminal=false\n" +
                        if (receiver) "StartupNotify=true\nMimeType=x-scheme-handler/kons-portal-smoke;\n" else "")
                }
            }
            desktop("uk.yurin.kons.PortalChooserRequester", "Kons chooser requester", "/usr/bin/python ${quote(fixtures.resolve("chooser-frontend-client.py").toString())}")
            for (suffix in listOf("A", "B")) {
                val id = "uk.yurin.kons.PortalChooserReceiver$suffix"
                val command = listOf("/usr/bin/python", fixtures.resolve("chooser-uri-receiver.py").toString(), "--collector", socket.toString(),
                    "--client", client.toString(), "--app-id", id, "--log", artifacts.resolve("receiver-${suffix.lowercase()}.log").toString())
                    .joinToString(" ", transform = ::quote) + " %u"
                desktop(id, "Kons URI receiver $suffix", command, receiver = true)
            }
            Files.writeString(artifacts.resolve("update-desktop-database.log"), runPortalCommand(listOf("update-desktop-database", applications.toString()), environment))
        } catch (error: Throwable) {
            try { close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }
    fun ownDirectory(path: Path) { directories.add(path) }
    override fun close() {
        if (closed) return
        closed = true
        var error: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (next: Throwable) { if (error == null) error = next else error!!.addSuppressed(next) }
        }
        owned.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
        clean { if (previousCache == null) Files.deleteIfExists(mimeCache) else Files.write(mimeCache, previousCache) }
        directories.asReversed().forEach { path -> clean { check(path.toFile().deleteRecursively()) } }
        error?.let { throw it }
    }
    private fun quote(value: String): String = "\"" + value.replace("%", "%%").replace("\\", "\\\\")
        .replace("\"", "\\\"").replace("$", "\\$").replace("`", "\\`") + "\""
}

/** AF_UNIX launch barrier and exact PID ownership for frontend-spawned, exec-in-place receivers. */
private class ChooserLaunchCollector(runtime: Path, private val artifacts: Path) : AutoCloseable {
    private val directory = Files.createTempDirectory(runtime, "pc-")
    val socket: Path = directory.resolve("uri.sock")
    private val server = try {
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { channel ->
            try { channel.bind(UnixDomainSocketAddress.of(socket)) } catch (error: Throwable) {
                channel.close()
                throw error
            }
        }
    } catch (error: Throwable) {
        Files.deleteIfExists(socket)
        Files.delete(directory)
        throw error
    }
    private val closed = AtomicBoolean()
    private val gate = CompletableFuture<Boolean>()
    private val launches = LinkedBlockingQueue<JsonObject>()
    private val sockets = CopyOnWriteArrayList<SocketChannel>()
    private val readers = CopyOnWriteArrayList<Thread>()
    private val children = ConcurrentHashMap<Long, ProcessHandle>()
    private val failure = AtomicReference<Throwable?>()
    private val listener = thread(name = "portal-uri-collector", isDaemon = true) {
        try {
            while (!closed.get()) {
                val channel = server.accept()
                sockets += channel
                val reader = thread(start = false, name = "portal-uri-launch", isDaemon = true) {
                    try {
                        val line = assertNotNull(Channels.newInputStream(channel).bufferedReader().readLine())
                        val launch = Json.parseToJsonElement(line).jsonObject
                        val pid = launch.getValue("pid").jsonPrimitive.long
                        children[pid] = ProcessHandle.of(pid).orElseThrow()
                        Files.writeString(artifacts.resolve("launched-$pid.json"), line)
                        launches.put(launch)
                        val output = Channels.newOutputStream(channel)
                        output.write(if (gate.get(30, TimeUnit.SECONDS)) 'G'.code else 'X'.code)
                        output.flush()
                    } catch (error: Throwable) {
                        if (!closed.get()) failure.compareAndSet(null, error)
                    } finally {
                        sockets.remove(channel)
                        channel.close()
                    }
                }
                readers += reader
                reader.start()
            }
        } catch (error: Throwable) {
            if (!closed.get()) failure.compareAndSet(null, error)
        }
    }
    fun awaitLaunch(): JsonObject = launches.poll(30, TimeUnit.SECONDS) ?: throw AssertionError("The actual frontend URI receiver did not report to $socket", failure.get())
    fun allowMapping() { check(gate.complete(true)) }
    fun isAlive(pid: Long): Boolean = children[pid]?.isAlive == true
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        var error: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (next: Throwable) { if (error == null) error = next else error!!.addSuppressed(next) }
        }
        gate.complete(false)
        clean { server.close() }
        clean { listener.join(5_000); check(!listener.isAlive) }
        sockets.forEach { channel -> clean { channel.close() } }
        readers.forEach { reader -> clean { reader.join(5_000); check(!reader.isAlive) } }
        children.values.forEach { child -> clean {
            if (child.isAlive) {
                child.destroy()
                try { child.onExit().get(5, TimeUnit.SECONDS) } catch (_: java.util.concurrent.TimeoutException) {
                    child.destroyForcibly(); child.onExit().get(5, TimeUnit.SECONDS)
                }
            }
        } }
        clean { Files.deleteIfExists(socket) }
        clean { Files.delete(directory) }
        failure.get()?.let { error?.addSuppressed(it) ?: run { error = it } }
        error?.let { throw it }
    }
}

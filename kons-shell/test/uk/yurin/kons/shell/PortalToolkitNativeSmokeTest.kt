package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.getOrNull
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.freedesktop.dbus.types.UInt32
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Pixmap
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
import uk.yurin.kons.window.WindowId

/** Real toolkit consumers. Host Registry identity here is explicitly not sandbox proof. */
@OptIn(InternalComposeUiApi::class)
class PortalToolkitNativeSmokeTest {
    @Test
    fun gtkFileChooserNativeAndChromiumDisplayMediaUseTheOfficialFrontend() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        val environment = toolkitEnvironment()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val fixtures = repo.resolve("kons-shell/test/fixtures/portal")
        val artifactRoot = Files.createDirectories(repo.resolve("build/native-smoke/portals/toolkit"))
        val artifacts = Files.createTempDirectory(artifactRoot, "run-")
        Files.writeString(artifactRoot.resolve("latest.txt"), "$artifacts\n")
        val processes = ArrayList<PortalProcess>()
        val ownedFiles = ArrayList<Path>()
        val ready = CompletableFuture<ToolkitNativeHost>()
        val ownerFailure = AtomicReference<Throwable?>()
        val nativeBackend = AtomicReference<WlrootsBackend?>()
        val draws = AtomicLong()
        var observer: DesktopBus? = null
        var owner: Thread? = null
        var host: ToolkitNativeHost? = null
        var input: NativePortalDevices? = null
        var inputs: Path? = null
        var failure: Throwable? = null
        var results: JsonObject? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        try {
            val client = compilePortalClient(repo, artifacts)
            val directory = Files.createTempDirectory(Path.of(environment.getValue("XDG_CACHE_HOME")), "toolkit-files-").also { inputs = it }
            val unicode = Files.write(directory.resolve("有 空格.txt"), "Actual GTK GFile contents: 文档 with spaces\n".toByteArray(Charsets.UTF_8))
            val expectedBytes = Files.readAllBytes(unicode)
            val applications = Files.createDirectories(Path.of(environment.getValue("XDG_DATA_HOME")).resolve("applications"))
            for ((id, name, command) in listOf(
                Triple(GTK_APP, "Kons GTK native chooser", listOf("/usr/bin/python", fixtures.resolve("toolkit-gtk-client.py").toString(), "--directory", directory.toString())),
                Triple(SOURCE_APP, "Kons browser capture RGB source", listOf(client.toString(), SOURCE_APP)),
            )) {
                val path = applications.resolve("$id.desktop")
                Files.writeString(path, "[Desktop Entry]\nType=Application\nName=$name\nExec=${command.joinToString(" ", transform = ::desktopArgument)}\nTerminal=false\n", CREATE_NEW)
                ownedFiles.add(path)
            }
            val routes = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "toolkit-portals-")
            ownedFiles.add(routes)
            for ((from, to) in listOf("kons-toolkit.portal" to "kons.portal", "toolkit-portals.conf" to "portals.conf")) {
                val target = routes.resolve(to)
                Files.copy(fixtures.resolve(from), target)
                ownedFiles.add(target)
            }
            environment["XDG_DESKTOP_PORTAL_DIR"] = routes.toString()
            val bus = DesktopBus.connect(environment.getValue("DBUS_SESSION_BUS_ADDRESS")).also { observer = it }
            for (name in listOf(FRONTEND, BACKEND, DOCUMENTS, PERMISSION_STORE)) {
                assertNull(bus.getNameOwner(name), "The toolkit fixture must not reuse or replace an existing $name owner")
            }
            owner = thread(name = "kons-portal-toolkit-owner") {
                try {
                    runCompose {
                        val backend = LocalWlroots.current
                        nativeBackend.set(backend)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val capture = LocalCaptureService.current
                        val session = rememberShellSession()
                        SideEffect { ready.complete(ToolkitNativeHost(NativePortalHost(backend, graphics, session, draws, ownerFailure), capture)) }
                        Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                            KonsShell(ShellPreview.None, session)
                        }
                    }
                } catch (error: Throwable) {
                    ownerFailure.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                }
            }
            val toolkit = ready.get(30, TimeUnit.SECONDS).also { host = it }
            val native = toolkit.native
            native.await("native toolkit compositor and capture readiness") {
                session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value &&
                    toolkit.capture.inventory.value.sources.any { it.source is CaptureSource.Monitor }
            }
            val devices = native.onOwner { NativePortalDevices(backend) }.also { input = it }
            environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
            fun service(command: String, name: String, path: String, label: String): PortalProcess {
                val appeared = CompletableFuture<String>()
                bus.subscribeSignal("org.freedesktop.DBus", "NameOwnerChanged", "/org/freedesktop/DBus", "org.freedesktop.DBus") { signal ->
                    if (signal.string(0) == name && signal.string(2).isNotEmpty()) appeared.complete(signal.string(2))
                }.use {
                    assertNull(bus.getNameOwner(name))
                    val process = PortalProcess(listOf(command), environment, artifacts.resolve("$label.log")).also(processes::add)
                    val unique = appeared.get(30, TimeUnit.SECONDS)
                    bus.callBlocking("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetConnectionUnixProcessID", "s", listOf(unique)).use { reply ->
                        assertEquals(process.pid, (reply.values.single() as UInt32).toLong(), "The toolkit fixture must own the official $name process")
                    }
                    bus.callBlocking(unique, path, "org.freedesktop.DBus.Peer", "Ping").close()
                    assertTrue(process.isAlive)
                    return process
                }
            }
            val permissionStore = service("/usr/lib/xdg-permission-store", PERMISSION_STORE, "/org/freedesktop/impl/portal/PermissionStore", "permission-store")
            val documents = service("/usr/lib/xdg-document-portal", DOCUMENTS, "/org/freedesktop/portal/documents", "documents")
            val frontend = service("/usr/lib/xdg-desktop-portal", FRONTEND, ROOT, "frontend")

            val gtk = exerciseGtk(native, devices, fixtures, environment, artifacts, unicode, expectedBytes)
            val browser = exerciseChromium(toolkit, devices, fixtures, environment, artifacts, client, processes)
            assertContentEquals(expectedBytes, Files.readAllBytes(unicode), "Toolkit chooser selection must not mutate the input")
            native.await("all toolkit requests, streams, and modal focus leases released") {
                session.portal.dialogs.prompt.value == null && session.portal.sharing.value.isEmpty() && !session.portal.ownsFocus &&
                    session.portal.platform.canPresentPortalModal.value
            }
            assertTrue(listOf(frontend, documents, permissionStore).all { it.isAlive })
            results = buildJsonObject {
                put("status", "passed"); put("registry_is_sandbox_proof", false)
                put("frontend_pid", frontend.pid); put("documents_pid", documents.pid); put("permission_store_pid", permissionStore.pid)
                put("gtk", gtk); put("chromium", browser)
            }
        } catch (error: Throwable) {
            failure = error
            host?.let { toolkit -> clean { toolkit.native.capture(artifacts.resolve("toolkit-failure.png")) } }
        } finally {
            processes.asReversed().forEach { process -> clean { process.close() } }
            clean { observer?.close() }
            host?.let { toolkit -> clean { toolkit.native.onOwner { input?.close() } } }
            clean { nativeBackend.get()?.requestStop() }
            clean {
                owner?.join(45_000)
                assertFalse(owner?.isAlive == true, "Toolkit compositor, media callbacks and D-Bus exports must finish teardown")
            }
            ownerFailure.get()?.let { error -> clean { throw AssertionError("Toolkit compositor failed", error) } }
            ownedFiles.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
            inputs?.let { directory -> clean { check(directory.toFile().deleteRecursively()) { "Owned toolkit inputs were not removed" } } }
        }
        failure?.let { error ->
            try { Files.writeString(artifacts.resolve("toolkit-failure.txt"), error.stackTraceToString()) }
            catch (artifactError: Throwable) { error.addSuppressed(artifactError) }
            throw error
        }
        Files.writeString(artifacts.resolve("toolkit-results.json"), checkNotNull(results).toString())
    }

    private fun exerciseGtk(
        native: NativePortalHost,
        devices: NativePortalDevices,
        fixtures: Path,
        environment: Map<String, String>,
        artifacts: Path,
        file: Path,
        contents: ByteArray,
    ): JsonObject {
        val gtkEnvironment = HashMap(environment).apply { put("GTK_USE_PORTAL", "1"); put("GDK_BACKEND", "wayland") }
        PortalProcess(listOf("/usr/bin/python", fixtures.resolve("toolkit-gtk-client.py").toString(), "--directory", file.parent.toString()),
            gtkEnvironment, artifacts.resolve("gtk-client.log")).use { gtk ->
            val registration = gtk.awaitJson("registered")
            assertEquals(GTK_APP, registration.getValue("app_id").jsonPrimitive.content)
            assertFalse(registration.getValue("registry_is_sandbox_proof").jsonPrimitive.boolean)
            val unique = registration.getValue("unique").jsonPrimitive.content
            val ready = gtk.awaitJson("ready")
            assertEquals(unique, ready.getValue("unique").jsonPrimitive.content)
            assertTrue(ready.getValue("display").jsonPrimitive.content.contains("Wayland"))
            native.await("real GTK parent window mapping") { session.windows.any { it.appId == GTK_APP && it.isMapped } }
            val parent = native.onOwner { session.windows.single { it.appId == GTK_APP }.id }
            fun open(id: String): String {
                gtk.send(buildJsonObject { put("op", "arm"); put("id", id) }.toString())
                assertTrue(gtk.awaitJson("armed", id).getValue("focused").jsonPrimitive.boolean)
                native.focus(parent)
                // The helper merely arms the button. Only this physical Space sequence opens it.
                native.onOwner { devices.key(57, true) }
                native.onOwner { devices.key(57, false) }
                val request = gtk.awaitJson("gtk-request", id)
                assertEquals(unique, request.getValue("unique").jsonPrimitive.content)
                assertTrue(request.getValue("event_time").jsonPrimitive.long > 0)
                var handle: String? = null
                native.await("actual GTK FileChooserNative through official frontend") {
                    val prompt = session.portal.dialogs.prompt.value as? PortalPrompt.FileChooser
                    handle = prompt?.identity?.handle
                    prompt?.identity?.appId == GTK_APP && session.portal.keyboardFocusReady
                }
                return assertNotNull(handle)
            }
            val openHandle = open("open_unicode")
            native.clickFile(file, devices)
            native.await("GTK chooser selection and enabled confirmation") {
                tagNode("portal-file-confirm")?.config?.let { it.getOrNull(SemanticsProperties.Disabled) == null } == true &&
                    semanticsNode {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(file.toString()) == true &&
                            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("portal-file-row-") == true
                    }?.config?.getOrNull(SemanticsProperties.Selected) == true
            }
            native.capture(artifacts.resolve("gtk-native-file-consent.png"))
            native.revealAndClickTag("portal-file-confirm", devices)
            val openWire = gtk.awaitJson("portal-response", "open_unicode")
            assertEquals(openHandle, openWire.getValue("handle").jsonPrimitive.content)
            assertEquals(0, openWire.getValue("response").jsonPrimitive.int)
            val chosen = gtk.awaitJson("gtk-response", "open_unicode")
            assertTrue(chosen.getValue("accepted").jsonPrimitive.boolean)
            assertEquals(-3, chosen.getValue("response").jsonPrimitive.int) // GTK_RESPONSE_ACCEPT
            assertEquals(unique, chosen.getValue("unique").jsonPrimitive.content)
            val uri = chosen.getValue("uri").jsonPrimitive.content
            assertTrue(Files.isSameFile(file, Path.of(URI(uri))), "The actual GTK callback must receive the chosen file identity")
            assertEquals(listOf(uri), openWire.getValue("uris").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(Base64.getEncoder().encodeToString(contents), chosen.getValue("content_base64").jsonPrimitive.content)
            assertEquals(file.toString(), chosen.getValue("filename").jsonPrimitive.content)
            assertContentEquals(contents, Files.readAllBytes(Path.of(URI(uri))))
            native.await("GTK parent regains native focus after choosing") {
                session.portal.dialogs.prompt.value == null && session.windows.any { it.id == parent && it.isFocused }
            }
            native.capture(artifacts.resolve("gtk-native-after-open.png"))

            val cancelHandle = open("cancel")
            native.capture(artifacts.resolve("gtk-native-cancel-consent.png"))
            native.revealAndClickTag("portal-file-cancel", devices)
            val cancelWire = gtk.awaitJson("portal-response", "cancel")
            assertEquals(cancelHandle, cancelWire.getValue("handle").jsonPrimitive.content)
            assertEquals(1, cancelWire.getValue("response").jsonPrimitive.int)
            val cancelled = gtk.awaitJson("gtk-response", "cancel")
            assertFalse(cancelled.getValue("accepted").jsonPrimitive.boolean)
            assertEquals(-6, cancelled.getValue("response").jsonPrimitive.int) // GTK_RESPONSE_CANCEL
            assertEquals(JsonNull, cancelled.getValue("uri"))
            assertEquals(JsonNull, cancelled.getValue("content_base64"))
            assertTrue(cancelWire.getValue("uris").jsonArray.isEmpty())
            native.await("GTK cancellation releases dialog and restores parent focus") {
                session.portal.dialogs.prompt.value == null && session.windows.any { it.id == parent && it.isFocused }
            }
            gtk.send(buildJsonObject { put("op", "quit") }.toString())
            val cleanup = gtk.awaitJson("cleanup")
            assertEquals(2, cleanup.getValue("response_count").jsonPrimitive.int)
            assertEquals(2, cleanup.getValue("portal_response_count").jsonPrimitive.int)
            assertFalse(cleanup.getValue("active_dialog").jsonPrimitive.boolean)
            native.await("the owned GTK parent closes") { session.windows.none { it.id == parent } }
            return buildJsonObject {
                put("registration", registration); put("open", chosen); put("open_wire", openWire)
                put("cancel", cancelled); put("cancel_wire", cancelWire); put("cleanup", cleanup)
            }
        }
    }

    private fun exerciseChromium(
        toolkit: ToolkitNativeHost,
        devices: NativePortalDevices,
        fixtures: Path,
        environment: Map<String, String>,
        artifacts: Path,
        client: Path,
        processes: MutableList<PortalProcess>,
    ): JsonObject {
        val native = toolkit.native
        val sourceProcess = PortalProcess(listOf(client.toString(), SOURCE_APP), environment, artifacts.resolve("browser-source.log")).also(processes::add)
        sourceProcess.awaitLine { it == "READY $SOURCE_APP" }
        sourceProcess.command("title Kons actual browser RGB source")
        sourceProcess.command("pattern")
        sourceProcess.command("animate on")
        native.await("real SHM source in capture inventory") {
            session.windows.any { it.appId == SOURCE_APP && it.isMapped } && toolkit.capture.inventory.value.sources.any { it.appId == SOURCE_APP }
        }
        val sourceId = native.onOwner { session.windows.single { it.appId == SOURCE_APP }.id }
        val source = CaptureSource.Window(sourceId)
        val sourceSize = native.onOwner { toolkit.capture.inventory.value.sources.single { it.source == source }.size }
        assertEquals(160, sourceSize.width)
        assertEquals(96, sourceSize.height)
        fun frameDone(): Long {
            sourceProcess.command("frames")
            return sourceProcess.awaitLine { it.startsWith("FRAMES ") }.removePrefix("FRAMES ").toLong()
        }
        val initialFrameDone = frameDone()
        val profile = Files.createTempDirectory(Path.of(environment.getValue("XDG_CACHE_HOME")), "toolkit-chromium-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        try {
            ToolkitHttpPage(fixtures.resolve("browser.html")).use { page ->
                ToolkitChromium(profile, page.url, environment, artifacts).use { chromium ->
                    Files.writeString(artifacts.resolve("chromium-command.json"), JsonArray(chromium.command.map(::JsonPrimitive)).toString())
                    ToolkitCdp.connect(chromium, profile, page.url, artifacts).use { cdp ->
                        fun snapshot(): JsonObject {
                            chromium.requireAlive()
                            return cdp.evaluate("window.portalMediaFixture.snapshot()").jsonObject
                        }
                        fun checkpoint(label: String): JsonObject = buildJsonObject {
                            put("page", snapshot())
                            put("browser_window", cdp.call("Browser.getWindowForTarget").getValue("result"))
                            put("native", browserNativeState(native))
                        }.also { Files.writeString(artifacts.resolve("browser-$label-state.json"), it.toString()) }
                        try {
                            val observedArguments = chromium.observedArguments(cdp)
                            Files.writeString(artifacts.resolve("chromium-observed-command.json"), JsonArray(observedArguments.map(::JsonPrimitive)).toString())
                            Files.writeString(artifacts.resolve("chromium-version.json"), cdp.call("Browser.getVersion").getValue("result").toString())
                            Files.writeString(artifacts.resolve("chromium-environment.json"), buildJsonObject {
                                for (name in listOf("WAYLAND_DISPLAY", "XDG_RUNTIME_DIR", "XDG_SESSION_TYPE", "XDG_CURRENT_DESKTOP",
                                    "DBUS_SESSION_BUS_ADDRESS", "PIPEWIRE_RUNTIME_DIR", "PIPEWIRE_REMOTE", "DISPLAY")) put(name, environment[name])
                            }.toString())
                            toolkitAwait("the actual browser getDisplayMedia page API") {
                                chromium.requireAlive()
                                cdp.evaluate("typeof window.portalMediaFixture === 'object'").jsonPrimitive.boolean.takeIf { it }
                            }
                            assertTrue(page.requests.get() > 0, "Chromium must actually fetch the loopback fixture")
                            val initial = snapshot()
                            assertTrue(initial.getValue("secureContext").jsonPrimitive.boolean)
                            assertTrue(initial.getValue("getDisplayMediaAvailable").jsonPrimitive.boolean)
                            assertEquals("idle", initial.getValue("state").jsonPrimitive.content)
                            native.await("Chromium is a real mapped Wayland client") {
                                session.windows.any { it.title.contains("Kons portal media verification") && it.isMapped }
                            }
                            val browserWindow = native.onOwner { session.windows.single { it.title.contains("Kons portal media verification") && it.isMapped }.id }
                            native.focus(browserWindow)
                            cdp.screenshot(artifacts.resolve("browser-page-idle.png"))
                            val nativeIdle = awaitNativeBrowserPixels(native, browserWindow, artifacts.resolve("browser-native-idle.png"), preview = false)
                            checkpoint("idle")
                            fun press(code: Int) {
                                native.onOwner { devices.key(code, true) }
                                native.onOwner { devices.key(code, false) }
                            }
                            fun pending(value: JsonObject) {
                                check(value.getValue("state").jsonPrimitive.content == "requesting" &&
                                    value.getValue("requestPending").jsonPrimitive.boolean) {
                                    "Chromium completed getDisplayMedia before Kons consent: $value"
                                }
                            }
                            fun awaitConsent(label: String): PortalPrompt.ScreenCast = toolkitAwait(label) {
                                val value = snapshot()
                                pending(value)
                                native.onOwner {
                                    (session.portal.dialogs.prompt.value as? PortalPrompt.ScreenCast)?.takeIf { prompt ->
                                        session.portal.keyboardFocusReady &&
                                            prompt.model.state.value.choices.any { it.snapshot.source == source && it.preview != null }
                                    }
                                }
                            }
                            fun openPicker(label: String): PortalPrompt.ScreenCast {
                                native.focus(browserWindow)
                                val generation = snapshot().getValue("generation").jsonPrimitive.int
                                cdp.click("#start")
                                val requested = toolkitAwait("trusted browser activation for $label") {
                                    snapshot().takeIf { it.getValue("generation").jsonPrimitive.int == generation + 1 }
                                }
                                pending(requested)
                                assertTrue(requested.getValue("facts").jsonArray.map { it.jsonObject }.any {
                                    it["generation"]?.jsonPrimitive?.int == generation + 1 && it["event"]?.jsonPrimitive?.content == "requesting" &&
                                        it["userActivation"]?.jsonPrimitive?.boolean == true && it["trustedInput"]?.jsonPrimitive?.boolean == true
                                }, "The actual browser request must come from trusted input with user activation")
                                val directPortal = toolkitAwait("Chromium picker keyboard focus or direct Kons consent") {
                                    val value = snapshot()
                                    pending(value)
                                    if (native.onOwner { session.portal.dialogs.prompt.value is PortalPrompt.ScreenCast }) true
                                    else false.takeIf { !value.getValue("documentFocused").jsonPrimitive.boolean }
                                }
                                checkpoint("$label-picker")
                                cdp.screenshot(artifacts.resolve("browser-page-$label-pending.png"))
                                native.capture(artifacts.resolve("browser-native-$label-picker.png"))
                                if (!directPortal) {
                                    // Chromium 156 opens its own picker on the Tab pane. Its delegated
                                    // capturer starts only when Window is focused; Ctrl+Tab is the real
                                    // TabbedPane accelerator, not source auto-selection or a permission grant.
                                    native.onOwner {
                                        check(session.portal.dialogs.prompt.value == null)
                                        check(session.windows.single { it.id == browserWindow }.isFocused)
                                        devices.key(29, true)
                                        devices.key(15, true)
                                    }
                                    native.onOwner { devices.key(15, false); devices.key(29, false) }
                                }
                                return awaitConsent("Chromium $label reaches real Kons ScreenCast consent and RGB source preview")
                            }
                            val approvedHandles = ArrayList<String>()
                            fun approve(prompt: PortalPrompt.ScreenCast) {
                                val handle = prompt.identity.handle
                                check(handle !in approvedHandles && approvedHandles.size < 2) { "Unexpected additional Chromium capture authorization: $handle; approved=$approvedHandles" }
                                native.capture(artifacts.resolve("browser-native-consent-${approvedHandles.size}.png"))
                                native.revealAndClickTag("portal-screencast-choice-window-${sourceId.value}", devices)
                                native.revealAndClickTag("portal-screencast-confirm", devices)
                                approvedHandles.add(handle)
                            }
                            val requestHandle = openPicker("share").identity.handle
                            approve(native.onOwner { session.portal.dialogs.prompt.value as PortalPrompt.ScreenCast })
                            native.await("Chromium's authorized thumbnail stream and dismissed Kons consent") {
                                session.portal.dialogs.prompt.value == null && session.portal.sharing.value.isNotEmpty()
                            }
                            // Chromium may use a placeholder for a delegated source until its own
                            // Share action. Preserve that real UI; validate pixels in the live track
                            // and its native video surface after Share, not in third-party chrome.
                            native.focus(browserWindow)
                            val pickerPath = artifacts.resolve("browser-native-selected-source.png")
                            native.capture(pickerPath)
                            val nativePickerSelection = buildJsonObject {
                                put("file", pickerPath.toString())
                                put("browser_state", snapshot())
                            }
                            checkpoint("selected-source")
                            press(28)
                            val first = toolkitAwait("a live browser track with actual presented video frames") {
                                val value = snapshot()
                                val state = value.getValue("state").jsonPrimitive.content
                                check(state != "error" && state != "cancelled-or-denied") { "Chromium capture failed: $value" }
                                // With persist_mode=0 the real capturer may request fresh consent after
                                // Chromium closes its preview capturer. Approve that actual request too;
                                // never manufacture a restore token or reuse an unconfirmed source.
                                val next = native.onOwner {
                                    (session.portal.dialogs.prompt.value as? PortalPrompt.ScreenCast)?.takeIf {
                                        session.portal.keyboardFocusReady &&
                                            it.model.state.value.choices.any { choice -> choice.snapshot.source == source && choice.preview != null }
                                    }
                                }
                                if (next != null) { approve(next); null } else value.takeIf {
                                    it.getValue("state").jsonPrimitive.content == "sharing" &&
                                        it.getValue("actualFrames").jsonPrimitive.int >= 3 &&
                                        it.getValue("video").jsonObject.getValue("currentTime").jsonPrimitive.double > 0
                                }
                            }
                            assertEquals("live", first.getValue("track").jsonObject.getValue("readyState").jsonPrimitive.content)
                            assertEquals("video", first.getValue("track").jsonObject.getValue("kind").jsonPrimitive.content)
                            assertVideoSize(first, sourceSize.width, sourceSize.height)
                            val playing = toolkitAwait("increasing real video time and frame callbacks") {
                                snapshot().takeIf { value ->
                                    value.getValue("actualFrames").jsonPrimitive.int >= first.getValue("actualFrames").jsonPrimitive.int + 3 &&
                                        value.getValue("video").jsonObject.getValue("currentTime").jsonPrimitive.double >
                                        first.getValue("video").jsonObject.getValue("currentTime").jsonPrimitive.double + 0.05
                                }
                            }
                            assertVideoSize(playing, sourceSize.width, sourceSize.height)
                            val mediaTimes = playing.getValue("facts").jsonArray.map { it.jsonObject }.filter { it["event"]?.jsonPrimitive?.content == "video-frame" }
                                .map { it.getValue("mediaTimeSeconds").jsonPrimitive.double }
                            assertTrue(mediaTimes.size >= 3 && mediaTimes.zipWithNext().all { (a, b) -> b > a }, "Actual requestVideoFrameCallback mediaTime must advance")
                            assertTrue(playing.getValue("facts").jsonArray.map { it.jsonObject }.any {
                                it["event"]?.jsonPrimitive?.content == "requesting" && it["userActivation"]?.jsonPrimitive?.boolean == true
                            }, "The real getDisplayMedia call must originate in browser user activation")
                            startBrowserRecording(cdp)
                            val quadrants = awaitVideoPixels(cdp, listOf(RED, GREEN, BLUE, WHITE), "the native SHM client's four actual RGB quadrants")
                            writeVideoEvidence(artifacts.resolve("browser-video-quadrants.png"), quadrants)
                            native.focus(browserWindow)
                            cdp.screenshot(artifacts.resolve("browser-page-sharing.png"))
                            val nativeSharing = awaitNativeBrowserPixels(native, browserWindow, artifacts.resolve("browser-native-sharing.png"), preview = false)
                            cdp.evaluate("document.querySelector('#video').scrollIntoView({block:'center'}); true")
                            val nativeVideo = awaitNativeBrowserPixels(native, browserWindow,
                                artifacts.resolve("browser-native-video-quadrants.png"), preview = true,
                                videoPrimaries = quadrants.getValue("colorSpace").jsonObject.getValue("primaries").jsonPrimitive.content)
                            checkpoint("sharing")
                            native.await("exactly one real browser sharing session") { session.portal.sharing.value.size == 1 && session.portal.dialogs.prompt.value == null }
                            val sharing = native.onOwner { session.portal.sharing.value.single().sessionHandle }

                            // Changing the real Wayland client's buffers proves the browser is not just
                            // presenting a cached thumbnail or a nonempty, static media frame.
                            sourceProcess.command("color ff1122cc")
                            val changed = awaitVideoPixels(cdp, List(4) { listOf(0x11, 0x22, 0xcc) }, "changed pixels from the still-live native source")
                            writeVideoEvidence(artifacts.resolve("browser-video-changed.png"), changed)
                            cdp.screenshot(artifacts.resolve("browser-page-source-changed.png"))
                            val recording = finishBrowserRecording(cdp, artifacts.resolve("browser-live-source.webm"))
                            val finalFrameDone = frameDone()
                            assertTrue(finalFrameDone > initialFrameDone, "The captured real client's frame_done callbacks must continue")
                            cdp.evaluate("window.__toolkitStoppedTrack = document.querySelector('#video').srcObject.getVideoTracks()[0]; true")
                            cdp.click("#stop")
                            val stopped = toolkitAwait("browser Stop closes its real track and stream") {
                                snapshot().takeIf { it.getValue("state").jsonPrimitive.content == "stopped" && it.getValue("track") == JsonNull }
                            }
                            assertTrue(cdp.evaluate("window.__toolkitStoppedTrack.readyState === 'ended' && document.querySelector('#video').srcObject === null").jsonPrimitive.boolean)
                            native.await("browser track stop revokes the backend stream and sharing indicator") { session.portal.sharing.value.isEmpty() }
                            cdp.screenshot(artifacts.resolve("browser-page-stopped.png"))

                            val cancelledHandle = openPicker("cancel").identity.handle
                            assertTrue(cancelledHandle !in approvedHandles)
                            val beforeCancel = native.onOwner {
                                session.windows.single { it.id == browserWindow }.surfaces.associate { it.id to it.generation }
                            }
                            native.capture(artifacts.resolve("browser-native-cancel-consent.png"))
                            native.revealAndClickTag("portal-screencast-cancel", devices)
                            native.await("Kons cancellation releases the request and sharing lease") {
                                session.portal.dialogs.prompt.value == null && session.portal.sharing.value.isEmpty() && !session.portal.ownsFocus
                            }
                            if (snapshot().getValue("requestPending").jsonPrimitive.boolean) {
                                // Chromium 156 returns to its Tab pane after the system picker cancels.
                                // Wait for that real client redraw, then cancel the browser picker too.
                                native.await("Chromium redraws its picker after system cancellation") {
                                    session.windows.single { it.id == browserWindow }.surfaces.any {
                                        it.isMapped && it.generation != beforeCancel[it.id]
                                    }
                                }
                                native.focus(browserWindow)
                                checkpoint("cancel-return")
                                native.capture(artifacts.resolve("browser-native-cancel-return.png"))
                                press(1)
                            }
                            val cancelled = toolkitAwait("system and browser cancellation reject the actual request") {
                                snapshot().takeIf { it.getValue("state").jsonPrimitive.content == "cancelled-or-denied" }
                            }
                            assertEquals(2, cancelled.getValue("generation").jsonPrimitive.int)
                            assertEquals(0, cancelled.getValue("actualFrames").jsonPrimitive.int)
                            assertEquals(JsonNull, cancelled.getValue("track"))
                            assertFalse(cancelled.getValue("requestPending").jsonPrimitive.boolean)
                            assertTrue(cancelled.getValue("error").jsonObject.getValue("name").jsonPrimitive.content in setOf("NotAllowedError", "AbortError"))
                            assertTrue(cdp.evaluate("document.querySelector('#video').srcObject === null").jsonPrimitive.boolean)
                            assertFalse(cancelled.getValue("facts").jsonArray.map { it.jsonObject }.any {
                                it["generation"]?.jsonPrimitive?.int == 2 && it["event"]?.jsonPrimitive?.content == "sharing"
                            }, "Cancelling the second request must never produce a stream")
                            native.await("cancelled browser request leaves no native stream or consent lease") {
                                session.portal.dialogs.prompt.value == null && session.portal.sharing.value.isEmpty() && !session.portal.ownsFocus
                            }
                            native.focus(browserWindow)
                            cdp.evaluate("window.scrollTo(0, 0); true")
                            cdp.screenshot(artifacts.resolve("browser-page-cancelled.png"))
                            val nativeCancelled = awaitNativeBrowserPixels(native, browserWindow, artifacts.resolve("browser-native-cancelled.png"), preview = false)
                            checkpoint("cancelled")
                            return buildJsonObject {
                                put("pid", chromium.pid); put("url", page.url); put("source_window", sourceId.value)
                                put("observed_arguments", JsonArray(observedArguments.map(::JsonPrimitive)))
                                put("request_handle", requestHandle); put("approved_handles", JsonArray(approvedHandles.map(::JsonPrimitive)))
                                put("cancelled_request_handle", cancelledHandle); put("sharing_session", sharing)
                                put("initial", initial); put("playing", playing); put("quadrants", JsonObject(quadrants.filterKeys { it != "png" }))
                                put("changed", JsonObject(changed.filterKeys { it != "png" })); put("stopped", stopped); put("cancelled", cancelled)
                                put("native_idle", nativeIdle); put("native_picker_selection", nativePickerSelection)
                                put("native_sharing", nativeSharing); put("native_cancelled", nativeCancelled); put("recording", recording)
                                put("native_video", nativeVideo)
                                put("initial_frame_done", initialFrameDone); put("final_frame_done", finalFrameDone)
                                put("approval_input", "native-wlr-pointer"); put("browser_activation_input", "CDP Input.dispatchMouseEvent")
                                put("browser_picker_input", "native-wlr-keyboard Ctrl+Tab, Enter, Escape")
                            }
                        } catch (error: Throwable) {
                            // Retain both sides while Chromium is still alive; the outer failure
                            // handler runs after its owned process/window has already been removed.
                            for (retain in listOf<() -> Unit>(
                                { checkpoint("failure") },
                                { cdp.screenshot(artifacts.resolve("browser-page-failure.png")) },
                                { native.capture(artifacts.resolve("browser-native-failure.png")) },
                            )) try { retain() } catch (diagnostic: Throwable) { error.addSuppressed(diagnostic) }
                            throw error
                        }
                    }
                }
            }
        } finally {
            check(profile.toFile().deleteRecursively()) { "Owned Chromium profile was not removed: $profile" }
        }
    }

    private fun browserNativeState(native: NativePortalHost): JsonObject = native.onOwner {
        buildJsonObject {
            put("focused_slot", session.wm.focusedSlot?.toString())
            put("portal_prompt", session.portal.dialogs.prompt.value?.javaClass?.simpleName)
            put("portal_focus", session.portal.ownsFocus)
            put("portal_keyboard_ready", session.portal.keyboardFocusReady)
            put("sharing_sessions", JsonArray(session.portal.sharing.value.map { JsonPrimitive(it.sessionHandle) }))
            put("windows", JsonArray(session.windows.map { window ->
                buildJsonObject {
                    put("id", window.id.value); put("title", window.title); put("app_id", window.appId)
                    put("mapped", window.isMapped); put("alive", window.isAlive); put("focused", window.isFocused)
                    put("min_size", window.minSize.toString()); put("max_size", window.maxSize.toString())
                    put("content_geometry", window.contentGeometry.toString())
                    put("placed_bounds", session.wm.slotId(window.id)?.let { tagNode("workspace-slot-${it.value}")?.boundsInWindow?.toString() })
                    put("surfaces", JsonArray(window.surfaces.map { surface ->
                        buildJsonObject {
                            put("id", surface.id.value); put("mapped", surface.isMapped); put("alive", surface.isAlive)
                            put("x", surface.x); put("y", surface.y); put("size", surface.size.toString())
                            put("generation", surface.generation)
                        }
                    }))
                }
            }))
        }
    }

    /** Require pixels inside the actual browser's placed native slot, never just its CDP page. */
    private fun awaitNativeBrowserPixels(
        native: NativePortalHost, browser: WindowId, path: Path, preview: Boolean, videoPrimaries: String? = null,
    ): JsonObject =
        toolkitAwait("Chromium's actual native ${if (preview) "RGB source" else "page identity"} pixels in $path") {
            native.capture(path)
            val region = native.onOwner {
                session.wm.slotId(browser)?.let { tagNode("workspace-slot-${it.value}")?.boundsInWindow }
                    ?.takeIf { it.width > 1f && it.height > 1f }
            } ?: return@toolkitAwait null
            val desktop = native.onOwner { backend.desktopBounds }
            Image.makeFromEncoded(Files.readAllBytes(path)).use { image ->
                Bitmap().use { raster ->
                    assertTrue(raster.allocPixels(ImageInfo.makeN32Premul(image.width, image.height)))
                    assertTrue(image.readPixels(raster))
                    assertNotNull(raster.peekPixels()).use { pixels ->
                        val sx = image.width.toFloat() / desktop.width
                        val sy = image.height.toFloat() / desktop.height
                        findNativeBrowserPattern(pixels,
                            Rect(region.left * sx, region.top * sy, region.right * sx, region.bottom * sy), preview, videoPrimaries)
                            ?.let { pattern ->
                                buildJsonObject {
                                    put("file", path.toString()); put("window", browser.value)
                                    put("placed_bounds", region.toString()); put("pattern", pattern)
                                }
                            }
                    }
                }
            }
        }

    private fun findNativeBrowserPattern(pixels: Pixmap, bounds: Rect, preview: Boolean, videoPrimaries: String?): JsonObject? {
        val colors = if (preview) when (videoPrimaries) {
            "bt709" -> intArrayOf(0xff0000, 0x00ff00, 0x0000ff, 0xffffff)
            // Chromium's SMPTE-C/D65 video primaries converted to the native sRGB surface.
            // Raw decoded source RGB is checked separately; do not widen the pixel tolerance.
            "smpte170m" -> intArrayOf(0xf82400, 0x3ffb00, 0x1a23ff, 0xffffff)
            else -> error("Unsupported browser video primaries: $videoPrimaries")
        } else intArrayOf(0x31c1e7, 0xc94bb1, 0xe6b94f)
        val tolerance = if (preview) 12 else 2
        val left = floor(bounds.left).toInt().coerceIn(0, pixels.info.width)
        val right = ceil(bounds.right).toInt().coerceIn(left, pixels.info.width)
        val top = floor(bounds.top).toInt().coerceIn(0, pixels.info.height)
        val bottom = ceil(bounds.bottom).toInt().coerceIn(top, pixels.info.height)
        fun matches(x: Int, y: Int, color: Int): Boolean {
            if (x !in left until right || y !in top until bottom) return false
            val actual = pixels.getColor(x, y)
            return abs(((actual ushr 16) and 255) - ((color ushr 16) and 255)) <= tolerance &&
                abs(((actual ushr 8) and 255) - ((color ushr 8) and 255)) <= tolerance &&
                abs((actual and 255) - (color and 255)) <= tolerance
        }
        for (y in top until bottom step 2) {
            var x = left
            while (x < right) {
                if (!matches(x, y, colors[0])) { x += 2; continue }
                var width = 1
                while (matches(x + width, y, colors[0])) width++
                var height = 1
                while (matches(x, y + height, colors[0])) height++
                if (width >= 8 && height >= 6) {
                    val xs = if (preview) intArrayOf(x + width / 2, x + width * 3 / 2, x + width / 2, x + width * 3 / 2)
                        else intArrayOf(x + width / 2, x + width * 3 / 2, x + width * 5 / 2)
                    val ys = if (preview) intArrayOf(y + height / 2, y + height / 2, y + height * 3 / 2, y + height * 3 / 2)
                        else IntArray(3) { y + height / 2 }
                    if (colors.indices.all { index ->
                            (-2..2).all { dy -> (-2..2).all { dx -> matches(xs[index] + dx, ys[index] + dy, colors[index]) } }
                        }) return buildJsonObject {
                        put("kind", if (preview) "real-native-RGB-source-pixels" else "real-DOM-native-surface-marker")
                        put("cell_width", width); put("cell_height", height)
                        if (preview) put("video_primaries", videoPrimaries)
                        put("expected_rgb", JsonArray(colors.map(::JsonPrimitive)))
                        put("samples", JsonArray(colors.indices.map { index ->
                            buildJsonObject {
                                put("x", xs[index]); put("y", ys[index])
                                put("rgb", pixels.getColor(xs[index], ys[index]) and 0xffffff)
                            }
                        }))
                    }
                }
                x += width
            }
        }
        return null
    }

    private fun startBrowserRecording(cdp: ToolkitCdp) {
        assertTrue(cdp.evaluate("""
            (() => {
              const stream = document.querySelector("#video").srcObject;
              if (!stream || stream.getVideoTracks()[0].readyState !== "live") throw new Error("No real stream to record");
              const mimeType = ["video/webm;codecs=vp8", "video/webm"].find(type => MediaRecorder.isTypeSupported(type));
              if (!mimeType) throw new Error("This Chromium cannot record WebM video evidence");
              const recorder = new MediaRecorder(stream, {mimeType});
              const evidence = {recorder, chunks: [], startedAt: performance.now(), error: null};
              recorder.addEventListener("dataavailable", event => { if (event.data.size) evidence.chunks.push(event.data); });
              recorder.addEventListener("error", event => { evidence.error = event.error?.message || "MediaRecorder error"; });
              window.__toolkitRecording = evidence;
              recorder.start();
              return recorder.state === "recording";
            })()
        """.trimIndent()).jsonPrimitive.boolean)
    }

    private fun finishBrowserRecording(cdp: ToolkitCdp, path: Path): JsonObject {
        val recorded = cdp.evaluate("""
            new Promise((resolve, reject) => {
              const evidence = window.__toolkitRecording;
              if (!evidence || evidence.error || evidence.recorder.state !== "recording") {
                reject(new Error(evidence?.error || "Real stream recording did not remain active")); return;
              }
              evidence.recorder.addEventListener("error", event => reject(new Error(event.error?.message || "Recording failed")), {once: true});
              evidence.recorder.addEventListener("stop", () => {
                const blob = new Blob(evidence.chunks, {type: evidence.recorder.mimeType});
                if (!blob.size) { reject(new Error("The real MediaRecorder produced no video")); return; }
                const reader = new FileReader();
                reader.onerror = () => reject(new Error("Cannot retain recorded stream evidence"));
                reader.onload = () => resolve({mimeType: blob.type, bytes: blob.size,
                  durationMs: performance.now() - evidence.startedAt, state: evidence.recorder.state, data: reader.result});
                reader.readAsDataURL(blob);
              }, {once: true});
              evidence.recorder.stop();
            })
        """.trimIndent()).jsonObject
        assertEquals("inactive", recorded.getValue("state").jsonPrimitive.content)
        assertTrue(recorded.getValue("mimeType").jsonPrimitive.content.startsWith("video/webm"))
        val data = recorded.getValue("data").jsonPrimitive.content
        assertTrue(data.startsWith("data:video/webm") && ";base64," in data)
        val bytes = Base64.getDecoder().decode(data.substringAfter(','))
        assertEquals(recorded.getValue("bytes").jsonPrimitive.int, bytes.size)
        assertTrue(bytes.size > 4 && bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1a, 0x45, -0x21, -0x5d)),
            "The browser must retain a real WebM container, not a generated success marker")
        Files.write(path, bytes)
        return JsonObject(recorded.filterKeys { it != "data" })
    }

    private fun assertVideoSize(snapshot: JsonObject, width: Int, height: Int) {
        val video = snapshot.getValue("video").jsonObject
        val settings = snapshot.getValue("track").jsonObject.getValue("settings").jsonObject
        assertEquals(width, video.getValue("width").jsonPrimitive.int)
        assertEquals(height, video.getValue("height").jsonPrimitive.int)
        assertEquals(width, settings.getValue("width").jsonPrimitive.int)
        assertEquals(height, settings.getValue("height").jsonPrimitive.int)
        assertTrue(video.getValue("readyState").jsonPrimitive.int >= 2)
        assertFalse(video.getValue("paused").jsonPrimitive.boolean)
    }

    private fun awaitVideoPixels(cdp: ToolkitCdp, expected: List<List<Int>>, label: String): JsonObject = toolkitAwait(label) {
        val sampled = cdp.evaluate("""
            (() => {
              const video = document.querySelector("#video");
              if (video.readyState < 2 || !video.videoWidth || !video.videoHeight) return null;
              const canvas = document.createElement("canvas");
              canvas.width = video.videoWidth; canvas.height = video.videoHeight;
              const context = canvas.getContext("2d", {willReadFrequently: true});
              context.drawImage(video, 0, 0);
              const positions = [[.25,.25],[.75,.25],[.25,.75],[.75,.75]];
              const pixels = positions.map(([x,y]) => {
                x = Math.floor(x * canvas.width); y = Math.floor(y * canvas.height);
                return {x, y, rgba: Array.from(context.getImageData(x, y, 1, 1).data)};
              });
              const frame = new VideoFrame(video);
              const colorSpace = frame.colorSpace.toJSON();
              frame.close();
              return {width: canvas.width, height: canvas.height, mediaTime: video.currentTime,
                pixels, colorSpace, png: canvas.toDataURL("image/png")};
            })()
        """.trimIndent())
        if (sampled == JsonNull) null else sampled.jsonObject.takeIf { image ->
            val pixels = image.getValue("pixels").jsonArray.map {
                it.jsonObject.getValue("rgba").jsonArray.map { channel -> channel.jsonPrimitive.int }
            }
            pixels.size == expected.size && pixels.zip(expected).all { (actual, rgb) ->
                actual.size == 4 && actual[3] == 255 && rgb.indices.all { abs(actual[it] - rgb[it]) <= 12 }
            }
        }
    }

    private fun writeVideoEvidence(path: Path, sample: JsonObject) {
        val data = sample.getValue("png").jsonPrimitive.content
        assertTrue(data.startsWith("data:image/png;base64,"))
        writeToolkitPng(path, data.removePrefix("data:image/png;base64,"))
    }

    private fun toolkitEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("WLR_BACKENDS") in setOf("headless", "wayland") && get("WLR_RENDERER") == "gles2") { "Use the isolated native portal runner with real GLES2 rendering" }
        check(get("DBUS_SESSION_BUS_ADDRESS")?.startsWith("unix:") == true) { "An explicit private session bus is required" }
        val home = Path.of(getValue("HOME")).toAbsolutePath().normalize()
        val root = assertNotNull(home.parent)
        val realHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
        check(!home.startsWith(realHome) && root != Path.of("/")) { "An isolated smoke HOME is required" }
        for (name in listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME")) {
            val path = Path.of(getValue(name)).toAbsolutePath().normalize()
            check(path.startsWith(root) && Files.isDirectory(path)) { "$name must be an existing directory in the runner's private root" }
        }
        val runtime = Path.of(getValue("XDG_RUNTIME_DIR"))
        check(Files.isDirectory(runtime) && Files.getPosixFilePermissions(runtime) == PosixFilePermissions.fromString("rwx------")) { "The runner runtime must have mode 0700" }
        check(Files.isDirectory(Path.of(getValue("PIPEWIRE_RUNTIME_DIR"))) && get("PIPEWIRE_REMOTE") == "pipewire-0") { "The runner must provide its isolated real PipeWire/WirePlumber policy instance" }
        check(Files.exists(Path.of(getValue("KONS_PIPEWIRE_CONTROL_SOCKET")))) { "The runner's owned-media control socket is required, not a host PipeWire fallback" }
        for (executable in listOf("/usr/bin/chromium", "/usr/bin/python", "/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-document-portal", "/usr/lib/xdg-permission-store")) {
            check(Files.isExecutable(Path.of(executable))) { "Opted-in native toolkit prerequisite missing: $executable" }
        }
        put("XDG_CURRENT_DESKTOP", "Kons")
        put("XDG_SESSION_TYPE", "wayland")
        put("GSETTINGS_SCHEMA_DIR", "/usr/share/glib-2.0/schemas")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
        // Never let ambient Chromium flags weaken this fixture's sandbox or media path.
        remove("CHROMIUM_FLAGS"); remove("CHROME_FLAGS"); remove("CHROMIUM_USER_FLAGS")
    }

    private fun desktopArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("`", "\\`").replace("$", "\\$") + "\""

    private companion object {
        const val GTK_APP = "uk.yurin.kons.PortalToolkitGtk"
        const val SOURCE_APP = "uk.yurin.kons.PortalToolkitSource"
        const val FRONTEND = "org.freedesktop.portal.Desktop"
        const val BACKEND = "org.freedesktop.impl.portal.desktop.kons"
        const val DOCUMENTS = "org.freedesktop.portal.Documents"
        const val PERMISSION_STORE = "org.freedesktop.impl.portal.PermissionStore"
        const val ROOT = "/org/freedesktop/portal/desktop"
        val RED = listOf(255, 0, 0)
        val GREEN = listOf(0, 255, 0)
        val BLUE = listOf(0, 0, 255)
        val WHITE = listOf(255, 255, 255)
    }
}

private data class ToolkitNativeHost(val native: NativePortalHost, val capture: CaptureService)

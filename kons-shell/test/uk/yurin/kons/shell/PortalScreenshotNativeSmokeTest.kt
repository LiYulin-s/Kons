package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Image
import org.jetbrains.skia.Pixmap
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.LocalCaptureService
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.screenshot.ScreenshotTarget
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.portal.screenshot.PortalPreviewMapping
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.wlroots.WlrootsBackend

/** Real protocol, EGL pixels, native input and official frontend; never a synthetic screenshot. */
@OptIn(InternalComposeUiApi::class)
class PortalScreenshotNativeSmokeTest {
    @Test
    fun screenshotTargetsAndFrozenColorUseAuthorizedUiFreeNativePixels() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        val environment = screenshotEnvironment()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifactsRoot = Files.createDirectories(repo.resolve("build/native-smoke/portals/screenshots"))
        val artifacts = Files.createTempDirectory(artifactsRoot, "run-")
        Files.writeString(artifactsRoot.resolve("latest.txt"), "$artifacts\n")
        val fixture = repo.resolve("kons-shell/test/fixtures/portal")
        val executable = compilePortalClient(repo, artifacts)
        val savedPaths = LinkedHashSet<Path>()
        val processes = ArrayList<PortalProcess>()
        val ownerFailure = AtomicReference<Throwable?>()
        val nativeBackend = AtomicReference<WlrootsBackend?>()
        val ready = CompletableFuture<ScreenshotNativeHost>()
        val draws = AtomicLong()
        var owner: Thread? = null
        var host: NativePortalHost? = null
        var input: NativePortalDevices? = null
        val ownedFiles = ArrayList<Path>()
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val old = failure
                if (old == null) failure = error else old.addSuppressed(error)
            }
        }
        try {
            val appDirectory = Files.createDirectories(Path.of(environment.getValue("XDG_DATA_HOME")).resolve("applications"))
            val entry = appDirectory.resolve("$AppId.desktop")
            check(!Files.exists(entry)) { "Screenshot fixture must not overwrite a desktop entry" }
            Files.writeString(entry, "[Desktop Entry]\nType=Application\nName=Kons Screenshot Verification\nExec=$executable $AppId\n")
            ownedFiles.add(entry)
            val routing = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "screenshot-portals-")
            ownedFiles.add(routing)
            for (name in listOf("kons-screenshot.portal", "screenshot-portals.conf")) {
                val destination = routing.resolve(if (name.endsWith(".portal")) "kons.portal" else "portals.conf")
                Files.copy(fixture.resolve(name), destination)
                ownedFiles.add(destination)
            }
            environment["XDG_DESKTOP_PORTAL_DIR"] = routing.toString()
            val wire = PortalProcess(listOf("/usr/bin/python", fixture.resolve("screenshot-client.py").toString()), environment,
                artifacts.resolve("screenshot-client.log")).also(processes::add)
            wire.awaitJson("ready")
            wire.send(buildJsonObject {
                put("op", "assert-unowned"); put("id", "initial")
                put("names", JsonArray(listOf(Frontend, Backend, Documents, PermissionStore).map(::JsonPrimitive)))
            }.toString())
            wire.awaitJson("unowned", "initial")
            wire.send(buildJsonObject { put("op", "own-frontend"); put("id", "wire-owner") }.toString())
            wire.awaitJson("owned", "wire-owner")

            owner = thread(name = "kons-portal-screenshot-owner") {
                try {
                    runCompose {
                        val backend = LocalWlroots.current
                        nativeBackend.set(backend)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val captures = LocalCaptureService.current
                        val session = rememberShellSession()
                        SideEffect { ready.complete(ScreenshotNativeHost(NativePortalHost(backend, graphics, session, draws, ownerFailure), captures)) }
                        Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                            KonsShell(ShellPreview.None, session)
                        }
                    }
                } catch (error: Throwable) {
                    ownerFailure.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                }
            }
            val media = ready.get(30, TimeUnit.SECONDS)
            val native = media.native.also { host = it }
            native.await("real screenshot backend and output") {
                session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value &&
                    media.capture.inventory.value.sources.any { it.source is CaptureSource.Monitor }
            }
            val devices = native.onOwner { NativePortalDevices(backend) }.also { input = it }
            environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
            val client = PortalProcess(listOf(executable.toString(), AppId), environment, artifacts.resolve("color-window.log")).also(processes::add)
            val foreign = client.awaitLine { it.startsWith("HANDLE ") }.removePrefix("HANDLE ")
            client.awaitLine { it == "READY $AppId" }
            native.await("known native color source") { session.windows.any { it.appId == AppId && it.isMapped } }
            val windowId = native.onOwner { session.windows.single { it.appId == AppId }.id }
            native.focus(windowId)
            client.command("color ff123456")
            val sample = run {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                var found: IntOffset?
                do {
                    native.capture(artifacts.resolve("desktop-before-authorization.png"))
                    found = png(artifacts.resolve("desktop-before-authorization.png")) { _, pixels -> findSolidSample(pixels, KnownRgb) }
                    check(found != null || System.nanoTime() < deadline) { "The real native fixture color 0x${KnownRgb.toString(16)} never became opaque" }
                } while (found == null)
                checkNotNull(found)
            }
            val desktopBounds = native.onOwner { media.capture.inventory.value.desktopBounds }
            val globalSample = sample + desktopBounds.topLeft

            wire.send(buildJsonObject { put("op", "inspect"); put("id", "contract") }.toString())
            val inspection = wire.awaitJson("inspection", "contract")
            assertEquals(3, inspection.getValue("properties").jsonObject.getValue("version").jsonPrimitive.int)
            assertEquals(15, inspection.getValue("properties").jsonObject.getValue("AvailableTargets").jsonPrimitive.int)
            assertScreenshotXml(inspection.getValue("xml").jsonPrimitive.content)

            fun send(id: String, method: String = "Screenshot", options: JsonObject = JsonObject(emptyMap()),
                     mode: String = "backend", stranger: Boolean = false, signature: String? = null): String {
                wire.send(buildJsonObject {
                    put("op", mode); put("id", id); put("method", method); put("parent", "wayland:$foreign")
                    put("app_id", AppId); put("options", options); put("stranger", stranger)
                    if (signature != null) put("signature", signature)
                }.toString())
                return wire.awaitJson("sent", id).getValue("handle").jsonPrimitive.content
            }
            fun screenshotPrompt(handle: String): PortalPrompt.Screenshot {
                native.await("screenshot prompt $handle") {
                    session.portal.dialogs.prompt.value?.identity?.handle == handle && session.portal.keyboardFocusReady
                }
                return native.onOwner { native.session.portal.dialogs.prompt.value as PortalPrompt.Screenshot }
            }
            fun result(id: String, expected: Int): JsonObject {
                val response = wire.awaitJson("response", id)
                assertEquals(expected, response.getValue("response").jsonPrimitive.int)
                if (expected != 0) assertTrue(response.getValue("results").jsonObject.isEmpty())
                native.await("removed screenshot prompt $id") { session.portal.dialogs.prompt.value == null }
                return response
            }
            fun file(id: String, response: JsonObject): Path {
                val path = Path.of(URI(response.getValue("results").jsonObject.getValue("uri").jsonPrimitive.content))
                assertTrue(path.isAbsolute && Files.isRegularFile(path))
                val expectedRoot = Path.of(environment.getValue("XDG_CACHE_HOME")).resolve("kons/portal/screenshots")
                assertEquals(expectedRoot, path.parent)
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(path.parent))
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path))
                assertEquals(0x180, response.getValue("file").jsonObject.getValue("mode").jsonPrimitive.int)
                assertTrue(Files.readAllBytes(path).contentEquals(Base64.getDecoder().decode(
                    response.getValue("file").jsonObject.getValue("png_base64").jsonPrimitive.content)))
                Files.copy(path, artifacts.resolve("$id.png"))
                savedPaths.add(path)
                return path
            }
            fun approveScreenshot() {
                native.await("real preview before screenshot approval") {
                    (session.portal.dialogs.prompt.value as? PortalPrompt.Screenshot)?.model?.state?.value?.canConfirm == true
                }
                native.revealAndClickTag("portal-screenshot-confirm", devices)
            }
            fun cacheContents(): Set<Path> {
                val directory = Path.of(environment.getValue("XDG_CACHE_HOME")).resolve("kons/portal/screenshots")
                return if (!Files.exists(directory)) emptySet() else Files.list(directory).use { it.toList().toSet() }
            }

            // No caller-provided boolean can impersonate the current frontend owner.
            send("stranger", options = buildJsonObject { put("permission_store_checked", true) }, stranger = true)
            assertEquals("org.freedesktop.DBus.Error.AccessDenied", wire.awaitJson("backend-error", "stranger").getValue("error").jsonPrimitive.content)
            val invalid = listOf(
                buildJsonObject { put("target", 0) }, buildJsonObject { put("target", 3) },
                buildJsonObject { put("target", 15) }, buildJsonObject { put("target", 16) },
                buildJsonObject { put("target", "1") }, buildJsonObject { put("interactive", "true") },
                buildJsonObject { put("modal", "false") }, buildJsonObject { put("permission_store_checked", "true") },
            )
            invalid.forEachIndexed { index, options ->
                send("invalid_$index", options = options)
                assertEquals("org.freedesktop.portal.Error.InvalidArgument", wire.awaitJson("backend-error", "invalid_$index").getValue("error").jsonPrimitive.content)
            }
            send("wrong_signature", signature = "sssa{sv}")
            assertEquals("org.freedesktop.DBus.Error.InvalidArgs", wire.awaitJson("backend-error", "wrong_signature").getValue("error").jsonPrimitive.content)
            native.onOwner { assertNull(session.portal.dialogs.prompt.value) }
            assertTrue(cacheContents().isEmpty())

            // Omitted target preserves whole-desktop behavior. modal=false never removes consent.
            val desktopHandle = send("desktop", options = buildJsonObject { put("modal", false); put("permission_store_checked", true) })
            val desktopPrompt = screenshotPrompt(desktopHandle)
            assertTrue(desktopPrompt.modal)
            assertNull(desktopPrompt.model.parameters.target)
            assertEquals(CaptureSelection.Desktop, desktopPrompt.model.state.value.selection)
            native.onOwner {
                val preview = assertNotNull(desktopPrompt.model.state.value.preview)
                val pixel = preview.sample(globalSample)
                assertEquals(0x12 / 255.0, pixel.red); assertEquals(0x34 / 255.0, pixel.green); assertEquals(0x56 / 255.0, pixel.blue)
            }
            native.capture(artifacts.resolve("desktop-with-authorization.png"))
            png(artifacts.resolve("desktop-with-authorization.png")) { _, pixels ->
                assertNotEquals(KnownRgb, pixels.getColor(sample.x, sample.y) and 0xffffff, "The real modal scrim must be present before approval")
            }
            val queuedColor = send("queued_color", method = "PickColor")
            approveScreenshot()
            val desktopResponse = wire.awaitJson("response", "desktop")
            assertEquals(0, desktopResponse.getValue("response").jsonPrimitive.int)
            val desktop = file("screenshot-desktop-no-dialog", desktopResponse)
            png(desktop) { image, pixels ->
                assertEquals(desktopBounds.width, image.width); assertEquals(desktopBounds.height, image.height)
                assertEquals(KnownRgb, pixels.getColor(sample.x, sample.y) and 0xffffff, "The final PNG must exclude the approval Surface and scrim")
            }
            native.await("queued authorization appears only after the UI-free recording") {
                (session.portal.dialogs.prompt.value as? PortalPrompt.PickColor)?.identity?.handle == queuedColor
            }
            wire.send(buildJsonObject { put("op", "close"); put("id", "queued_color") }.toString())
            wire.awaitJson("closed", "queued_color"); result("queued_color", 1)
            val retained = cacheContents()
            val cancelHandle = send("cancel", options = buildJsonObject { put("interactive", true) })
            screenshotPrompt(cancelHandle)
            wire.send(buildJsonObject { put("op", "close"); put("id", "cancel") }.toString())
            wire.awaitJson("closed", "cancel"); result("cancel", 1)
            assertEquals(retained, cacheContents(), "Cancelling must neither create a file nor delete an earlier successful capture")
            assertTrue(Files.isRegularFile(desktop))

            // Source target identity, not an output index or desktop rectangle, chooses the window.
            native.focus(windowId)
            val windowHandle = send("window", options = buildJsonObject { put("target", 2) })
            val windowPrompt = screenshotPrompt(windowHandle)
            val windowIndex = windowPrompt.model.state.value.inventory.sources.indexOfFirst { it.source == CaptureSource.Window(windowId) }
            assertTrue(windowIndex >= 0)
            native.revealAndClickTag("portal-screenshot-source-$windowIndex", devices)
            approveScreenshot()
            val window = file("screenshot-window", result("window", 0))
            png(window) { image, pixels ->
                val size = native.onOwner { media.capture.inventory.value.sources.single { it.source == CaptureSource.Window(windowId) }.size }
                assertEquals(size.width, image.width); assertEquals(size.height, image.height)
                assertEquals(KnownRgb, pixels.getColor(image.width / 2, image.height / 2) and 0xffffff)
                assertEquals(KnownRgb, pixels.getColor(0, 0) and 0xffffff, "Window captures must have no shell decoration")
            }
            native.focus(windowId)
            val activeHandle = send("active", options = buildJsonObject { put("target", 8) })
            val activePrompt = screenshotPrompt(activeHandle)
            assertEquals(windowId, activePrompt.model.activeWindow)
            assertEquals(CaptureSelection.Source(CaptureSource.Window(windowId)), activePrompt.model.state.value.selection)
            approveScreenshot()
            file("screenshot-active-window", result("active", 0)).let { path -> png(path) { image, pixels ->
                assertEquals(KnownRgb, pixels.getColor(image.width / 2, image.height / 2) and 0xffffff)
            } }

            // Drag a genuine area over the frozen desktop preview with real pointer events.
            native.focus(windowId)
            val areaHandle = send("area", options = buildJsonObject { put("target", 4) })
            val areaPrompt = screenshotPrompt(areaHandle)
            native.await("desktop region preview") { areaPrompt.model.state.value.preview != null }
            native.revealAndClickTag("portal-screenshot-preview", devices, horizontalFraction = 0.1f)
            val desired = IntRect(globalSample.x - 3, globalSample.y - 3, globalSample.x + 4, globalSample.y + 4)
            val drag = native.onOwner {
                val node = assertNotNull(tagNode("portal-screenshot-preview"))
                val bounds = node.boundsInWindow
                val frame = assertNotNull(areaPrompt.model.state.value.preview)
                val mapping = PortalPreviewMapping(frame.logicalBounds, frame.size, Size(node.size.width.toFloat(), node.size.height.toFloat()))
                bounds.topLeft + mapping.previewPoint(desired.topLeft) to bounds.topLeft + mapping.previewPoint(IntOffset(desired.right - 1, desired.bottom - 1))
            }
            native.onOwner { devices.move(drag.first); devices.button(true) }
            native.onOwner { devices.move(drag.second) }
            native.onOwner { devices.button(false) }
            native.await("nonempty global region selection") { (areaPrompt.model.state.value.selection as? CaptureSelection.Area)?.bounds?.let { it.width > 0 && it.height > 0 } == true }
            val areaBounds = native.onOwner { (areaPrompt.model.selected() as CaptureSelection.Area).bounds }
            assertTrue(abs(areaBounds.left - desired.left) <= 1 && abs(areaBounds.top - desired.top) <= 1)
            assertTrue(abs(areaBounds.right - desired.right) <= 1 && abs(areaBounds.bottom - desired.bottom) <= 1)
            native.capture(artifacts.resolve("area-selection.png"))
            approveScreenshot()
            val area = file("screenshot-area", result("area", 0))
            png(area) { image, pixels ->
                assertEquals(areaBounds.width, image.width); assertEquals(areaBounds.height, image.height)
                for (y in 0 until image.height) for (x in 0 until image.width) assertEquals(KnownRgb, pixels.getColor(x, y) and 0xffffff)
            }

            val screenHandle = send("monitor", options = buildJsonObject { put("target", 1); put("interactive", true) })
            val screenPrompt = screenshotPrompt(screenHandle)
            val outputIndex = screenPrompt.model.state.value.inventory.sources.indexOfLast { it.source is CaptureSource.Monitor }
            val monitor = screenPrompt.model.state.value.inventory.sources[outputIndex]
            val initialPreviewBitmap = native.onOwner { assertNotNull(screenPrompt.model.state.value.preview).bitmap }
            native.revealAndClickTag("portal-screenshot-source-$outputIndex", devices)
            native.await("monitor immutable preview view") {
                screenPrompt.model.state.value.preview?.logicalBounds == monitor.logicalBounds && screenPrompt.model.state.value.canConfirm
            }
            native.onOwner {
                val preview = assertNotNull(screenPrompt.model.state.value.preview)
                assertSame(initialPreviewBitmap, preview.bitmap, "changing monitor must reuse the pre-authorization desktop pixels")
                assertEquals(monitor.logicalBounds.topLeft - desktopBounds.topLeft, preview.pixelOffset)
                assertEquals(monitor.size, preview.size)
            }
            native.capture(artifacts.resolve("monitor-selection-preview.png"))
            approveScreenshot()
            val output = file("screenshot-monitor", result("monitor", 0))
            png(output) { image, _ -> assertEquals(monitor.size.width, image.width); assertEquals(monitor.size.height, image.height) }

            val colorFiles = cacheContents()
            val colorHandle = send("pick_color", method = "PickColor")
            native.await("explicit color authorization") { (session.portal.dialogs.prompt.value as? PortalPrompt.PickColor)?.let { it.identity.handle == colorHandle && it.frame == null } == true }
            native.revealAndClickTag("portal-pick-color-approve", devices)
            native.await("UI-free frozen color frame") { (session.portal.dialogs.prompt.value as? PortalPrompt.PickColor)?.frame != null }
            native.await("frozen picker composition") { tagNode("portal-pick-color-preview") != null && session.portal.keyboardFocusReady }
            val pixelPoint = native.onOwner {
                val prompt = session.portal.dialogs.prompt.value as PortalPrompt.PickColor
                val frame = assertNotNull(prompt.frame)
                val sampled = frame.sample(globalSample)
                assertEquals(0x12 / 255.0, sampled.red); assertEquals(0x34 / 255.0, sampled.green); assertEquals(0x56 / 255.0, sampled.blue)
                val node = assertNotNull(tagNode("portal-pick-color-preview"))
                node.boundsInWindow.topLeft + PortalPreviewMapping(frame.logicalBounds, frame.size,
                    Size(node.size.width.toFloat(), node.size.height.toFloat())).previewPoint(globalSample)
            }
            native.onOwner { devices.move(pixelPoint) }
            native.capture(artifacts.resolve("pick-color-crosshair-magnifier.png"))
            native.onOwner { devices.move(pixelPoint); devices.button(true) }
            native.onOwner { devices.button(false) }
            val picked = result("pick_color", 0)
            assertEquals("(ddd)", picked.getValue("color_signature").jsonPrimitive.content)
            val rgb = picked.getValue("results").jsonObject.getValue("color").jsonArray.map { it.jsonPrimitive.double }
            listOf(0x12, 0x34, 0x56).forEachIndexed { index, channel -> assertTrue(abs(rgb[index] - channel / 255.0) <= 1.0 / 255.0) }
            assertEquals(colorFiles, cacheContents(), "PickColor must never persist a screenshot")

            val colorCancel = send("color_cancel", method = "PickColor")
            native.await("cancelled color authorization keyboard focus") {
                session.portal.dialogs.prompt.value?.identity?.handle == colorCancel && session.portal.keyboardFocusReady
            }
            native.onOwner { devices.key(1, true) }; native.onOwner { devices.key(1, false) }
            result("color_cancel", 1)
            assertEquals(colorFiles, cacheContents())
            val frozenCancel = send("color_frozen_close", method = "PickColor")
            native.await("second color authorization") { session.portal.dialogs.prompt.value?.identity?.handle == frozenCancel }
            native.revealAndClickTag("portal-pick-color-approve", devices)
            native.await("frozen color picker before Request.Close") {
                (session.portal.dialogs.prompt.value as? PortalPrompt.PickColor)?.frame != null && session.portal.keyboardFocusReady
            }
            wire.send(buildJsonObject { put("op", "close"); put("id", "color_frozen_close") }.toString())
            wire.awaitJson("closed", "color_frozen_close"); result("color_frozen_close", 1)
            assertEquals(colorFiles, cacheContents())

            // Selected native source destruction cancels the registered request, not a fake image.
            native.focus(windowId)
            val vanished = send("source_gone", options = buildJsonObject { put("target", 8) })
            screenshotPrompt(vanished)
            client.command("unmap")
            result("source_gone", 1)
            assertEquals(colorFiles, cacheContents())
            send("missing_active", options = buildJsonObject { put("target", 8) })
            result("missing_active", 2)
            send("missing_window", options = buildJsonObject { put("target", 2) })
            result("missing_window", 2)
            assertEquals(colorFiles, cacheContents())
            client.command("map")
            native.await("remapped real source") { session.windows.any { it.id == windowId && it.isMapped } }
            native.focus(windowId)

            // Switch to the installed official frontend, retaining the same application connection.
            wire.send(buildJsonObject { put("op", "release-frontend"); put("id", "wire-owner") }.toString())
            wire.awaitJson("released", "wire-owner")
            fun service(path: String, name: String, objectPath: String, id: String) {
                wire.send(buildJsonObject { put("op", "watch"); put("id", id); put("name", name); put("path", objectPath) }.toString())
                wire.awaitJson("watching", id)
                val process = PortalProcess(listOf(path), environment, artifacts.resolve("$id.log")).also(processes::add)
                assertEquals(process.pid, wire.awaitJson("owner", id).getValue("pid").jsonPrimitive.long)
                assertTrue(process.isAlive)
            }
            service("/usr/lib/xdg-permission-store", PermissionStore, "/org/freedesktop/impl/portal/PermissionStore", "permission-store")
            service("/usr/lib/xdg-document-portal", Documents, "/org/freedesktop/portal/documents", "documents")
            service("/usr/lib/xdg-desktop-portal", Frontend, Root, "official-frontend")
            wire.send(buildJsonObject { put("op", "register"); put("id", "official-app"); put("app_id", AppId) }.toString())
            wire.awaitJson("registered", "official-app")
            send("frontend_screenshot", options = buildJsonObject { put("interactive", true) }, mode = "frontend")
            native.await("official frontend authorization") { session.portal.dialogs.prompt.value != null && session.portal.keyboardFocusReady }
            if (native.onOwner { session.portal.dialogs.prompt.value is PortalPrompt.Access }) native.revealAndClickTag("portal-grant", devices)
            native.await("official frontend Screenshot implementation prompt") { session.portal.dialogs.prompt.value is PortalPrompt.Screenshot }
            approveScreenshot()
            val official = result("frontend_screenshot", 0)
            assertTrue(Base64.getDecoder().decode(official.getValue("file").jsonObject.getValue("png_base64").jsonPrimitive.content).isNotEmpty(),
                "The actual persistent Registry requester must read its official-frontend screenshot URI")
            Files.write(artifacts.resolve("official-frontend-screenshot.png"), Base64.getDecoder().decode(
                official.getValue("file").jsonObject.getValue("png_base64").jsonPrimitive.content))
            val beforeOfficialCancel = cacheContents()
            send("frontend_cancel", options = buildJsonObject { put("interactive", true) }, mode = "frontend")
            native.await("official frontend screenshot cancellation prompt") { session.portal.dialogs.prompt.value is PortalPrompt.Screenshot }
            native.revealAndClickTag("portal-screenshot-cancel", devices)
            result("frontend_cancel", 1)
            assertEquals(beforeOfficialCancel, cacheContents())
            native.capture(artifacts.resolve("official-before-pick-color.png"))
            val officialSample = png(artifacts.resolve("official-before-pick-color.png")) { _, pixels -> assertNotNull(findSolidSample(pixels, KnownRgb)) } + desktopBounds.topLeft
            send("frontend_color", method = "PickColor", mode = "frontend")
            native.await("official frontend color authorization") {
                (session.portal.dialogs.prompt.value as? PortalPrompt.PickColor)?.frame == null && session.portal.dialogs.prompt.value is PortalPrompt.PickColor
            }
            native.revealAndClickTag("portal-pick-color-approve", devices)
            native.await("official frontend frozen picker") {
                (session.portal.dialogs.prompt.value as? PortalPrompt.PickColor)?.frame != null && tagNode("portal-pick-color-preview") != null &&
                    session.portal.keyboardFocusReady
            }
            val officialPixel = native.onOwner {
                val frame = assertNotNull((session.portal.dialogs.prompt.value as PortalPrompt.PickColor).frame)
                val node = assertNotNull(tagNode("portal-pick-color-preview"))
                node.boundsInWindow.topLeft + PortalPreviewMapping(frame.logicalBounds, frame.size,
                    Size(node.size.width.toFloat(), node.size.height.toFloat())).previewPoint(officialSample)
            }
            native.onOwner { devices.move(officialPixel); devices.button(true) }
            native.onOwner { devices.button(false) }
            val officialColor = result("frontend_color", 0)
            assertEquals("(ddd)", officialColor.getValue("color_signature").jsonPrimitive.content)
            val officialRgb = officialColor.getValue("results").jsonObject.getValue("color").jsonArray.map { it.jsonPrimitive.double }
            listOf(0x12, 0x34, 0x56).forEachIndexed { index, channel -> assertTrue(abs(officialRgb[index] - channel / 255.0) <= 1.0 / 255.0) }
            assertEquals(beforeOfficialCancel, cacheContents())
            savedPaths.addAll(cacheContents())
            Files.writeString(artifacts.resolve("screenshot-results.txt"),
                "PASS real impl wire target/types/access rejection\nPASS desktop/monitor/window/active/region native PNG pixels\n" +
                    "PASS explicit modal consent and no approval pixels\nPASS frozen exact sRGB/magnifier/cancel\n" +
                    "PASS request/source cancellation without artifacts\nPASS 0700/0600 retained screenshot files\n" +
                    "PASS official frontend Registry host screenshot and cancellation (not sandbox proof)\n")
        } catch (error: Throwable) {
            failure = error
            Files.writeString(artifacts.resolve("screenshot-failure.txt"), error.stackTraceToString())
        } finally {
            processes.asReversed().forEach { process -> clean { process.close() } }
            host?.let { native -> clean { native.onOwner { input?.close() } } }
            clean { (host?.backend ?: nativeBackend.get())?.requestStop() }
            owner?.let { thread -> clean { thread.join(45_000); assertFalse(thread.isAlive, "Native screenshot owner must finish teardown") } }
            savedPaths.forEach { path -> clean { assertFalse(Files.exists(path), "Session shutdown must remove its retained capture $path") } }
            ownedFiles.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
        }
        ownerFailure.get()?.let { error -> if (failure == null) failure = error else failure!!.addSuppressed(error) }
        failure?.let { throw it }
    }

    private fun screenshotEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("WLR_BACKENDS") in setOf("headless", "wayland")) { "Use an explicit isolated headless/nested backend" }
        val realHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
        val home = Path.of(checkNotNull(get("HOME"))).toAbsolutePath().normalize()
        val isolatedRoot = assertNotNull(home.parent)
        check(!home.startsWith(realHome) && home != isolatedRoot && isolatedRoot != Path.of("/")) { "An isolated smoke HOME is required" }
        for (name in listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME")) {
            val path = Path.of(checkNotNull(get(name)) { "Missing isolated $name" }).toAbsolutePath().normalize()
            check(path.startsWith(isolatedRoot) && Files.isDirectory(path)) { "$name must be an existing private smoke directory" }
        }
        val address = checkNotNull(get("DBUS_SESSION_BUS_ADDRESS")) { "A private bus is required" }
        val busPath = Regex("(?:^|;)unix:path=([^,;]+)").find(address)?.groupValues?.get(1)?.let(Path::of)
        check(busPath != null && busPath.startsWith(isolatedRoot)) { "Never run native Screenshot tests on the user's session bus" }
        val runtime = Path.of(checkNotNull(get("XDG_RUNTIME_DIR")))
        check(Files.getPosixFilePermissions(runtime) == PosixFilePermissions.fromString("rwx------")) { "Runtime must be 0700" }
        for (path in listOf("/usr/bin/python", "/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-document-portal", "/usr/lib/xdg-permission-store")) {
            check(Files.isExecutable(Path.of(path))) { "Missing native Screenshot prerequisite: $path" }
        }
        put("XDG_CURRENT_DESKTOP", "Kons"); put("XDG_DATA_DIRS", getValue("XDG_DATA_HOME"))
        put("GSETTINGS_SCHEMA_DIR", "/usr/share/glib-2.0/schemas")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
    }

    private fun assertScreenshotXml(xml: String) {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(InputSource(StringReader(xml)))
        val interfaces = document.getElementsByTagName("interface")
        val screenshot = (0 until interfaces.length).map { interfaces.item(it) as Element }
            .single { it.getAttribute("name") == "org.freedesktop.impl.portal.Screenshot" }
        val methods = screenshot.getElementsByTagName("method")
        for (name in listOf("Screenshot", "PickColor")) {
            val method = (0 until methods.length).map { methods.item(it) as Element }.single { it.getAttribute("name") == name }
            val args = method.getElementsByTagName("arg")
            val fields = (0 until args.length).map { args.item(it) as Element }
            assertEquals(listOf("o", "s", "s", "a{sv}"), fields.filter { it.getAttribute("direction") == "in" }.map { it.getAttribute("type") })
            val outputs = fields.filter { it.getAttribute("direction") == "out" }
            assertEquals(listOf("u", "a{sv}"), outputs.map { it.getAttribute("type") })
            assertEquals(listOf("response", "results"), outputs.map { it.getAttribute("name") })
        }
    }

    private fun findSolidSample(pixels: Pixmap, rgb: Int): IntOffset? {
        for (y in 8 until pixels.info.height - 8) for (x in 8 until pixels.info.width - 8) {
            if ((-5..5).all { dy -> (-5..5).all { dx -> (pixels.getColor(x + dx, y + dy) and 0xffffff) == rgb } }) return IntOffset(x, y)
        }
        return null
    }

    private fun <T> png(path: Path, block: (Image, Pixmap) -> T): T = Image.makeFromEncoded(Files.readAllBytes(path)).use { image ->
        Bitmap().use { raster ->
            assertTrue(raster.allocPixels(ImageInfo.makeN32Premul(image.width, image.height)))
            assertTrue(image.readPixels(raster))
            assertNotNull(raster.peekPixels()).use { pixels -> block(image, pixels) }
        }
    }

    private data class ScreenshotNativeHost(val native: NativePortalHost, val capture: CaptureService)
    private companion object {
        const val AppId = "uk.yurin.kons.PortalScreenshotSmoke"
        const val Root = "/org/freedesktop/portal/desktop"
        const val Backend = "org.freedesktop.impl.portal.desktop.kons"
        const val Frontend = "org.freedesktop.portal.Desktop"
        const val Documents = "org.freedesktop.portal.Documents"
        const val PermissionStore = "org.freedesktop.impl.portal.PermissionStore"
        const val KnownRgb = 0x123456
    }
}

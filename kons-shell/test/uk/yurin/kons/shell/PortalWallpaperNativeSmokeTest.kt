package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.wallpaper.PortalWallpaperTarget
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.appearance.WallpaperPreferencesSerializer
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.settings.ShellStateStore
import uk.yurin.wlroots.WlrootsBackend
import org.jetbrains.skia.Rect as SkiaRect

/** Real frontend, native consent, committed DataStore and two complete EGL/compositor lifetimes. */
@OptIn(InternalComposeUiApi::class)
class PortalWallpaperNativeSmokeTest {
    @Test
    fun officialFrontendWallpaperSurvivesSourceDeletionAndANewNativeLogin() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        val environment = wallpaperEnvironment()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifactRoot = Files.createDirectories(repo.resolve("build/native-smoke/portals/wallpaper"))
        val artifacts = Files.createTempDirectory(artifactRoot, "run-")
        Files.writeString(artifactRoot.resolve("latest.txt"), "$artifacts\n")
        val fixture = repo.resolve("kons-shell/test/fixtures/portal")
        val managedDirectory = Path.of(environment.getValue("XDG_DATA_HOME")).resolve("kons/wallpapers")
        val directoryExisted = Files.exists(managedDirectory)
        val copiesBefore = wallpaperFiles(managedDirectory)
        val ownedPaths = ArrayList<Path>()
        val ownedCopies = LinkedHashSet<Path>()
        val runs = ArrayList<WallpaperNativeRun>()
        val evidence = ArrayList<JsonObject>()
        var originalSettings: SettingsState? = null
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        try {
            val executable = compilePortalClient(repo, artifacts)
            val sourceDirectory = Files.createTempDirectory(Path.of(environment.getValue("XDG_CACHE_HOME")), "wallpaper-images-")
            ownedPaths.add(sourceDirectory)
            val approvedSource = sourceDirectory.resolve("有 空格 approved.png").also(ownedPaths::add)
            val rejectedSource = sourceDirectory.resolve("未授权 cancelled.png").also(ownedPaths::add)
            val approvedBytes = quadrantPng(ApprovedColors, "$artifacts/approved")
            val rejectedBytes = quadrantPng(RejectedColors, "$artifacts/rejected")
            Files.write(approvedSource, approvedBytes, CREATE_NEW)
            Files.write(rejectedSource, rejectedBytes, CREATE_NEW)
            Files.write(artifacts.resolve("approved-source.png"), approvedBytes)
            Files.write(artifacts.resolve("rejected-source.png"), rejectedBytes)
            val approvedCopy = managedDirectory.resolve("${sha256(approvedBytes)}.png")
            val rejectedCopy = managedDirectory.resolve("${sha256(rejectedBytes)}.png")
            for (path in listOf(approvedCopy, rejectedCopy)) if (path !in copiesBefore) ownedCopies.add(path)
            assertFalse(Files.exists(approvedCopy), "The run-specific image must not already have a managed copy")
            assertFalse(Files.exists(rejectedCopy), "Cancellation must exercise a fresh image, not a reused copy")

            val applications = Files.createDirectories(Path.of(environment.getValue("XDG_DATA_HOME")).resolve("applications"))
            val desktop = applications.resolve("$WallpaperApp.desktop")
            check(!Files.exists(desktop)) { "Never overwrite an existing fixture desktop identity" }
            ownedPaths.add(desktop)
            Files.writeString(desktop,
                "[Desktop Entry]\nType=Application\nName=Kons Native Wallpaper Verification\nExec=$executable $WallpaperApp\n", CREATE_NEW)
            val routing = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "wallpaper-portals-")
            ownedPaths.add(routing)
            for ((source, destination) in listOf("kons-wallpaper.portal" to "kons.portal", "wallpaper-portals.conf" to "portals.conf")) {
                val path = routing.resolve(destination)
                ownedPaths.add(path)
                Files.copy(fixture.resolve(source), path)
            }
            environment["XDG_DESKTOP_PORTAL_DIR"] = routing.toString()

            val first = WallpaperNativeRun(environment, artifacts.resolve("first-login"), fixture, executable).also(runs::add)
            first.start()
            originalSettings = first.suspendOnOwner { session.settings.state }
            val original = assertNotNull(originalSettings)
            val initialRaw = first.settingsRaw()
            first.native.capture(artifacts.resolve("initial-desktop.png"))

            val cancel = first.request("cancel_background", rejectedSource)
            first.awaitPreview(cancel, PortalWallpaperTarget.Background, RejectedColors, artifacts.resolve("cancel-consent.png"))
            assertEquals(copiesBefore, wallpaperFiles(managedDirectory), "Merely presenting a decoded preview must not copy the image")
            first.escape()
            val cancelled = first.response(cancel, 1)
            assertEquals(original, first.native.onOwner { session.settings.state })
            assertEquals(initialRaw, first.settingsRaw(), "Escape must not commit any wallpaper or settings preference")
            assertEquals(copiesBefore, wallpaperFiles(managedDirectory), "Cancelled consent must not leave a persistent copy")
            evidence += cancelled

            val approval = first.request("approve_background", approvedSource)
            first.awaitPreview(approval, PortalWallpaperTarget.Background, ApprovedColors, artifacts.resolve("approval-consent.png"))
            first.native.onOwner {
                val prompt = session.portal.dialogs.prompt.value as PortalPrompt.Wallpaper
                assertContentEquals(approvedBytes, prompt.image.encoded, "The actual URI's decoded bytes must reach the real consent UI")
                assertEquals(1280, prompt.image.width)
                assertEquals(800, prompt.image.height)
            }
            assertEquals(copiesBefore, wallpaperFiles(managedDirectory))
            first.native.revealAndClickTag("portal-wallpaper-confirm", first.devices)
            val accepted = first.response(approval, 0)

            // Do not awaitIdle here: the immediately observed successful frontend response must already be durable.
            val appliedState = first.native.onOwner { session.settings.state }
            val applied = original.wallpaperKind.copy(imagePath = approvedCopy.toString())
            assertEquals(original.copy(wallpaperKind = applied), appliedState)
            val committedRaw = first.settingsRaw()
            assertCommitted(committedRaw, appliedState)
            Files.writeString(artifacts.resolve("committed-at-response.json"), rawJson(committedRaw).toString())
            assertEquals(copiesBefore + setOf(approvedCopy), wallpaperFiles(managedDirectory), "One atomic managed copy, with no temporary file")
            assertContentEquals(approvedBytes, Files.readAllBytes(approvedCopy))
            Files.copy(approvedCopy, artifacts.resolve("controlled-copy.png"))
            evidence += accepted

            Files.delete(approvedSource)
            assertFalse(Files.exists(approvedSource))
            first.hideRequester()
            evidence += awaitDesktopQuadrants(first.native, artifacts.resolve("first-login-after-source-deletion.png"), appliedState.darkTheme)

            for (target in listOf(PortalWallpaperTarget.Lockscreen, PortalWallpaperTarget.Both)) {
                val id = "unsupported_${target.wireName}"
                val request = first.request(id, rejectedSource, target)
                first.native.await("unsupported target reply or explanatory native dialog") {
                    request.terminal.isDone || session.portal.dialogs.prompt.value?.identity?.handle == request.handle
                }
                val explained = first.native.onOwner { session.portal.dialogs.prompt.value?.identity?.handle == request.handle }
                if (explained) {
                    first.awaitPreview(request, target, RejectedColors, artifacts.resolve("$id-consent.png"))
                    first.native.onOwner {
                        val message = assertNotNull(tagNode("portal-wallpaper-unsupported"))
                        assertTrue(message.config.getOrNull(SemanticsProperties.Text)?.any {
                            it.text.contains("不会更改桌面背景")
                        } == true, "The actual UI must explain that unsupported targets will not change the background")
                        assertNotNull(assertNotNull(tagNode("portal-wallpaper-confirm")).config.getOrNull(SemanticsProperties.Disabled))
                    }
                    first.escape()
                }
                val result = request.terminal.get(30, TimeUnit.SECONDS)
                if (result.getValue("kind").jsonPrimitive.content == "response") {
                    assertEquals(2, result.getValue("response").jsonPrimitive.int)
                    assertTrue(result.getValue("results").jsonObject.isEmpty())
                } else {
                    assertFalse(explained)
                    assertTrue(result.getValue("error").jsonPrimitive.content in setOf(
                        "org.freedesktop.portal.Error.InvalidArgument", "org.freedesktop.portal.Error.NotAllowed",
                        "org.freedesktop.portal.Error.NotSupported", "org.freedesktop.DBus.Error.InvalidArgs",
                        "org.freedesktop.DBus.Error.NotSupported",
                    ), "Only an explicit frontend target rejection, not a transport failure, is acceptable")
                }
                first.native.await("unsupported target dialog removed") { session.portal.dialogs.prompt.value == null }
                assertEquals(appliedState, first.native.onOwner { session.settings.state })
                assertEquals(committedRaw, first.settingsRaw())
                assertEquals(copiesBefore + setOf(approvedCopy), wallpaperFiles(managedDirectory))
                evidence += buildJsonObject {
                    put("target", target.wireName); put("explained_by_native_dialog", explained); put("result", result)
                }
                evidence += awaitDesktopQuadrants(first.native, artifacts.resolve("background-after-$id.png"), appliedState.darkTheme)
            }
            evidence += first.audit("before_logout")
            first.close()
            assertEquals(PortalBackendState.Closed, first.closedBackendState)
            assertTrue(Files.isRegularFile(approvedCopy), "Closing the full first session must retain its committed wallpaper")
            assertFalse(Files.exists(approvedSource))

            // No retained settings host, scene, bus connection or GL context is reused for the second login.
            val second = WallpaperNativeRun(environment, artifacts.resolve("second-login"), fixture, executable).also(runs::add)
            second.start()
            assertTrue(first.native.session !== second.native.session)
            assertTrue(first.native.backend !== second.native.backend)
            second.hideRequester()
            assertEquals(appliedState, second.native.onOwner { session.settings.state }, "A new real SettingsHost must hydrate the copied image")
            val rehydratedRaw = second.settingsRaw()
            assertCommitted(rehydratedRaw, appliedState)
            assertEquals(committedRaw, rehydratedRaw)
            assertContentEquals(approvedBytes, Files.readAllBytes(approvedCopy))
            assertFalse(Files.exists(approvedSource), "The second login must not depend on the removed source")
            Files.writeString(artifacts.resolve("rehydrated-preferences.json"), rawJson(rehydratedRaw).toString())
            evidence += awaitDesktopQuadrants(second.native, artifacts.resolve("second-login-hydrated.png"), appliedState.darkTheme)
            evidence += second.audit("after_login")
            second.close()
            assertEquals(PortalBackendState.Closed, second.closedBackendState)
        } catch (error: Throwable) {
            failure = error
            clean { Files.writeString(artifacts.resolve("wallpaper-failure.txt"), error.stackTraceToString()) }
            runs.lastOrNull()?.takeUnless { it.isClosed }?.hostOrNull?.let { native ->
                clean { native.capture(artifacts.resolve("wallpaper-failure.png")) }
            }
        } finally {
            runs.asReversed().forEach { run -> clean { run.close() } }
            // All native persistence scopes are joined before opening another DataStore for restoration.
            var preferencesRestored = false
            if (runs.none { it.ownerAlive }) {
                originalSettings?.let { original -> clean {
                    val restored = restoreSettings(original)
                    Files.writeString(artifacts.resolve("restored-preferences.json"), rawJson(restored).toString())
                    preferencesRestored = true
                } }
            }
            if (preferencesRestored) {
                for (path in ownedCopies) clean {
                    assertTrue(originalSettings!!.wallpaperKind.imagePath != path.toString())
                    Files.deleteIfExists(path)
                }
                if (!directoryExisted) clean {
                    if (Files.isDirectory(managedDirectory) && wallpaperFiles(managedDirectory).isEmpty()) Files.delete(managedDirectory)
                }
            }
            ownedPaths.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
        }
        failure?.let { throw it }
        Files.writeString(artifacts.resolve("wallpaper-results.json"), buildJsonObject {
            put("status", "passed"); put("backend", environment.getValue("WLR_BACKENDS"))
            put("prefix", environment.getValue("KONS_PORTAL_PREFIX")); put("registry_is_sandbox_proof", false)
            put("source_removed_before_second_login", true); put("native_lifetimes", runs.size)
            put("observations", JsonArray(evidence)); put("logins", JsonArray(runs.map { it.identityEvidence }))
        }.toString())
    }

    private fun assertCommitted(raw: Map<String, String>, expected: SettingsState) {
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(expected, json.decodeFromString(SettingsState.serializer(), raw.getValue("settings")))
        assertEquals(expected.wallpaperKind,
            json.decodeFromString(WallpaperPreferencesSerializer, raw.getValue("wallpaper.mesh")))
    }

    private fun restoreSettings(original: SettingsState): Map<String, String> = runBlocking {
        val job = SupervisorJob()
        try {
            val store = ShellStateStore(CoroutineScope(Dispatchers.IO + job))
            store.saveSettings(original)
            assertEquals(original, store.loadSettings(), "Other native slices must receive their original preferences")
            store.preferences.strings()
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun wallpaperEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("WLR_BACKENDS") in setOf("headless", "wayland")) { "Use the explicit isolated headless/nested native runner" }
        check(get("WLR_RENDERER") == "gles2") { "Native wallpaper evidence requires the real EGL renderer" }
        val prefix = Path.of(checkNotNull(get("KONS_PORTAL_PREFIX")))
        check(prefix.isAbsolute && Files.isExecutable(prefix.resolve("bin/kons-shell"))) { "Install the tested portal distribution first" }
        val realHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
        val home = Path.of(checkNotNull(get("HOME"))).toAbsolutePath().normalize()
        val isolatedRoot = assertNotNull(home.parent)
        check(!home.startsWith(realHome) && isolatedRoot != Path.of("/")) { "Never use the real user's preferences" }
        for (name in listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME")) {
            val path = Path.of(checkNotNull(get(name)) { "Missing isolated $name" }).toAbsolutePath().normalize()
            check(path.startsWith(isolatedRoot) && Files.isDirectory(path)) { "$name must be a private smoke directory" }
        }
        val address = checkNotNull(get("DBUS_SESSION_BUS_ADDRESS")) { "The native runner must provide a private session bus" }
        val bus = Regex("(?:^|;)unix:path=([^,;]+)").find(address)?.groupValues?.get(1)?.let(Path::of)
        check(bus != null && bus.startsWith(isolatedRoot)) { "Refusing the user's session bus" }
        val runtime = Path.of(checkNotNull(get("XDG_RUNTIME_DIR")))
        check(Files.getPosixFilePermissions(runtime) == PosixFilePermissions.fromString("rwx------")) { "Runtime must be 0700" }
        for (path in listOf("/usr/bin/python", "/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-document-portal", "/usr/lib/xdg-permission-store")) {
            check(Files.isExecutable(Path.of(path))) { "Missing native wallpaper prerequisite: $path" }
        }
        put("XDG_CURRENT_DESKTOP", "Kons"); put("XDG_DATA_DIRS", getValue("XDG_DATA_HOME"))
        put("GSETTINGS_SCHEMA_DIR", "/usr/share/glib-2.0/schemas")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
    }

    private fun quadrantPng(colors: List<Int>, identity: String): ByteArray = Surface.makeRasterN32Premul(1280, 800).use { surface ->
        Paint().use { paint ->
            colors.forEachIndexed { index, rgb ->
                paint.color = 0xff000000.toInt() or rgb
                surface.canvas.drawRect(SkiaRect.makeXYWH((index % 2) * 640f, (index / 2) * 400f, 640f, 400f), paint)
            }
            // Run-specific, pixel-real provenance outside the sampled areas prevents accidental hash reuse.
            MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).forEachIndexed { index, value ->
                paint.color = 0xff000000.toInt() or ((value.toInt() and 255) * 0x010101)
                surface.canvas.drawRect(SkiaRect.makeXYWH(index * 2f, 0f, 2f, 2f), paint)
            }
        }
        surface.makeImageSnapshot().use { image -> assertNotNull(image.encodeToData()).use { it.bytes } }
    }

    private companion object {
        val ApprovedColors = listOf(0xe02848, 0x20965a, 0x286cc8, 0xe0b428)
        val RejectedColors = listOf(0x8c34dc, 0xe87828, 0x28c8c0, 0x74c430)
    }
}

private const val WallpaperApp = "uk.yurin.kons.PortalWallpaperSmoke"
private const val WallpaperRoot = "/org/freedesktop/portal/desktop"
private const val WallpaperFrontend = "org.freedesktop.portal.Desktop"
private const val WallpaperBackend = "org.freedesktop.impl.portal.desktop.kons"
private const val WallpaperDocuments = "org.freedesktop.portal.Documents"
private const val WallpaperPermissions = "org.freedesktop.impl.portal.PermissionStore"

private data class NativeWallpaperRequest(val handle: String, val terminal: CompletableFuture<JsonObject>)

@OptIn(InternalComposeUiApi::class)
private class WallpaperNativeRun(
    environment: Map<String, String>,
    private val artifacts: Path,
    private val fixture: Path,
    private val executable: Path,
) : AutoCloseable {
    private val environment = HashMap(environment)
    private val ready = CompletableFuture<NativePortalHost>()
    private val ownerFailure = AtomicReference<Throwable?>()
    private val backend = AtomicReference<WlrootsBackend?>()
    private val draws = AtomicLong()
    private val processes = ArrayList<PortalProcess>()
    private val replies = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "wallpaper-frontend-result").apply { isDaemon = true } }
    private var owner: Thread? = null
    private var input: NativePortalDevices? = null
    private lateinit var wire: PortalProcess
    private lateinit var requester: PortalProcess
    private var parent = ""
    lateinit var native: NativePortalHost
        private set
    val devices: NativePortalDevices get() = assertNotNull(input)
    val hostOrNull: NativePortalHost? get() = if (::native.isInitialized) native else null
    val ownerAlive: Boolean get() = owner?.isAlive == true
    var isClosed = false
        private set
    var closedBackendState: PortalBackendState? = null
        private set
    var identityEvidence: JsonObject = JsonObject(emptyMap())
        private set

    fun start() {
        Files.createDirectories(artifacts)
        wire = PortalProcess(listOf("/usr/bin/python", fixture.resolve("wallpaper-frontend-client.py").toString()), environment,
            artifacts.resolve("frontend-client.log")).also(processes::add)
        wire.awaitJson("ready")
        wire.send(buildJsonObject {
            put("op", "assert-unowned"); put("id", "initial")
            put("names", JsonArray(listOf(WallpaperFrontend, WallpaperBackend, WallpaperDocuments, WallpaperPermissions,
                "uk.yurin.kons.Shell", "org.freedesktop.Notifications").map(::JsonPrimitive)))
        }.toString())
        wire.awaitJson("unowned", "initial")
        owner = thread(name = "kons-portal-wallpaper-${artifacts.fileName}") {
            try {
                runCompose {
                    val wlroots = LocalWlroots.current
                    backend.set(wlroots)
                    val graphics = assertNotNull(LocalGraphics.current)
                    val session = rememberShellSession()
                    SideEffect { ready.complete(NativePortalHost(wlroots, graphics, session, draws, ownerFailure)) }
                    Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                        KonsShell(ShellPreview.None, session)
                    }
                }
            } catch (error: Throwable) {
                ownerFailure.compareAndSet(null, error)
                ready.completeExceptionally(error)
            }
        }
        native = ready.get(30, TimeUnit.SECONDS)
        native.await("wallpaper backend, actual output, metadata and native input") {
            session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value &&
                !backend.desktopBounds.isEmpty && "$WallpaperApp.desktop" in session.applications.snapshot.byId
        }
        suspendOnOwner { session.settings.hydrate(); session.settings.awaitIdle() }
        input = native.onOwner { NativePortalDevices(backend) }
        environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
        requester = PortalProcess(listOf(executable.toString(), WallpaperApp), environment, artifacts.resolve("requester-window.log"))
            .also(processes::add)
        parent = "wayland:" + requester.awaitLine { it.startsWith("HANDLE ") }.removePrefix("HANDLE ")
        requester.awaitLine { it == "READY $WallpaperApp" }
        native.await("real mapped wallpaper requester") { session.windows.any { it.appId == WallpaperApp && it.isMapped } }
        native.focus(native.onOwner { session.windows.single { it.appId == WallpaperApp }.id })
        val permissions = service("/usr/lib/xdg-permission-store", WallpaperPermissions, "/org/freedesktop/impl/portal/PermissionStore", "permission-store")
        val documents = service("/usr/lib/xdg-document-portal", WallpaperDocuments, "/org/freedesktop/portal/documents", "documents")
        val frontend = service("/usr/lib/xdg-desktop-portal", WallpaperFrontend, WallpaperRoot, "frontend")
        wire.send(buildJsonObject { put("op", "register"); put("id", "wallpaper"); put("app_id", WallpaperApp) }.toString())
        val registration = wire.awaitJson("registered", "wallpaper")
        assertEquals(1, registration.getValue("wallpaper_version").jsonPrimitive.int)
        identityEvidence = buildJsonObject {
            put("registration", registration); put("frontend_pid", frontend.pid); put("documents_pid", documents.pid)
            put("permission_store_pid", permissions.pid); put("socket", environment.getValue("WAYLAND_DISPLAY"))
        }
        Files.writeString(artifacts.resolve("identity.json"), identityEvidence.toString())
    }

    private fun service(executable: String, name: String, path: String, id: String): PortalProcess {
        wire.send(buildJsonObject { put("op", "watch"); put("id", id); put("name", name); put("path", path) }.toString())
        wire.awaitJson("watching", id)
        val process = PortalProcess(listOf(executable), environment, artifacts.resolve("$id.log")).also(processes::add)
        val observed = wire.awaitJson("owner", id)
        assertEquals(process.pid, observed.getValue("pid").jsonPrimitive.long, "Only the owned official service may acquire $name")
        assertTrue(process.isAlive)
        return process
    }

    fun <T> suspendOnOwner(block: suspend NativePortalHost.() -> T): T {
        val result = CompletableFuture<T>()
        native.onOwner {
            session.scope.launch {
                try { result.complete(block(native)) } catch (error: Throwable) { result.completeExceptionally(error) }
            }
        }
        return result.get(30, TimeUnit.SECONDS)
    }

    fun settingsRaw(): Map<String, String> = suspendOnOwner {
        session.store.preferences.strings().filterKeys { it == "settings" || it == "wallpaper.mesh" || it.startsWith("launcher.") }
    }

    fun request(id: String, image: Path, target: PortalWallpaperTarget = PortalWallpaperTarget.Background): NativeWallpaperRequest {
        wire.send(buildJsonObject {
            put("op", "request"); put("id", id); put("uri", image.toUri().toASCIIString()); put("parent", parent)
            put("set_on", target.wireName); put("show_preview", true)
        }.toString())
        val sent = wire.awaitJson("request", id)
        assertEquals(image.toUri().toASCIIString(), sent.getValue("uri").jsonPrimitive.content)
        assertEquals(sha256(Files.readAllBytes(image)), sent.getValue("sha256").jsonPrimitive.content)
        return NativeWallpaperRequest(sent.getValue("handle").jsonPrimitive.content,
            CompletableFuture.supplyAsync({ wire.awaitJson("result", id) }, replies))
    }

    fun awaitPreview(request: NativeWallpaperRequest, target: PortalWallpaperTarget, colors: List<Int>, screenshot: Path) {
        native.await("real decoded wallpaper preview and safe cancel focus") {
            val prompt = session.portal.dialogs.prompt.value as? PortalPrompt.Wallpaper
            prompt?.identity?.handle == request.handle && prompt.identity.appId == WallpaperApp && prompt.target == target &&
                session.portal.keyboardFocusReady && tagNode("portal-wallpaper-preview") != null &&
                tagNode("portal-wallpaper-error") == null &&
                tagNode("portal-wallpaper-cancel")?.config?.getOrNull(SemanticsProperties.Focused) == true
        }
        assertFalse(request.terminal.isDone, "Showing a preview cannot complete the wallpaper request")
        native.revealAndClickTag("portal-wallpaper-preview", devices)
        val bounds = native.onOwner { assertNotNull(tagNode("portal-wallpaper-preview")).boundsInWindow }
        val observations = awaitQuadrants(native, screenshot, colors, bounds = bounds)
        Files.writeString(screenshot.resolveSibling("${screenshot.fileName}.pixels.json"), observations.toString())
        assertFalse(request.terminal.isDone, "A native pointer click on the preview is not approval")
    }

    fun escape() {
        native.await("dialog keyboard focus before physical Escape") { session.portal.keyboardFocusReady }
        native.onOwner { devices.key(1, true) }
        native.onOwner { devices.key(1, false) }
    }

    fun response(request: NativeWallpaperRequest, expected: Int): JsonObject {
        val response = request.terminal.get(30, TimeUnit.SECONDS)
        assertEquals("response", response.getValue("kind").jsonPrimitive.content)
        assertEquals(expected, response.getValue("response").jsonPrimitive.int)
        assertEquals(request.handle, response.getValue("handle").jsonPrimitive.content)
        assertTrue(response.getValue("method_returned").jsonPrimitive.boolean)
        assertTrue(response.getValue("results").jsonObject.isEmpty())
        native.await("completed wallpaper consent removed") { session.portal.dialogs.prompt.value == null }
        return response
    }

    fun hideRequester() {
        requester.command("unmap")
        native.await("requester unmapped so native pixels are wallpaper only") { session.windows.none { it.appId == WallpaperApp } }
        parent = ""
    }

    fun audit(id: String): JsonObject {
        wire.send(buildJsonObject { put("op", "audit"); put("id", id) }.toString())
        return wire.awaitJson("audit", id)
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        processes.asReversed().forEach { process -> clean { process.close() } }
        hostOrNull?.let { host ->
            clean { host.onOwner { input?.close(); input = null } }
            clean {
                suspendOnOwner {
                    session.settings.awaitIdle()
                    session.shutdown()
                    closedBackendState = session.portal.backend.state.value
                    assertNull(session.portal.dialogs.prompt.value)
                }
            }
        }
        clean { (hostOrNull?.backend ?: backend.get())?.requestStop() }
        clean { owner?.join(45_000); assertFalse(ownerAlive, "The full native session and its persistence scope must stop before another login") }
        clean {
            hostOrNull?.session?.persistenceScope?.coroutineContext?.get(Job)?.let { job ->
                runBlocking { job.cancelAndJoin() }
            }
        }
        clean { replies.shutdownNow(); assertTrue(replies.awaitTermination(5, TimeUnit.SECONDS), "The owned response reader must finish") }
        ownerFailure.get()?.let { error -> clean { throw AssertionError("Native wallpaper compositor failed", error) } }
        failure?.let { throw it }
    }
}

private fun wallpaperFiles(directory: Path): Set<Path> =
    if (Files.isDirectory(directory)) Files.list(directory).use { it.toList().toSet() } else emptySet()

private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun rawJson(raw: Map<String, String>): JsonObject = JsonObject(raw.mapValues { JsonPrimitive(it.value) })

@OptIn(InternalComposeUiApi::class)
private fun awaitDesktopQuadrants(native: NativePortalHost, screenshot: Path, darkTheme: Boolean): JsonObject {
    native.await("no portal, launcher or image failure over desktop proof") {
        session.portal.dialogs.prompt.value == null && !session.portal.ownsFocus && tagNode("wallpaper-image-error") == null
    }
    return awaitQuadrants(native, screenshot, listOf(0xe02848, 0x20965a, 0x286cc8, 0xe0b428),
        opacity = if (darkTheme) 0.86 else 0.96)
}

/** Advances actual recorded native frames; readiness is pixels, never a guessed animation/IO sleep. */
private fun awaitQuadrants(
    native: NativePortalHost,
    screenshot: Path,
    colors: List<Int>,
    opacity: Double = 1.0,
    bounds: Rect? = null,
): JsonObject {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    while (true) {
        native.capture(screenshot)
        var matches = true
        val observation = Image.makeFromEncoded(Files.readAllBytes(screenshot)).use { image ->
            Bitmap().use { raster ->
                assertTrue(raster.allocPixels(ImageInfo.makeN32Premul(image.width, image.height)))
                assertTrue(image.readPixels(raster))
                assertNotNull(raster.peekPixels()).use { pixels ->
                    val area = bounds ?: Rect(0f, 0f, image.width.toFloat(), image.height.toFloat())
                    val samples = colors.mapIndexed { index, color ->
                        val x = (area.left + area.width * if (index % 2 == 0) 0.25f else 0.75f).roundToInt()
                        val y = (area.top + area.height * if (index / 2 == 0) 0.25f else 0.75f).roundToInt()
                        check(x in 2 until image.width - 2 && y in 2 until image.height - 2) { "Preview sample lies outside the actual native screenshot" }
                        val expected = listOf(16, 8, 0).map { shift -> (((color shr shift) and 255) * opacity).roundToInt() }
                        val actual = pixels.getColor(x, y)
                        for (dy in -2..2) for (dx in -2..2) {
                            val pixel = pixels.getColor(x + dx, y + dy)
                            if (listOf(16, 8, 0).mapIndexed { channel, shift ->
                                    abs(((pixel shr shift) and 255) - expected[channel]) <= 3
                                }.any { !it }) matches = false
                        }
                        buildJsonObject {
                            put("x", x); put("y", y); put("source_rgb", color); put("observed_rgb", actual and 0xffffff)
                            put("expected_rgb", JsonArray(expected.map(::JsonPrimitive)))
                        }
                    }
                    buildJsonObject {
                        put("screenshot", screenshot.toString()); put("width", image.width); put("height", image.height)
                        put("wallpaper_opacity", opacity); put("samples", JsonArray(samples))
                    }
                }
            }
        }
        if (matches) return observation
        check(System.nanoTime() < deadline) { "Known quadrants did not appear in actual native pixels: $observation" }
    }
}

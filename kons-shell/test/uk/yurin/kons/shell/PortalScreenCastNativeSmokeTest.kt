package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.freedesktop.dbus.types.UInt32
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot
import uk.yurin.kons.capture.LocalCaptureService
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.WlrootsBackend

/** Official frontend FD -> inherited FD -> independent C/libspa consumer, with real native input. */
@OptIn(InternalComposeUiApi::class)
class PortalScreenCastNativeSmokeTest {
    @Test
    fun realFrontendMediaFramesBackpressureResizeSourcesAndCoreRebuild() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        val environment = mediaEnvironment()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val fixtures = repo.resolve("kons-shell/test/fixtures/portal")
        val artifactRoot = Files.createDirectories(repo.resolve("build/native-smoke/portals/screencast"))
        val artifacts = Files.createTempDirectory(artifactRoot, "run-")
        Files.writeString(artifactRoot.resolve("latest.txt"), "$artifacts\n")
        val client = compilePortalClient(repo, artifacts)
        val consumer = artifacts.resolve("pipewire-consumer")
        val flags = runPortalCommand(listOf("pkg-config", "--cflags", "--libs", "libpipewire-0.3")).trim().split(Regex("\\s+"))
        Files.writeString(artifacts.resolve("consumer-build.log"), runPortalCommand(
            listOf("cc", "-std=c11", "-Wall", "-Wextra", "-Werror", fixtures.resolve("pipewire-consumer.c").toString()) +
                flags + listOf("-o", consumer.toString()), environment))
        val ownedFiles = ArrayList<Path>()
        val processes = ArrayList<PortalProcess>()
        val ready = CompletableFuture<MediaNativeHost>()
        val failure = AtomicReference<Throwable?>()
        val nativeBackend = AtomicReference<WlrootsBackend?>()
        val draws = AtomicLong()
        val pulse = mutableIntStateOf(0)
        var owner: Thread? = null
        var host: MediaNativeHost? = null
        var input: NativePortalDevices? = null
        var actions: MediaNativeActions? = null
        var observer: DesktopBus? = null
        var thrown: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = thrown
                if (previous == null) thrown = error else previous.addSuppressed(error)
            }
        }
        try {
            val applications = Files.createDirectories(Path.of(environment.getValue("XDG_DATA_HOME")).resolve("applications"))
            for ((id, name) in listOf(APP to "Kons media requester", SOURCE_A to "Kons media source A", SOURCE_B to "Kons media source B")) {
                val entry = applications.resolve("$id.desktop")
                Files.writeString(entry, "[Desktop Entry]\nType=Application\nName=$name\nExec=$client $id\nTerminal=false\n", CREATE_NEW)
                ownedFiles.add(entry)
            }
            val routes = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "media-portals-")
            ownedFiles.add(routes)
            for ((from, to) in listOf("kons-screencast.portal" to "kons.portal", "screencast-portals.conf" to "portals.conf")) {
                val path = routes.resolve(to)
                Files.copy(fixtures.resolve(from), path)
                ownedFiles.add(path)
            }
            environment["XDG_DESKTOP_PORTAL_DIR"] = routes.toString()
            val bus = DesktopBus.connect(environment.getValue("DBUS_SESSION_BUS_ADDRESS")).also { observer = it }
            for (name in listOf(FRONTEND, BACKEND, DOCUMENTS, PERMISSION_STORE)) {
                assertEquals(null, bus.getNameOwner(name), "The private media fixture must not reuse an existing owner of $name")
            }
            owner = thread(name = "kons-portal-media-owner") {
                try {
                    runCompose {
                        val native = LocalWlroots.current
                        nativeBackend.set(native)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val capture = LocalCaptureService.current
                        val session = rememberShellSession()
                        val outputs by native.outputs.collectAsState()
                        val outputStates = outputs.map { it.state.collectAsState().value }
                        SideEffect { ready.complete(MediaNativeHost(NativePortalHost(native, graphics, session, draws, failure), capture)) }
                        Box(Modifier.fillMaxSize().drawWithContent {
                            pulse.intValue
                            drawContent()
                            // Real source markers, drawn into the shared desktop Picture. They are
                            // outside the consent dialog and differ between actual monitor sources.
                            val desktop = native.desktopBounds
                            for ((index, output) in outputStates.withIndex()) {
                                if (!output.isAlive || !output.enabled) continue
                                drawRect(if (index == 0) Color.Red else Color.Cyan,
                                    Offset((output.bounds.left - desktop.left).toFloat(), (output.bounds.bottom - desktop.top - 24).toFloat()),
                                    Size(24f, 24f))
                            }
                            draws.incrementAndGet()
                        }) { KonsShell(ShellPreview.None, session) }
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                }
            }
            val media = ready.get(30, TimeUnit.SECONDS).also { host = it }
            val native = media.native
            native.await("real media backend, outputs, and input readiness") {
                session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value &&
                    media.capture.inventory.value.sources.any { it.source is CaptureSource.Monitor }
            }
            val devices = native.onOwner { NativePortalDevices(backend) }.also { input = it }
            environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
            fun service(command: String, name: String, label: String) {
                val ownerName = CompletableFuture<String>()
                bus.subscribeSignal("org.freedesktop.DBus", "NameOwnerChanged", "/org/freedesktop/DBus", "org.freedesktop.DBus") { call ->
                    if (call.string(0) == name && call.string(2).isNotEmpty()) ownerName.complete(call.string(2))
                }.use {
                    assertEquals(null, bus.getNameOwner(name))
                    val process = PortalProcess(listOf(command), environment, artifacts.resolve("$label.log")).also(processes::add)
                    val unique = ownerName.get(30, TimeUnit.SECONDS)
                    bus.callBlocking("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetConnectionUnixProcessID", "s", listOf(unique)).use { reply ->
                        assertEquals(process.pid, (reply.values.single() as UInt32).toLong(), "The fixture must own its official $name process")
                    }
                }
            }
            service("/usr/lib/xdg-permission-store", PERMISSION_STORE, "permission-store")
            service("/usr/lib/xdg-document-portal", DOCUMENTS, "documents")
            service("/usr/lib/xdg-desktop-portal", FRONTEND, "frontend")
            val driver = MediaNativeActions(media, devices, client, environment, artifacts, draws) {
                native.onOwner { pulse.intValue++ }
            }.also { actions = it }
            val results = ArrayList<JsonObject>()
            for (scenario in listOf("no-consumer", "slow-consumer", "resize", "stop", "unmap", "source-identity", "monitors", "core-death", "restart")) {
                driver.ensureCore()
                val directory = Files.createDirectories(artifacts.resolve(scenario))
                PortalProcess(listOf("/usr/bin/python", fixtures.resolve("media-harness.py").toString(),
                    "--consumer", consumer.toString(), "--app-id", APP, "--scenario", scenario,
                    "--output-dir", directory.toString()), environment, directory.resolve("harness.log")).use { harness ->
                    while (true) {
                        val message = Json.parseToJsonElement(harness.awaitLine { line ->
                            Json.parseToJsonElement(line).jsonObject["event"]?.jsonPrimitive?.content in
                                setOf("action", "scenario-complete", "scenario-error")
                        }).jsonObject
                        when (message.getValue("event").jsonPrimitive.content) {
                            "scenario-error" -> error("Real $scenario scenario failed: $message")
                            "scenario-complete" -> {
                                assertEquals(scenario, message.getValue("scenario").jsonPrimitive.content)
                                assertEquals(0, message.getValue("audit").jsonObject.getValue("errors").jsonPrimitive.int)
                                assertFalse(message.getValue("audit").jsonObject.getValue("registry_is_sandbox_proof").jsonPrimitive.boolean)
                                driver.completed(scenario, message)
                                Files.writeString(directory.resolve("observed-result.json"), message.toString())
                                results.add(message)
                                break
                            }
                            "action" -> {
                                val result = driver.perform(message.getValue("action").jsonPrimitive.content, message.getValue("arguments").jsonObject)
                                harness.send(buildJsonObject {
                                    put("id", message.getValue("id")); put("ok", true); put("result", result)
                                }.toString())
                            }
                        }
                    }
                    val cleanup = Json.parseToJsonElement(harness.awaitLine { line ->
                        val event = Json.parseToJsonElement(line).jsonObject
                        event["event"]?.jsonPrimitive?.content == "frontend" &&
                            event["fact"]?.jsonObject?.get("event")?.jsonPrimitive?.content == "cleanup"
                    }).jsonObject.getValue("fact").jsonObject
                    assertEquals(0, cleanup.getValue("held_fds").jsonPrimitive.int)
                }
                native.await("all $scenario sessions and indicator rows revoked") { session.portal.sharing.value.isEmpty() }
            }
            Files.writeString(artifacts.resolve("media-results.json"), JsonArray(results).toString())
        } catch (error: Throwable) {
            thrown = error
            Files.writeString(artifacts.resolve("media-failure.txt"), error.stackTraceToString())
        } finally {
            clean { actions?.close() }
            processes.asReversed().forEach { process -> clean { process.close() } }
            clean { observer?.close() }
            host?.native?.let { native -> clean { native.onOwner { input?.close() } } }
            clean { nativeBackend.get()?.requestStop() }
            clean { owner?.join(30_000) }
            clean { assertFalse(owner?.isAlive == true, "Media compositor, producer loops and callbacks must drain before native shutdown") }
            ownedFiles.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
            failure.get()?.let { error -> clean { throw AssertionError("Media native compositor failed", error) } }
        }
        thrown?.let { throw it }
    }

    private fun mediaEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("KONS_PORTAL_NATIVE_SMOKE") == "1" && get("WLR_BACKENDS") in setOf("headless", "wayland")) { "Use the isolated portal smoke runner" }
        check(get("DBUS_SESSION_BUS_ADDRESS")?.startsWith("unix:") == true) { "An explicit private session bus is required" }
        val realHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
        val home = Path.of(getValue("HOME")).toAbsolutePath().normalize()
        val root = assertNotNull(home.parent)
        check(!home.startsWith(realHome) && root != Path.of("/")) { "An isolated smoke HOME is required" }
        for (name in listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME")) {
            val path = Path.of(getValue(name)).toAbsolutePath().normalize()
            check(path.startsWith(root) && Files.isDirectory(path)) { "$name must belong to the smoke runner's private directory" }
        }
        check(Files.exists(Path.of(getValue("KONS_PIPEWIRE_CONTROL_SOCKET")))) { "The runner must provide its owned-media control socket" }
        check(getValue("PIPEWIRE_REMOTE") == "pipewire-0")
        check(Files.isDirectory(Path.of(getValue("PIPEWIRE_RUNTIME_DIR"))))
        put("XDG_CURRENT_DESKTOP", "Kons")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
    }

    companion object {
        private const val APP = "uk.yurin.kons.PortalMediaSmoke"
        private const val SOURCE_A = "uk.yurin.kons.PortalMediaSourceA"
        private const val SOURCE_B = "uk.yurin.kons.PortalMediaSourceB"
        private const val FRONTEND = "org.freedesktop.portal.Desktop"
        private const val BACKEND = "org.freedesktop.impl.portal.desktop.kons"
        private const val DOCUMENTS = "org.freedesktop.portal.Documents"
        private const val PERMISSION_STORE = "org.freedesktop.impl.portal.PermissionStore"
    }
}

private data class MediaNativeHost(val native: NativePortalHost, val capture: CaptureService)

/** Every action response is derived from real input, inventory, daemon ownership, or frame_done. */
@OptIn(InternalComposeUiApi::class)
private class MediaNativeActions(
    private val media: MediaNativeHost,
    private val input: NativePortalDevices,
    private val executable: Path,
    private val environment: Map<String, String>,
    private val artifacts: Path,
    private val draws: AtomicLong,
    private val invalidateRecording: () -> Unit,
) : AutoCloseable {
    private val native get() = media.native
    private data class Source(val appId: String, val process: PortalProcess, val id: WindowId, val color: List<Int>) {
        val identity get() = "window-${id.value}"
        val source get() = CaptureSource.Window(id)
    }
    private val sources = LinkedHashMap<String, Source>()
    private var prepareCount = 0
    private var offWorkspace = false
    private var coreStopped = false

    fun perform(action: String, arguments: JsonObject): JsonObject = when (action) {
        "prepare-source" -> prepare(arguments)
        "select-source", "select-sources" -> select(arguments)
        "recording-boundary" -> boundary()
        "resize-source" -> resize()
        "stop-sharing" -> {
            val path = arguments.getValue("session_path").jsonPrimitive.content
            native.clickTag("portal-sharing-stop-$path", input)
            native.await("sharing stop button revokes its actual session") { session.portal.sharing.value.none { it.sessionHandle == path } }
            buildJsonObject { put("session_path", path); put("stop_input", "native-pointer") }
        }
        "unmap-source" -> {
            val source = sources.getValue("first")
            source.process.command("unmap")
            native.await("actual source unmap removes inventory") { media.capture.inventory.value.sources.none { it.source == source.source } }
            buildJsonObject { put("identity", source.identity); put("mapped", false) }
        }
        "kill-core" -> control("stop").also { coreStopped = true }
        "restart-core" -> control("start").also {
            coreStopped = false
            native.await("old authorization is not restored after core restart") { session.portal.sharing.value.isEmpty() }
        }
        "focus-source" -> {
            val source = sources.getValue(arguments.getValue("source").jsonPrimitive.content)
            native.focus(source.id)
            buildJsonObject { put("identity", source.identity); put("focused", native.onOwner { session.windows.single { it.id == source.id }.isFocused }) }
        }
        else -> error("Unknown real media runner action: $action")
    }

    private fun prepare(arguments: JsonObject): JsonObject {
        closeSources()
        val scenario = arguments.getValue("scenario").jsonPrimitive.content
        offWorkspace = scenario == "no-consumer"
        prepareCount++
        fun source(key: String, appId: String, color: String, rgb: List<Int>): Source {
            val process = PortalProcess(listOf(executable.toString(), appId), environment, artifacts.resolve("source-$prepareCount-$key.log"))
            try {
                process.awaitLine { it == "READY $appId" }
                native.await("real $appId source mapping") { session.windows.any { it.appId == appId && it.isMapped } }
                val id = native.onOwner { session.windows.single { it.appId == appId }.id }
                native.await("real $appId workspace reconciliation") { session.wm.slotId(id) != null }
                process.command("title Identical native media title")
                process.command("color $color")
                native.await("native source title update") { media.capture.inventory.value.sources.any { it.source == CaptureSource.Window(id) && it.title == "Identical native media title" } }
                return Source(appId, process, id, rgb).also { sources[key] = it }
            } catch (error: Throwable) {
                process.close()
                throw error
            }
        }
        val first = source("first", SOURCE_A, "ff1122cc", listOf(0x11, 0x22, 0xcc))
        if (scenario == "source-identity") source("second", SOURCE_B, "ffffcc00", listOf(255, 204, 0))
        if (offWorkspace) {
            native.onOwner {
                val slot = assertNotNull(session.wm.slotId(first.id))
                val other = session.wm.workspaces.first { it.id != session.wm.activeWorkspaceId }.id
                assertTrue(session.wm.moveSlotToWorkspace(slot, other))
            }
            native.await("mapped source is really outside the displayed workspace") { first.id !in session.wm.activeWindows() }
        }
        for (source in sources.values) source.process.command("animate on")
        val firstFrameCount = frames(first)
        return buildJsonObject {
            put("scenario", scenario); put("first", sourceFacts(first)); put("off_workspace", offWorkspace)
            put("initial_frame_done", firstFrameCount)
            sources["second"]?.let { put("second", sourceFacts(it)) }
            if (scenario == "monitors") put("monitors", monitorFacts())
        }
    }

    private fun sourceFacts(source: Source): JsonObject = buildJsonObject {
        val snapshot = snapshot(source.source)
        put("identity", source.identity)
        put("app_id", source.appId)
        put("title", snapshot.title)
        put("size", ints(snapshot.size.width, snapshot.size.height))
        // Only pixel 0,0 animates; this center pixel is an actual fixed SHM client color.
        put("pixels", JsonArray(listOf(JsonArray(listOf(JsonPrimitive(80), JsonPrimitive(48), JsonArray(source.color.map(::JsonPrimitive)))))))
    }

    private fun monitorFacts(): JsonArray {
        val monitors = native.onOwner { media.capture.inventory.value.sources.filter { it.source is CaptureSource.Monitor } }
        return JsonArray(monitors.mapIndexed { index, source -> buildJsonObject {
            put("source", "monitor-$index"); put("identity", controlId(assertNotNull(source.source)))
            put("position", ints(source.logicalBounds.left, source.logicalBounds.top))
            put("size", ints(source.size.width, source.size.height))
            val rgb = if (index == 0) listOf(255, 0, 0) else listOf(0, 255, 255)
            put("pixels", JsonArray(listOf(JsonArray(listOf(JsonPrimitive(8), JsonPrimitive(source.size.height - 8), JsonArray(rgb.map(::JsonPrimitive)))))))
        } })
    }

    private fun select(arguments: JsonObject): JsonObject {
        val handle = arguments.getValue("request_path").jsonPrimitive.content
        val labels = arguments["sources"]?.jsonArray?.map { it.jsonPrimitive.content }
            ?: listOf(arguments.getValue("source").jsonPrimitive.content)
        val identities = labels.map { label -> when {
            label.startsWith("monitor-") -> {
                val index = label.removePrefix("monitor-").toInt()
                native.onOwner { assertNotNull(media.capture.inventory.value.sources.filter { it.source is CaptureSource.Monitor }[index].source) }
            }
            else -> sources.getValue(if (label == "selected") "first" else label).source
        } }
        native.await("real screen sharing consent and captured source previews") {
            val prompt = session.portal.dialogs.prompt.value as? PortalPrompt.ScreenCast
            prompt?.identity?.handle == handle && session.portal.keyboardFocusReady &&
                identities.all { source -> prompt.model.state.value.choices.any { it.snapshot.source == source && it.preview != null } } &&
                tagNode("portal-screencast-cancel")?.config?.getOrNull(SemanticsProperties.Focused) == true
        }
        native.capture(artifacts.resolve("consent-$prepareCount-${arguments.getValue("session").jsonPrimitive.content}.png"))
        for (source in identities) native.revealAndClickTag("portal-screencast-choice-${controlId(source)}", input)
        native.revealAndClickTag("portal-screencast-confirm", input)
        native.await("screen sharing authorization UI removed") { session.portal.dialogs.prompt.value == null }
        return buildJsonObject {
            put("request_path", handle); put("sources", JsonArray(identities.map { JsonPrimitive(controlId(it)) }))
            put("selection_input", "native-pointer")
        }
    }

    private fun boundary(): JsonObject {
        val first = sources.getValue("first")
        if (offWorkspace) native.onOwner { assertTrue(first.id !in session.wm.activeWindows()) }
        val before = draws.get()
        invalidateRecording()
        native.await("real normal scene recording boundary") { draws.get() > before }
        val count = frames(first)
        return buildJsonObject {
            put("recording", draws.get()); put("capture_count", count)
            put("counter_origin", "real-client-wayland-frame_done"); put("source", first.identity)
            put("off_workspace", offWorkspace)
        }
    }

    private fun resize(): JsonObject {
        val first = sources.getValue("first")
        val before = snapshot(first.source)
        first.process.command("subsurface on")
        first.process.awaitLine { it == "SUBSURFACE -24 24 48 32" }
        native.await("actual native surface union resize") {
            media.capture.inventory.value.sources.any { it.source == first.source && it.size != before.size }
        }
        val after = snapshot(first.source)
        return buildJsonObject {
            put("identity", first.identity); put("width", after.size.width); put("height", after.size.height)
            put("bounds", ints(after.logicalBounds.left, after.logicalBounds.top, after.logicalBounds.right, after.logicalBounds.bottom))
            put("size_generation", after.sizeGeneration)
        }
    }

    fun completed(scenario: String, message: JsonObject) {
        if (scenario == "no-consumer") {
            val after = frames(sources.getValue("first"))
            val baseline = message.getValue("result").jsonObject.getValue("after").jsonObject.getValue("capture_count").jsonPrimitive.long
            assertTrue(after > baseline, "A real consumer must advance the off-workspace client's native frame_done callbacks")
        }
    }

    fun ensureCore() {
        if (coreStopped) {
            control("start")
            coreStopped = false
        } else control("status").also {
            assertTrue(it.getValue("pipewire_pid").jsonPrimitive.long > 0)
            assertTrue(it.getValue("wireplumber_pid").jsonPrimitive.long > 0)
        }
    }

    private fun control(operation: String): JsonObject {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(environment.getValue("KONS_PIPEWIRE_CONTROL_SOCKET")))
            val output = Channels.newOutputStream(channel)
            output.write((buildJsonObject { put("op", operation) }.toString() + "\n").toByteArray())
            output.flush()
            val reply = Json.parseToJsonElement(assertNotNull(Channels.newInputStream(channel).bufferedReader().readLine())).jsonObject
            assertTrue(reply.getValue("ok").jsonPrimitive.boolean, "Runner-owned media operation failed: $reply")
            return reply
        }
    }

    private fun frames(source: Source): Long {
        source.process.command("frames")
        return source.process.awaitLine { it.startsWith("FRAMES ") }.removePrefix("FRAMES ").toLong()
    }

    private fun snapshot(source: CaptureSource): CaptureSourceSnapshot = native.onOwner {
        media.capture.inventory.value.sources.single { it.source == source }
    }

    private fun closeSources() {
        val apps = sources.values.map { it.appId }.toSet()
        for (source in sources.values.toList().asReversed()) source.process.close()
        sources.clear()
        if (apps.isNotEmpty()) native.await("owned source processes leave the real native inventory") { session.windows.none { it.appId in apps } }
    }

    override fun close() {
        closeSources()
        if (coreStopped) { control("start"); coreStopped = false }
    }

    companion object {
        private const val SOURCE_A = "uk.yurin.kons.PortalMediaSourceA"
        private const val SOURCE_B = "uk.yurin.kons.PortalMediaSourceB"
        private fun ints(vararg values: Int) = JsonArray(values.map(::JsonPrimitive))
        private fun controlId(source: CaptureSource): String = when (source) {
            is CaptureSource.Monitor -> "monitor-${source.output.value}"
            is CaptureSource.Window -> "window-${source.window.value}"
        }
    }
}

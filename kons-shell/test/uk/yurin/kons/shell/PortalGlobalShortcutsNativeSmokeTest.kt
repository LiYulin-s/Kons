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
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import uk.yurin.wlroots.WlrootsBackend

/** Official frontend, real physical key routing, two real focused Wayland clients. */
@OptIn(InternalComposeUiApi::class)
class PortalGlobalShortcutsNativeSmokeTest {
    @Test
    fun approvedShortcutOwnsItsReleaseAcrossRepeatsGrabsDeviceRemovalAndSessionClose() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        check(System.getenv("WLR_BACKENDS") in setOf("headless", "wayland")) { "Use the isolated native portal runner" }
        val environment = isolatedEnvironment()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val fixtures = repo.resolve("kons-shell/test/fixtures/portal")
        val artifacts = Files.createTempDirectory(Files.createDirectories(repo.resolve("build/native-smoke/portals/shortcuts")), "run-")
        val executable = compilePortalClient(repo, artifacts)
        val processes = ArrayList<PortalProcess>()
        val services = ArrayList<PortalProcess>()
        val desktopFiles = ArrayList<Path>()
        val ready = CompletableFuture<NativePortalHost>()
        val nativeFailure = AtomicReference<Throwable?>()
        val nativeBackend = AtomicReference<WlrootsBackend?>()
        val draws = AtomicLong()
        var host: NativePortalHost? = null
        var devices: NativePortalDevices? = null
        var extraDevice: NativePortalDevices? = null
        var owner: Thread? = null
        var routing: Path? = null
        var wireClient: PortalProcess? = null
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        try {
            val applications = Files.createDirectories(Path.of(environment.getValue("XDG_DATA_HOME")).resolve("applications"))
            for ((id, name) in listOf(REQUESTER to "Shortcut smoke requester", FOCUS to "Shortcut smoke focused client")) {
                val path = applications.resolve("$id.desktop")
                Files.writeString(path, "[Desktop Entry]\nType=Application\nName=$name\nExec=${executable.toAbsolutePath()} $id\nTerminal=false\n", CREATE_NEW)
                desktopFiles.add(path)
            }
            val routes = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "shortcuts-portals-").also { routing = it }
            Files.copy(fixtures.resolve("kons-shortcuts.portal"), routes.resolve("kons.portal"))
            Files.copy(fixtures.resolve("shortcuts-portals.conf"), routes.resolve("portals.conf"))
            environment["XDG_DESKTOP_PORTAL_DIR"] = routes.toString()
            val wire = PortalProcess(listOf("/usr/bin/python", fixtures.resolve("global-shortcuts-client.py").toString()), environment,
                artifacts.resolve("shortcut-client.log")).also { processes += it; wireClient = it }
            wire.awaitJson("ready")
            wire.send(buildJsonObject {
                put("op", "assert-unowned"); put("id", "initial")
                put("names", JsonArray(listOf(FRONTEND, DOCUMENTS, PERMISSION_STORE, BACKEND).map(::JsonPrimitive)))
            }.toString())
            wire.awaitJson("unowned", "initial")
            owner = thread(name = "kons-shortcuts-native-owner") {
                try {
                    runCompose {
                        val backend = LocalWlroots.current
                        nativeBackend.set(backend)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val session = rememberShellSession()
                        SideEffect { ready.complete(NativePortalHost(backend, graphics, session, draws, nativeFailure)) }
                        Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                            KonsShell(ShellPreview.None, session)
                        }
                    }
                } catch (error: Throwable) {
                    nativeFailure.compareAndSet(null, error)
                    ready.completeExceptionally(error)
                }
            }
            val native = ready.get(30, TimeUnit.SECONDS).also { host = it }
            native.await("backend and static shortcut hydration") {
                session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value
            }
            val input = native.onOwner { NativePortalDevices(backend) }.also { devices = it }
            environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
            val requester = PortalProcess(listOf(executable.toString(), REQUESTER), environment, artifacts.resolve("requester.log")).also(processes::add)
            val parentHandle = requester.awaitLine { it.startsWith("HANDLE ") }.removePrefix("HANDLE ")
            requester.awaitLine { it == "READY $REQUESTER" }
            val focused = PortalProcess(listOf(executable.toString(), FOCUS), environment, artifacts.resolve("focused.log")).also(processes::add)
            focused.awaitLine { it == "READY $FOCUS" }
            native.await("both real mapped windows") { session.windows.any { it.appId == REQUESTER } && session.windows.any { it.appId == FOCUS } }
            val requesterId = native.onOwner { session.windows.single { it.appId == REQUESTER }.id }
            val focusId = native.onOwner { session.windows.single { it.appId == FOCUS }.id }
            native.focus(requesterId)
            fun service(executable: String, name: String, path: String, id: String): PortalProcess {
                wire.send(buildJsonObject { put("op", "watch"); put("id", id); put("name", name); put("path", path) }.toString())
                wire.awaitJson("watching", id)
                val process = PortalProcess(listOf(executable), environment, artifacts.resolve("$id.log")).also(services::add)
                assertEquals(process.pid, wire.awaitJson("owner", id).getValue("pid").jsonPrimitive.long,
                    "Only the explicitly owned official process may acquire $name")
                assertTrue(process.isAlive)
                return process
            }
            val permissionStore = service("/usr/lib/xdg-permission-store", PERMISSION_STORE, "/org/freedesktop/impl/portal/PermissionStore", "permission-store")
            val documents = service("/usr/lib/xdg-document-portal", DOCUMENTS, "/org/freedesktop/portal/documents", "documents")
            val frontend = service("/usr/lib/xdg-desktop-portal", FRONTEND, "/org/freedesktop/portal/desktop", "frontend")
            wire.send(buildJsonObject { put("op", "register"); put("id", "registered"); put("app_id", REQUESTER) }.toString())
            val registration = wire.awaitJson("registered", "registered")

            fun request(id: String, method: String, session: String): String {
                wire.send(buildJsonObject {
                    put("op", "request"); put("id", id); put("method", method); put("session", session)
                    if (method == "BindShortcuts") {
                        put("parent", "wayland:$parentHandle")
                        put("shortcuts", JsonArray(listOf(buildJsonObject {
                            put("id", "record"); put("description", "Start the smoke command"); put("preferred_trigger", "CTRL+F12")
                        })))
                    }
                }.toString())
                return wire.awaitJson("sent", id).getValue("handle").jsonPrimitive.content
            }
            fun response(id: String, code: Int): JsonObject = wire.awaitJson("response", id).also {
                assertEquals(code, it.getValue("response").jsonPrimitive.int)
            }
            fun create(id: String) = request("create_$id", "CreateSession", id).let { response("create_$id", 0).getValue("results").jsonObject.getValue("session_handle").jsonPrimitive.content }
            fun shown(handle: String) = native.await("safe shortcut approval prompt") {
                val prompt = session.portal.dialogs.prompt.value
                prompt is PortalPrompt.GlobalShortcuts && prompt.identity.handle == handle && prompt.identity.appId == REQUESTER &&
                    tagNode("portal-shortcuts-cancel")?.config?.getOrNull(SemanticsProperties.Focused) == true && session.portal.keyboardFocusReady
            }
            fun status(id: String): JsonObject {
                wire.send(buildJsonObject { put("op", "status"); put("id", id) }.toString())
                return wire.awaitJson("status", id)
            }
            fun validateSignal(value: JsonObject, event: String, sequence: Int, session: String): JsonObject = value.also {
                assertEquals(sequence, it.getValue("sequence").jsonPrimitive.int)
                assertEquals(session, it.getValue("session").jsonPrimitive.content)
                assertEquals("record", it.getValue("shortcut").jsonPrimitive.content)
                if (event == "activated") assertTrue(it.getValue("options").jsonObject.getValue("activation_token").jsonPrimitive.content.isNotEmpty())
                else assertTrue(it.getValue("options").jsonObject.isEmpty(), "A release must not fabricate a fresh user-press token")
            }
            fun backendSignal(event: String, sequence: Int, session: String): JsonObject =
                validateSignal(wire.awaitJson("backend-$event"), event, sequence, session).also {
                    assertEquals(registration.getValue("backend_owner"), it.getValue("sender"))
                    assertEquals(registration.getValue("frontend_owner"), it.getValue("destination"))
                    assertEquals("osta{sv}", it.getValue("signature").jsonPrimitive.content)
                }
            fun signal(event: String, sequence: Int, session: String, backendSequence: Int = sequence): JsonObject =
                validateSignal(wire.awaitJson(event), event, sequence, session).also { observed ->
                    val impl = backendSignal(event, backendSequence, session)
                    for (field in listOf("session", "shortcut", "timestamp", "options")) assertEquals(impl.getValue(field), observed.getValue(field))
                }
            fun backendClosed(id: String, session: String, released: JsonObject): JsonObject =
                wire.awaitJson("backend-session-closed", id).also {
                    assertEquals(session, it.getValue("session").jsonPrimitive.content)
                    assertEquals(registration.getValue("backend_owner"), it.getValue("sender"))
                    assertEquals("", it.getValue("signature").jsonPrimitive.content)
                    assertTrue(it.getValue("wire_sequence").jsonPrimitive.int > released.getValue("wire_sequence").jsonPrimitive.int,
                        "The backend must deliver its terminal Deactivated before Session.Closed")
                }
            fun keyCounts(): Pair<Int, Int> {
                focused.command("sync")
                val lines = Files.readAllLines(artifacts.resolve("focused.log.stdout"))
                return lines.count { it == "KEY 88 1" } to lines.count { it == "KEY 88 0" }
            }

            create("cancelled")
            val cancelled = request("cancel_binding", "BindShortcuts", "cancelled")
            shown(cancelled)
            native.capture(artifacts.resolve("shortcut-default-cancel.png"))
            native.onOwner { input.key(28, true); input.key(28, false) }
            response("cancel_binding", 1)
            assertTrue(status("no_unapproved_activations").getValue("activations").jsonArray.isEmpty())

            val activeSession = create("active")
            val approval = request("approve_binding", "BindShortcuts", "active")
            shown(approval)
            native.await("real keymap proposal resolved without conflicts") { tagNode("portal-shortcuts-confirm")?.config?.getOrNull(SemanticsProperties.Disabled) == null }
            native.capture(artifacts.resolve("shortcut-approved-chord.png"))
            native.clickTag("portal-shortcuts-confirm", input)
            val bound = response("approve_binding", 0).getValue("results").jsonObject.getValue("shortcuts").jsonArray
            assertEquals("record", bound.single().jsonArray.first().jsonPrimitive.content)
            native.await("approval UI removed") { !session.portal.ownsFocus }
            native.focus(focusId)

            // A grab still wins a NEW approved chord; its full physical pair reaches the client.
            native.onOwner {
                input.startGrab("keyboard")
                input.key(29, true); input.key(88, true); input.key(88, false); input.key(29, false)
                input.endGrab()
            }
            assertEquals(1 to 1, keyCounts())
            assertTrue(status("grab_priority").getValue("activations").jsonArray.isEmpty())

            // Once consumed, the original owner wins repeats and releases even after a grab begins.
            native.onOwner {
                input.key(29, true); input.key(88, true); input.key(88, true)
                input.startGrab("keyboard")
                input.key(88, true); input.key(29, false); input.key(88, false)
                input.endGrab()
            }
            val first = signal("activated", 1, activeSession)
            val firstRelease = signal("deactivated", 2, activeSession)
            assertTrue(firstRelease.getValue("timestamp").jsonPrimitive.long >= first.getValue("timestamp").jsonPrimitive.long)
            assertEquals(1 to 1, keyCounts(), "Consumed shortcut repeats/releases must not escape to the focused client")
            requester.command("activate ${first.getValue("options").jsonObject.getValue("activation_token").jsonPrimitive.content}")
            native.await("real shortcut token activates requester through placed-frame focus") { session.windows.any { it.id == requesterId && it.isFocused } }
            native.focus(focusId)

            create("conflicting")
            val conflict = request("conflict_binding", "BindShortcuts", "conflicting")
            shown(conflict)
            native.await("other session reservation blocks approval") {
                tagNode("portal-shortcuts-conflict") != null && tagNode("portal-shortcuts-confirm")?.config?.getOrNull(SemanticsProperties.Disabled) != null
            }
            native.capture(artifacts.resolve("shortcut-conflict.png"))
            native.onOwner { input.key(1, true); input.key(1, false) }
            response("conflict_binding", 1)
            native.await("conflict UI removed") { !session.portal.ownsFocus }
            native.focus(focusId)

            val extra = native.onOwner { NativePortalDevices(backend) }.also { extraDevice = it }
            native.onOwner { extra.key(29, true); extra.key(88, true); extra.key(29, false) }
            signal("activated", 3, activeSession)
            native.onOwner { extra.close() }
            extraDevice = null
            signal("deactivated", 4, activeSession)
            assertEquals(1 to 1, keyCounts(), "Device removal ends the lease without leaking an orphan release")

            native.onOwner { input.key(29, true); input.key(88, true) }
            val closingPress = signal("activated", 5, activeSession)
            wire.send(buildJsonObject { put("op", "close-session"); put("id", "close_active"); put("session", "active") }.toString())
            wire.awaitJson("closed", "close_active")
            // The official frontend unregisters a client-closed session before calling impl.Close,
            // so its terminal release is observed independently on the real backend wire.
            val closedRelease = backendSignal("deactivated", 6, activeSession)
            assertTrue(closedRelease.getValue("timestamp").jsonPrimitive.long >= closingPress.getValue("timestamp").jsonPrimitive.long)
            backendClosed("active", activeSession, closedRelease)
            native.onOwner { input.key(29, false); input.key(88, false) }
            assertEquals(1 to 1, keyCounts(), "The physical tail still belongs to the ended original lease")
            native.onOwner { input.key(29, true); input.key(88, true); input.key(88, false); input.key(29, false) }
            assertEquals(2 to 2, keyCounts(), "A closed session releases its reservation for the next full key pair")
            val clientClosed = status("client_closed")
            assertEquals(5, clientClosed.getValue("activations").jsonArray.size)
            assertEquals(6, clientClosed.getValue("backend_activations").jsonArray.size)
            assertTrue(clientClosed.getValue("frontend_events").jsonArray.none {
                it.jsonObject.getValue("event").jsonPrimitive.content == "session_closed"
            }, "Client-initiated Close must not fabricate a frontend Closed notification")

            // Backend capability teardown, unlike client Close, can and must publish the full
            // final pair through the still-live official frontend before its Closed notification.
            val shutdownSession = create("backend_shutdown")
            val shutdownBinding = request("approve_shutdown", "BindShortcuts", "backend_shutdown")
            shown(shutdownBinding)
            native.await("replacement reservation is available after client close") {
                tagNode("portal-shortcuts-confirm")?.config?.getOrNull(SemanticsProperties.Disabled) == null
            }
            native.clickTag("portal-shortcuts-confirm", input)
            response("approve_shutdown", 0)
            native.await("replacement approval UI removed") { !session.portal.ownsFocus }
            native.focus(focusId)
            native.onOwner { input.key(29, true); input.key(88, true) }
            val finalPress = signal("activated", 6, shutdownSession, backendSequence = 7)
            native.onOwner { session.portal.globalShortcuts.close() }
            val finalRelease = signal("deactivated", 7, shutdownSession, backendSequence = 8)
            assertTrue(finalRelease.getValue("timestamp").jsonPrimitive.long >= finalPress.getValue("timestamp").jsonPrimitive.long)
            val frontendClosed = wire.awaitJson("session_closed", "backend_shutdown")
            assertEquals(shutdownSession, frontendClosed.getValue("session").jsonPrimitive.content)
            assertTrue(frontendClosed.getValue("wire_sequence").jsonPrimitive.int > finalRelease.getValue("wire_sequence").jsonPrimitive.int)
            val teardownRelease = status("backend_shutdown").getValue("backend_activations").jsonArray.last().jsonObject
            backendClosed("backend_shutdown", shutdownSession, teardownRelease)
            for (id in listOf("cancelled", "conflicting")) {
                val closedFrontend = wire.awaitJson("session_closed", id)
                val closedBackend = wire.awaitJson("backend-session-closed", id)
                assertEquals(closedFrontend.getValue("session"), closedBackend.getValue("session"))
            }
            native.onOwner { input.key(29, false); input.key(88, false) }
            assertEquals(2 to 2, keyCounts(), "Backend closure must retain ownership of the consumed physical tail")
            native.onOwner { input.key(29, true); input.key(88, true); input.key(88, false); input.key(29, false) }
            assertEquals(3 to 3, keyCounts(), "Backend closure must release the reservation for the next full pair")
            val audit = status("complete")
            assertEquals(7, audit.getValue("activations").jsonArray.size)
            assertEquals(8, audit.getValue("backend_activations").jsonArray.size)
            for (field in listOf("activations", "backend_activations")) {
                val times = audit.getValue(field).jsonArray.map { it.jsonObject.getValue("timestamp").jsonPrimitive.long }
                assertTrue(times.zipWithNext().all { (pressed, released) -> released >= pressed }, "Shortcut timestamps must remain monotonic")
            }
            val backendClosures = audit.getValue("backend_events").jsonArray.map { it.jsonObject }
                .filter { it.getValue("event").jsonPrimitive.content == "backend-session-closed" }
            assertEquals(4, backendClosures.size, "Each real backend session must emit Closed exactly once")
            assertEquals(setOf("cancelled", "conflicting", "active", "backend_shutdown"),
                backendClosures.map { it.getValue("id").jsonPrimitive.content }.toSet())
            val frontendClosures = audit.getValue("frontend_events").jsonArray.map { it.jsonObject }
                .filter { it.getValue("event").jsonPrimitive.content == "session_closed" }
            assertEquals(3, frontendClosures.size)
            assertEquals(setOf("cancelled", "conflicting", "backend_shutdown"),
                frontendClosures.map { it.getValue("id").jsonPrimitive.content }.toSet())
            assertTrue(audit.getValue("responses").jsonObject.values.all { it.jsonPrimitive.int == 1 })
            assertTrue(listOf(frontend, documents, permissionStore).all { it.isAlive })
            native.capture(artifacts.resolve("shortcut-finished.png"))
            Files.writeString(artifacts.resolve("shortcut-results.json"), buildJsonObject {
                put("status", "passed"); put("frontend_pid", frontend.pid); put("registry_is_sandbox_proof", false)
                put("documents_pid", documents.pid); put("permission_store_pid", permissionStore.pid)
                put("audit", audit); put("focused_client_key_presses", 3); put("focused_client_key_releases", 3)
            }.toString())
        } catch (error: Throwable) {
            failure = error
            clean { Files.writeString(artifacts.resolve("shortcut-failure.txt"), error.stackTraceToString()) }
            host?.let { native -> clean { native.capture(artifacts.resolve("shortcut-failure.png")) } }
        } finally {
            services.asReversed().forEach { process -> clean { process.close() } }
            wireClient?.takeIf { it.isAlive }?.let { wire ->
                clean {
                    wire.send(buildJsonObject {
                        put("op", "assert-unowned"); put("id", "owned_services_stopped")
                        put("names", JsonArray(listOf(FRONTEND, DOCUMENTS, PERMISSION_STORE).map(::JsonPrimitive)))
                    }.toString())
                    wire.awaitJson("unowned", "owned_services_stopped")
                }
            }
            processes.asReversed().forEach { process -> clean { process.close() } }
            host?.let { native ->
                clean { native.onOwner { extraDevice?.close(); devices?.close() } }
            }
            clean { (host?.backend ?: nativeBackend.get())?.requestStop() }
            clean { owner?.join(45_000); assertFalse(owner?.isAlive == true, "The compositor must finish owned shutdown") }
            nativeFailure.get()?.let { error -> clean { throw AssertionError("Native shortcut compositor failed", error) } }
            desktopFiles.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
            routing?.let { path -> clean { check(path.toFile().deleteRecursively()) } }
        }
        failure?.let { throw it }
    }

    private fun isolatedEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("DBUS_SESSION_BUS_ADDRESS")?.startsWith("unix:") == true) { "A private session bus is required" }
        val home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
        for (name in listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME", "XDG_RUNTIME_DIR")) {
            val value = Path.of(checkNotNull(get(name)) { "Missing isolated $name" }).toAbsolutePath().normalize()
            check(Files.isDirectory(value) && !value.startsWith(home)) { "$name must be isolated outside the user's home" }
        }
        check(Files.getPosixFilePermissions(Path.of(getValue("XDG_RUNTIME_DIR"))) == PosixFilePermissions.fromString("rwx------"))
        for (executable in listOf("/usr/bin/python", "/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-document-portal", "/usr/lib/xdg-permission-store")) {
            check(Files.isExecutable(Path.of(executable))) { "Missing native prerequisite $executable" }
        }
        put("XDG_CURRENT_DESKTOP", "Kons")
        put("XDG_DATA_DIRS", getValue("XDG_DATA_HOME"))
        put("GSETTINGS_SCHEMA_DIR", "/usr/share/glib-2.0/schemas")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
    }

    private companion object {
        const val REQUESTER = "uk.yurin.kons.PortalShortcutSmokeRequester"
        const val FOCUS = "uk.yurin.kons.PortalShortcutSmokeFocus"
        const val FRONTEND = "org.freedesktop.portal.Desktop"
        const val BACKEND = "org.freedesktop.impl.portal.desktop.kons"
        const val DOCUMENTS = "org.freedesktop.portal.Documents"
        const val PERMISSION_STORE = "org.freedesktop.impl.portal.PermissionStore"
    }
}

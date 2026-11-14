package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.notification.NotificationEvent
import uk.yurin.kons.notification.NotificationItem
import uk.yurin.kons.notification.NotificationOrigin
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.WlrootsBackend

/** Official frontend + legacy bus service + native pixels/input, not sandbox authorization. */
@OptIn(InternalComposeUiApi::class)
class PortalNotificationNativeSmokeTest {
    @Test
    fun notificationRevisionsFdIconsAndExitedApplicationActivationUseTheRealShell() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        val environment = notificationEnvironment()
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val fixtures = repo.resolve("kons-shell/test/fixtures/portal")
        val root = Files.createDirectories(repo.resolve("build/native-smoke/portals/notifications"))
        val artifacts = Files.createTempDirectory(root, "run-")
        Files.writeString(root.resolve("latest.txt"), "$artifacts\n")
        val processes = ArrayList<PortalProcess>()
        val owned = ArrayList<Path>()
        val ready = CompletableFuture<NativePortalHost>()
        val ownerFailure = AtomicReference<Throwable?>()
        val backend = AtomicReference<WlrootsBackend?>()
        val draws = AtomicLong()
        val events = ArrayList<NotificationEvent>()
        val activations = ArrayList<WindowId>()
        val evidence = ArrayList<JsonObject>()
        val applicationLog = artifacts.resolve("application.jsonl")
        val applicationWindowLog = artifacts.resolve("application-wayland.log")
        var host: NativePortalHost? = null
        var devices: NativePortalDevices? = null
        var owner: Thread? = null
        var notificationObserver: AutoCloseable? = null
        var activationObserver: AutoCloseable? = null
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        try {
            val executable = compilePortalClient(repo, artifacts)
            val applications = Files.createDirectories(Path.of(environment.getValue("XDG_DATA_HOME")).resolve("applications"))
            val applicationCommand = listOf("/usr/bin/python", fixtures.resolve("notification-application.py").toString(),
                "--app-id", AppA, "--log", applicationLog.toString(), "--native-client", executable.toString(),
                "--window-log", applicationWindowLog.toString())
            for ((id, name) in listOf(AppA to "Kons Notification Application A", AppB to "Kons Notification Application B")) {
                val path = applications.resolve("$id.desktop")
                val command = if (id == AppA) applicationCommand else listOf("/usr/bin/python", fixtures.resolve("notification-client.py").toString())
                Files.writeString(path, "[Desktop Entry]\nType=Application\nName=$name\nExec=${command.joinToString(" ", transform = ::desktopArgument)}\n" +
                    "Terminal=false\nDBusActivatable=${id == AppA}\n", CREATE_NEW)
                owned.add(path)
            }
            val routing = Files.createTempDirectory(Path.of(environment.getValue("XDG_CONFIG_HOME")), "notification-portals-")
            owned.add(routing)
            for ((source, destination) in listOf("kons-notification.portal" to "kons.portal", "notification-portals.conf" to "portals.conf")) {
                val path = routing.resolve(destination)
                Files.copy(fixtures.resolve(source), path)
                owned.add(path)
            }
            environment["XDG_DESKTOP_PORTAL_DIR"] = routing.toString()
            fun client(label: String): PortalProcess = PortalProcess(
                listOf("/usr/bin/python", fixtures.resolve("notification-client.py").toString()), environment,
                artifacts.resolve("$label.log")).also { processes += it; it.awaitJson("ready") }
            val a = client("sender-a")
            a.send(buildJsonObject {
                put("op", "assert-unowned"); put("id", "initial")
                put("names", JsonArray(listOf(Frontend, Backend, Legacy, Documents, PermissionStore, AppA).map(::JsonPrimitive)))
            }.toString())
            a.awaitJson("unowned", "initial")
            owner = thread(name = "kons-portal-notification-owner") {
                try {
                    runCompose {
                        val nativeBackend = LocalWlroots.current
                        backend.set(nativeBackend)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val session = rememberShellSession()
                        SideEffect { ready.complete(NativePortalHost(nativeBackend, graphics, session, draws, ownerFailure)) }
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
            native.await("native notification backend and fixture metadata") {
                session.portal.backend.state.value == PortalBackendState.Running &&
                    session.portal.platform.canPresentPortalModal.value &&
                    listOf(AppA, AppB).all { "$it.desktop" in session.applications.snapshot.byId }
            }
            val input = native.onOwner { NativePortalDevices(this.backend) }.also { devices = it }
            notificationObserver = native.onOwner { session.notificationHost.subscribe { events += it } }
            activationObserver = native.onOwner { session.portal.platform.subscribeActivationRequests { activations += it } }
            environment["WAYLAND_DISPLAY"] = assertNotNull(native.backend.socketName)
            fun service(name: String, path: String, binary: String, label: String): PortalProcess {
                a.send(buildJsonObject { put("op", "watch"); put("id", label); put("name", name); put("path", path) }.toString())
                a.awaitJson("watching", label)
                val process = PortalProcess(listOf(binary), environment, artifacts.resolve("$label.log")).also(processes::add)
                val acquired = a.awaitJson("owner", label)
                assertEquals(process.pid, acquired.getValue("pid").jsonPrimitive.long, "Only the owned official process may acquire $name")
                evidence += acquired
                return process
            }
            a.send(buildJsonObject {
                put("op", "watch"); put("id", "shell-legacy"); put("name", Legacy); put("path", "/org/freedesktop/Notifications")
            }.toString())
            a.awaitJson("watching", "shell-legacy")
            val legacyOwner = a.awaitJson("owner", "shell-legacy")
            assertEquals(ProcessHandle.current().pid(), legacyOwner.getValue("pid").jsonPrimitive.long,
                "The legacy service must be the same real shell, not a fixture replacement")
            evidence += legacyOwner
            val permissionStore = service(PermissionStore, "/org/freedesktop/impl/portal/PermissionStore", "/usr/lib/xdg-permission-store", "permission-store")
            val documents = service(Documents, "/org/freedesktop/portal/documents", "/usr/lib/xdg-document-portal", "documents")
            val frontend = service(Frontend, PortalRoot, "/usr/lib/xdg-desktop-portal", "frontend")
            val b = client("sender-b")
            fun register(wire: PortalProcess, appId: String, id: String): JsonObject {
                wire.send(buildJsonObject { put("op", "register"); put("id", id); put("app_id", appId) }.toString())
                val result = wire.awaitJson("registered", id)
                assertEquals(2, result.getValue("properties").jsonObject.getValue("version").jsonPrimitive.int)
                assertTrue(result.getValue("properties").jsonObject.getValue("SupportedOptions").jsonObject.isEmpty())
                evidence += result
                return result
            }
            val registrationA = register(a, AppA, "a")
            val registrationB = register(b, AppB, "b")
            val nativeClient = PortalProcess(listOf(executable.toString(), Background), environment, artifacts.resolve("background.log"))
                .also(processes::add)
            nativeClient.awaitLine { it == "READY $Background" }
            val probe = PortalProcess(listOf(executable.toString(), Probe), environment, artifacts.resolve("token-probe.log"))
                .also(processes::add)
            probe.awaitLine { it == "READY $Probe" }
            native.await("real background and activation probe windows") {
                session.windows.any { it.appId == Background && it.isMapped } && session.windows.any { it.appId == Probe && it.isMapped }
            }
            val backgroundId = native.onOwner { session.windows.single { it.appId == Background }.id }
            val probeId = native.onOwner { session.windows.single { it.appId == Probe }.id }
            nativeClient.command("animate on")
            native.focus(backgroundId)

            // The bus was created with this private servicedir; never write installed/host services.
            val serviceDirectory = Path.of(environment.getValue("XDG_DATA_HOME")).resolve("dbus-1/services")
            val applicationService = serviceDirectory.resolve("$AppA.service")
            val serviceCommand = listOf("/usr/bin/env", "-u", "DISPLAY", "-u", "XDG_ACTIVATION_TOKEN", "-u", "DESKTOP_STARTUP_ID",
                "WAYLAND_DISPLAY=${environment.getValue("WAYLAND_DISPLAY")}", "XDG_RUNTIME_DIR=${environment.getValue("XDG_RUNTIME_DIR")}",
                "DBUS_SESSION_BUS_ADDRESS=${environment.getValue("DBUS_SESSION_BUS_ADDRESS")}") + applicationCommand
            Files.writeString(applicationService, "[D-BUS Service]\nName=$AppA\nExec=${serviceCommand.joinToString(" ", transform = ::serviceArgument)}\n", CREATE_NEW)
            owned.add(applicationService)
            a.send(buildJsonObject { put("op", "reload-services"); put("id", "application-service") }.toString())
            a.awaitJson("services-reloaded", "application-service")

            fun item(appId: String, id: String): NotificationItem = native.onOwner {
                session.notificationHost.notifications.single { it.origin == NotificationOrigin.Portal(appId, id) }
            }
            fun add(wire: PortalProcess, appId: String, id: String, revision: Int, action: String? = "card", icon: Boolean = false,
                    defaultTarget: JsonObject = typed("(su)", JsonArray(listOf(JsonPrimitive("revision-$revision"), JsonPrimitive(revision))))) : NotificationItem {
                wire.send(buildJsonObject {
                    put("op", "add"); put("id", "${id}_$revision"); put("notification_id", id)
                    put("title", "$appId notification revision $revision"); put("icon", icon)
                    if (action != null) { put("default_action", action); put("default_target", defaultTarget) }
                    if (id == "shared") put("buttons", JsonArray(listOf(buildJsonObject {
                        put("label", "Inspect revision $revision"); put("action", "reply")
                        put("target", typed("(siu)", JsonArray(listOf(JsonPrimitive("revision-$revision"), JsonPrimitive(-7), JsonPrimitive(revision)))))
                        put("purpose", "x-kons-native-unknown-purpose")
                    })))
                }.toString())
                val added = wire.awaitJson("added", "${id}_$revision")
                evidence += added
                if (icon) {
                    val fd = added.getValue("icon").jsonObject
                    assertTrue(fd.getValue("original_closed_before_call").jsonPrimitive.boolean)
                    assertTrue(fd.getValue("sender_open_descriptors").jsonArray.isEmpty(), "The sender must close every icon descriptor before pixel capture")
                }
                native.await("frontend notification $appId/$id revision $revision") {
                    session.notificationHost.notifications.any {
                        it.origin == NotificationOrigin.Portal(appId, id) && it.summary == "$appId notification revision $revision" && (!icon || it.iconImage != null)
                    }
                }
                return item(appId, id)
            }
            fun frame() = native.awaitRecording()
            fun controlBounds(notification: NotificationItem, button: Boolean = false): Rect {
                var last: Rect? = null
                var stable = 0
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while (System.nanoTime() < deadline) {
                    val bounds = native.onOwner {
                        val card = semanticsNode(unmerged = true) {
                            it.config.getOrNull(SemanticsProperties.TestTag) == "notification-card-${notification.id}" &&
                                it.boundsInWindow.width > 1f && it.boundsInWindow.height > 1f
                        } ?: return@onOwner null
                        val text = if (button) notification.buttonActions.single().label else notification.summary
                        var smallest: Rect? = null
                        for (node in descendants(card)) {
                            if (node.config.getOrNull(SemanticsProperties.Text)?.none { it.text == text } != false) continue
                            val rect = node.boundsInWindow
                            val old = smallest
                            if (rect.width > 1f && rect.height > 1f &&
                                (old == null || rect.width * rect.height < old.width * old.height)
                            ) smallest = rect
                        }
                        smallest
                    }
                    stable = if (bounds != null && bounds == last) stable + 1 else 0
                    if (stable >= 3) return assertNotNull(bounds)
                    last = bounds
                    frame()
                }
                val content = native.onOwner {
                    tagNode("notification-card-${notification.id}", unmerged = true)?.let { card ->
                        descendants(card).map { node -> "${node.config.getOrNull(SemanticsProperties.Text)} @ ${node.boundsInWindow}" }.toList()
                    }
                }
                error("Notification control failed to settle: ${notification.origin}, button=$button, last=$last, nodes=$content")
            }
            fun click(notification: NotificationItem, button: Boolean = false) {
                val point = controlBounds(notification, button).center
                native.onOwner { input.move(point); input.button(true) }
                native.onOwner { input.button(false) }
            }
            fun noActions() = native.onOwner {
                assertTrue(events.none { it is NotificationEvent.ActionInvoked }, "A press on a withdrawn revision must not activate its replacement or another app")
            }
            val usedTokens = HashSet<String>()
            fun consumeToken(token: String) {
                assertTrue(token.isNotBlank())
                assertTrue(usedTokens.add(token), "Every actual notification interaction must produce a fresh native token")
                native.focus(backgroundId)
                val previous = native.onOwner { activations.size }
                probe.command("activate $token")
                native.await("native notification token activates the real Wayland probe") {
                    activations.size == previous + 1 && activations.last() == probeId && session.windows.any { it.id == probeId && it.isFocused }
                }
                native.focus(backgroundId)
                probe.command("activate $token")
                native.onOwner { assertEquals(previous + 1, activations.size, "Notification tokens are real single-use xdg-activation tokens") }
            }
            val publicActions = LinkedHashMap<JsonObject, String>()
            fun action(wire: PortalProcess, registration: JsonObject, id: String, expected: String, target: JsonObject): JsonObject {
                val event = Json.parseToJsonElement(wire.awaitLine { line ->
                    val value = Json.parseToJsonElement(line).jsonObject
                    check(value["event"]?.jsonPrimitive?.content != "error") { "Fixture D-Bus failure: $line" }
                    value["event"]?.jsonPrimitive?.content == "portal-action" &&
                        value["id"]?.jsonPrimitive?.content == id && value["action"]?.jsonPrimitive?.content == expected
                }).jsonObject
                val appId = registration.getValue("app_id").jsonPrimitive.content
                native.onOwner {
                    assertEquals(NotificationOrigin.Portal(appId, id),
                        events.last { it is NotificationEvent.ActionInvoked }.item.origin,
                        "The actual native interaction must retain its originating app and notification")
                }
                assertEquals(registration.getValue("frontend_owner"), event.getValue("sender"))
                assertEquals("org.freedesktop.portal.Notification", event.getValue("interface").jsonPrimitive.content)
                assertEquals("(ssav)", event.getValue("signature").jsonPrimitive.content)
                assertEquals(expected, event.getValue("action").jsonPrimitive.content)
                val parameters = event.getValue("parameters").jsonArray
                assertEquals(2, parameters.size)
                assertEquals(target, parameters[0].jsonObject, "The public frontend must preserve the actual Variant target")
                assertEquals("a{sv}", parameters[1].jsonObject.getValue("signature").jsonPrimitive.content)
                publicActions[event] = appId
                consumeToken(parameters[1].jsonObject.getValue("value").jsonObject.getValue("activation-token").jsonPrimitive.content)
                evidence += event
                return event
            }

            val old = add(a, AppA, "shared", 1, icon = true)
            val other = add(b, AppB, "shared", 1, action = "other-card", defaultTarget = typed("u", JsonPrimitive(302)))
            assertNotEquals(old.id, other.id, "Same-string notification IDs belong to separate frontend app identities")
            a.send(buildJsonObject { put("op", "legacy-notify"); put("id", "legacy"); put("title", "Independent legacy notification"); put("replaces_id", old.id.toLong()) }.toString())
            val legacyId = a.awaitJson("legacy-added", "legacy").getValue("notification_id").jsonPrimitive.long.toUInt()
            assertNotEquals(old.id, legacyId, "Legacy replaces_id must not replace a portal-origin card")
            native.await("portal and legacy cards coexist in the native scene") {
                val popups = session.notificationHost.activePopups
                listOf(old.id, other.id, legacyId).all { id -> popups.any { it.id == id } && tagNode("notification-card-$id") != null }
            }
            a.send(buildJsonObject { put("op", "legacy-close"); put("id", "forbidden-close"); put("notification_id", old.id.toLong()) }.toString())
            a.awaitJson("legacy-close-sent", "forbidden-close")
            assertEquals(old.generation, item(AppA, "shared").generation)
            controlBounds(old)
            native.capture(artifacts.resolve("portal-and-legacy-cards.png"))
            evidence += assertIconPixels(native, old, artifacts.resolve("portal-and-legacy-cards.png"))

            // Hold a genuine pointer press while the frontend replaces the pressed default card.
            var point = controlBounds(old).center
            native.onOwner { input.move(point); input.button(true) }
            val second = add(a, AppA, "shared", 2, icon = true)
            assertEquals(old.id, second.id)
            assertNotEquals(old.generation, second.generation)
            controlBounds(second)
            native.onOwner { input.button(false) }
            frame()
            noActions()
            assertEquals(other.generation, item(AppB, "shared").generation)
            // Repeat the race on an actual action button, whose UI token must not survive revision replacement.
            point = controlBounds(second, button = true).center
            native.onOwner { input.move(point); input.button(true) }
            val current = add(a, AppA, "shared", 3, icon = true)
            assertEquals(second.id, current.id)
            assertNotEquals(second.buttonActions.single().key, current.buttonActions.single().key)
            controlBounds(current, button = true)
            native.onOwner { input.button(false) }
            frame()
            noActions()
            assertEquals(other.generation, item(AppB, "shared").generation)
            evidence += buildJsonObject {
                put("event", "stale-native-gestures-cancelled")
                put("default_press_generation", old.generation); put("button_press_generation", second.generation)
                put("live_generation", current.generation); put("other_app_generation", other.generation)
            }
            native.capture(artifacts.resolve("replacement-fd-icon.png"))
            evidence += assertIconPixels(native, current, artifacts.resolve("replacement-fd-icon.png"))
            click(current, button = true)
            action(a, registrationA, "shared", "reply", typed("(siu)", JsonArray(listOf(JsonPrimitive("revision-3"), JsonPrimitive(-7), JsonPrimitive(3)))))
            native.await("clicked app A revision is removed without touching app B") {
                session.notificationHost.notifications.none { it.origin == NotificationOrigin.Portal(AppA, "shared") } &&
                    session.notificationHost.notifications.any { it.generation == other.generation }
            }
            a.send(buildJsonObject { put("op", "remove"); put("id", "a-cannot-remove-b"); put("notification_id", "shared") }.toString())
            a.awaitJson("removed", "a-cannot-remove-b")
            assertEquals(other.generation, item(AppB, "shared").generation)
            click(other)
            action(b, registrationB, "shared", "other-card", typed("u", JsonPrimitive(302)))

            val defaultTarget = typed("(su)", JsonArray(listOf(JsonPrimitive("typed-default-card"), JsonPrimitive(77))))
            val default = add(a, AppA, "default", 1, defaultTarget = defaultTarget)
            click(default)
            action(a, registrationA, "default", "card", defaultTarget)
            val legacy = native.onOwner { session.notificationHost.notifications.single { it.id == legacyId && it.origin == NotificationOrigin.Desktop } }
            click(legacy, button = true)
            assertEquals("inspect", a.awaitJson("legacy-action", legacyId.toString()).getValue("action").jsonPrimitive.content)
            assertEquals(2, a.awaitJson("legacy-closed", legacyId.toString()).getValue("reason").jsonPrimitive.int)
            native.await("all exercised portal and legacy cards removed") { session.notificationHost.notifications.isEmpty() && session.notificationHost.activePopups.isEmpty() }
            val withdrawn = add(a, AppA, "withdrawn", 1)
            controlBounds(withdrawn)
            a.send(buildJsonObject { put("op", "remove"); put("id", "withdraw-existing"); put("notification_id", "withdrawn") }.toString())
            evidence += a.awaitJson("removed", "withdraw-existing")
            native.await("explicit frontend RemoveNotification withdraws its real card") {
                session.notificationHost.notifications.none { it.generation == withdrawn.generation } &&
                    session.notificationHost.activePopups.none { it.generation == withdrawn.generation } &&
                    tagNode("notification-card-${withdrawn.id}") == null
            }
            fun snapshot(wire: PortalProcess, id: String): JsonObject {
                wire.send(buildJsonObject { put("op", "snapshot"); put("id", id) }.toString())
                return wire.awaitJson("snapshot", id).also { evidence += it }
            }
            val beforeExitA = snapshot(a, "before-exit-a")
            val beforeExitB = snapshot(b, "before-exit-b")
            // Frontend 1.22.1 broadcasts public actions; do not mistake those deliveries
            // for a backend origin mix-up or claim public per-application isolation.
            var crossApplicationDelivery = false
            for (snapshot in listOf(beforeExitA, beforeExitB)) {
                val appId = if (snapshot === beforeExitA) AppA else AppB
                val delivered = snapshot.getValue("portal_actions").jsonArray.map { it.jsonObject }
                assertEquals(delivered.distinct(), delivered, "Each public action must be delivered at most once")
                assertTrue(delivered.all(publicActions::containsKey), "No stale or uninvoked action may reach either client")
                crossApplicationDelivery = crossApplicationDelivery || delivered.any { publicActions.getValue(it) != appId }
                assertEquals(1, snapshot.getValue("legacy_actions").jsonArray.size, "Portal actions must not escape through the legacy signal subscription")
                assertEquals(1, snapshot.getValue("legacy_closed").jsonArray.size, "Portal replacement/removal must not create legacy closes")
            }

            val exitTarget = typed("(su)", JsonArray(listOf(JsonPrimitive("after-original-sender-exit"), JsonPrimitive(509))))
            val deferred = add(a, AppA, "deferred", 1, action = "app.open", defaultTarget = exitTarget)
            val implicit = add(a, AppA, "implicit", 1, action = null)
            native.capture(artifacts.resolve("notifications-before-sender-exit.png"))
            fun queryOwner(name: String, id: String): JsonObject {
                b.send(buildJsonObject { put("op", "owner"); put("id", id); put("name", name) }.toString())
                return b.awaitJson("owner-query", id).also { evidence += it }
            }
            assertEquals(JsonNull, queryOwner(AppA, "application-not-running").getValue("owner"))
            a.send(buildJsonObject { put("op", "quit"); put("id", "original-sender-exit") }.toString())
            a.awaitJson("quitting", "original-sender-exit")
            a.close()
            processes.remove(a)
            assertFalse(a.isAlive)
            assertEquals(JsonNull, queryOwner(registrationA.getValue("owner").jsonPrimitive.content, "original-sender-gone").getValue("owner"))
            native.onOwner {
                assertTrue(session.notificationHost.notifications.any { it.generation == deferred.generation })
                assertTrue(session.notificationHost.notifications.any { it.generation == implicit.generation })
            }
            assertEquals(JsonNull, queryOwner(AppA, "still-no-application").getValue("owner"), "Notification delivery must not eagerly activate the application")
            native.capture(artifacts.resolve("notifications-after-sender-exit.png"))
            native.focus(backgroundId)
            val activationCount = native.onOwner { activations.size }
            click(deferred)
            val started = awaitApplicationEvent(applicationLog, "application-started")
            assertNotEquals(a.pid, started.getValue("pid").jsonPrimitive.long, "The dead sender is not the activated application process")
            assertEquals("session", started.getValue("dbus_starter_bus_type").jsonPrimitive.content)
            assertEquals(environment.getValue("WAYLAND_DISPLAY"), started.getValue("wayland_display").jsonPrimitive.content)
            assertTrue(started.getValue("display") == JsonNull || started.getValue("display").jsonPrimitive.content.isEmpty())
            val applicationOwner = queryOwner(AppA, "application-activated")
            assertEquals(started.getValue("pid").jsonPrimitive.long, applicationOwner.getValue("pid").jsonPrimitive.long)
            assertEquals(started.getValue("owner"), applicationOwner.getValue("owner"))
            val activated = awaitApplicationEvent(applicationLog, "activate-action")
            assertEquals("open", activated.getValue("action").jsonPrimitive.content, "app.open must call standard Application.ActivateAction without the app. prefix")
            assertEquals("(sava{sv})", activated.getValue("signature").jsonPrimitive.content)
            assertEquals(listOf(exitTarget), activated.getValue("parameters").jsonArray.map { it.jsonObject })
            val backendOwner = queryOwner(Backend, "notification-backend")
            assertEquals(backendOwner.getValue("owner"), activated.getValue("sender"))
            assertEquals("org.freedesktop.Application", activated.getValue("interface").jsonPrimitive.content)
            assertEquals("/" + AppA.replace('.', '/'), activated.getValue("path").jsonPrimitive.content)
            val appToken = activationToken(activated)
            assertTrue(usedTokens.add(appToken))
            awaitLogLine(applicationWindowLog, "ACTIVATED_ENV $appToken")
            native.await("D-Bus-activated application's native window consumes its token") {
                val target = session.windows.singleOrNull { it.appId == AppA && it.isMapped }
                target != null && target.isFocused && activations.size == activationCount + 1 && activations.last() == target.id
            }
            val applicationWindow = native.onOwner { session.windows.single { it.appId == AppA }.id }
            native.focus(backgroundId)
            click(implicit)
            val activate = awaitApplicationEvent(applicationLog, "activate")
            assertEquals("(a{sv})", activate.getValue("signature").jsonPrimitive.content)
            assertEquals(backendOwner.getValue("owner"), activate.getValue("sender"))
            val implicitToken = activationToken(activate)
            assertTrue(usedTokens.add(implicitToken))
            awaitLogLine(applicationWindowLog, "DONE activate $implicitToken")
            native.await("a card without a wire default action invokes Application.Activate") {
                activations.size == activationCount + 2 && activations.last() == applicationWindow && session.windows.any { it.id == applicationWindow && it.isFocused }
            }
            evidence += started
            evidence += activated
            evidence += activate
            native.await("activated notifications are removed") { session.notificationHost.notifications.isEmpty() && session.notificationHost.activePopups.isEmpty() }
            val finalB = snapshot(b, "final-b")
            assertEquals(beforeExitB.getValue("portal_actions"), finalB.getValue("portal_actions"),
                "Application.Activate/ActivateAction must not emit public Notification.ActionInvoked signals")
            native.onOwner { assertEquals(6, events.count { it is NotificationEvent.ActionInvoked }) }
            val appEvents = readApplicationEvents(applicationLog)
            assertEquals(1, appEvents.count { it["event"]?.jsonPrimitive?.content == "activate-action" })
            assertEquals(1, appEvents.count { it["event"]?.jsonPrimitive?.content == "activate" })
            nativeClient.command("frames")
            val firstFrame = nativeClient.awaitLine { it.startsWith("FRAMES ") }.removePrefix("FRAMES ").toLong()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var lastFrame: Long
            do {
                nativeClient.command("frames")
                lastFrame = nativeClient.awaitLine { it.startsWith("FRAMES ") }.removePrefix("FRAMES ").toLong()
                check(System.nanoTime() < deadline) { "Native animation stopped after notification removal" }
            } while (lastFrame < firstFrame + 3)
            native.capture(artifacts.resolve("notifications-removed-frames-continue.png"))
            assertTrue(frontend.isAlive && permissionStore.isAlive && documents.isAlive)
            Files.writeString(artifacts.resolve("notification-results.json"), buildJsonObject {
                put("status", "passed"); put("registry_is_sandbox_proof", false)
                put("frontend_public_action_cross_app_delivery_observed", crossApplicationDelivery)
                put("public_action_app_isolation_proven", false)
                put("first_animation_frame", firstFrame); put("last_animation_frame", lastFrame)
                put("native_activation_tokens_consumed", usedTokens.size)
                put("evidence", JsonArray(evidence))
            }.toString())
        } catch (error: Throwable) {
            failure = error
            Files.writeString(artifacts.resolve("notification-failure.txt"), error.stackTraceToString())
            host?.let { native -> clean { native.capture(artifacts.resolve("notification-failure.png")) } }
        } finally {
            host?.let { native ->
                clean { native.onOwner { notificationObserver?.close(); activationObserver?.close(); devices?.close() } }
            }
            clean { (host?.backend ?: backend.get())?.requestStop() }
            owner?.let { worker -> clean { worker.join(45_000); assertFalse(worker.isAlive, "The native shell must release its notification/portal exports") } }
            // These PIDs come only from the executable in our CREATE_NEW private service file.
            clean { stopActivatedApplication(applicationLog, fixtures.resolve("notification-application.py")) }
            processes.asReversed().forEach { process -> clean { process.close() } }
            owned.asReversed().forEach { path -> clean { Files.deleteIfExists(path) } }
            ownerFailure.get()?.let { error -> clean { throw AssertionError("Native notification compositor failed", error) } }
        }
        failure?.let { throw it }
    }

    private fun notificationEnvironment(): HashMap<String, String> = HashMap(System.getenv()).apply {
        check(get("WLR_BACKENDS") in setOf("headless", "wayland") && get("WLR_RENDERER") == "gles2") { "Use the explicit isolated headless/nested EGL portal runner" }
        val realHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()
        val home = Path.of(checkNotNull(get("HOME"))).toAbsolutePath().normalize()
        val privateRoot = assertNotNull(home.parent)
        check(!home.startsWith(realHome) && privateRoot != Path.of("/")) { "A private smoke HOME is required" }
        for (name in listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME")) {
            val path = Path.of(checkNotNull(get(name)) { "Missing isolated $name" }).toAbsolutePath().normalize()
            check(path.startsWith(privateRoot) && Files.isDirectory(path)) { "$name must be a pre-existing isolated directory" }
        }
        val address = checkNotNull(get("DBUS_SESSION_BUS_ADDRESS"))
        val busPath = Regex("(?:^|;)unix:path=([^,;]+)").find(address)?.groupValues?.get(1)?.let(Path::of)
        check(busPath != null && busPath.startsWith(privateRoot)) { "Never run this scenario on the host session bus" }
        val runtime = Path.of(checkNotNull(get("XDG_RUNTIME_DIR")))
        check(Files.getPosixFilePermissions(runtime) == PosixFilePermissions.fromString("rwx------")) { "Native runtime must be 0700" }
        val prefix = Path.of(checkNotNull(get("KONS_PORTAL_PREFIX")) { "Use the runner's installed KONS_PORTAL_PREFIX" }).toAbsolutePath().normalize()
        check(Files.isExecutable(prefix.resolve("bin/kons-shell"))) { "The installed Kons distribution is required" }
        val fixtureServices = Path.of(getValue("XDG_DATA_HOME")).resolve("dbus-1/services").toAbsolutePath().normalize()
        check(Files.isDirectory(fixtureServices)) { "Create the private fixture servicedir before starting dbus-daemon" }
        val config = busPath.parent.resolve("bus.conf")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(config.toFile())
        val nodes = document.getElementsByTagName("servicedir")
        val serviceDirectories = (0 until nodes.length).map { Path.of(nodes.item(it).textContent).toAbsolutePath().normalize() }.toSet()
        assertEquals(setOf(fixtureServices, prefix.resolve("share/dbus-1/services"), privateRoot.resolve("official-services")), serviceDirectories,
            "Only this installation, scoped fixture applications and the private official service copies may be activated")
        for (executable in listOf("/usr/bin/python", "/usr/bin/env", "/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-permission-store")) {
            check(Files.isExecutable(Path.of(executable))) { "Missing native notification prerequisite: $executable" }
        }
        put("XDG_CURRENT_DESKTOP", "Kons"); put("XDG_DATA_DIRS", getValue("XDG_DATA_HOME"))
        put("GSETTINGS_SCHEMA_DIR", "/usr/share/glib-2.0/schemas")
        remove("DISPLAY"); remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
    }

    private fun descendants(node: SemanticsNode): Sequence<SemanticsNode> = sequence {
        yield(node)
        for (child in node.children) yieldAll(descendants(child))
    }

    private fun typed(signature: String, value: kotlinx.serialization.json.JsonElement): JsonObject = buildJsonObject {
        put("signature", signature); put("value", value)
    }

    private fun activationToken(event: JsonObject): String {
        val platform = event.getValue("platform").jsonObject
        assertEquals("a{sv}", platform.getValue("signature").jsonPrimitive.content)
        return platform.getValue("value").jsonObject.getValue("activation-token").jsonPrimitive.content.also { assertTrue(it.isNotBlank()) }
    }

    private fun assertIconPixels(native: NativePortalHost, item: NotificationItem, path: Path): JsonObject {
        val bounds = native.onOwner { assertNotNull(tagNode("notification-card-${item.id}")).boundsInWindow }
        val desktop = native.onOwner { backend.desktopBounds }
        val colors = listOf(0xf11fb3, 0x11dde9, 0xf7d317, 0x3547e5)
        val counts = IntArray(4)
        val xs = LongArray(4)
        val ys = LongArray(4)
        Image.makeFromEncoded(Files.readAllBytes(path)).use { image ->
            Bitmap().use { bitmap ->
                assertTrue(bitmap.allocPixels(ImageInfo.makeN32Premul(image.width, image.height)))
                assertTrue(image.readPixels(bitmap))
                assertNotNull(bitmap.peekPixels()).use { pixels ->
                    val sx = image.width.toFloat() / desktop.width
                    val sy = image.height.toFloat() / desktop.height
                    val left = floor(bounds.left * sx).toInt().coerceIn(0, image.width)
                    val right = ceil(bounds.right * sx).toInt().coerceIn(left, image.width)
                    val top = floor(bounds.top * sy).toInt().coerceIn(0, image.height)
                    val bottom = ceil(bounds.bottom * sy).toInt().coerceIn(top, image.height)
                    for (y in top until bottom) for (x in left until right) {
                        val actual = pixels.getColor(x, y)
                        val index = colors.indexOfFirst { expected ->
                            listOf(0, 8, 16).all { shift -> abs(((actual ushr shift) and 255) - ((expected ushr shift) and 255)) <= 2 }
                        }
                        if (index >= 0) { counts[index]++; xs[index] += x.toLong(); ys[index] += y.toLong() }
                    }
                }
            }
        }
        for ((index, count) in counts.withIndex()) assertTrue(count >= 12, "Native card pixels omit memfd icon quadrant $index: ${counts.toList()}")
        val cx = counts.indices.map { xs[it].toDouble() / counts[it] }
        val cy = counts.indices.map { ys[it].toDouble() / counts[it] }
        assertTrue(cx[0] < cx[1] && cx[2] < cx[3] && cy[0] < cy[2] && cy[1] < cy[3], "The actual rasterized icon must preserve its four-quadrant pattern")
        return buildJsonObject {
            put("event", "native-icon-pixels"); put("file", path.toString()); put("generation", item.generation)
            put("quadrant_pixels", JsonArray(counts.map(::JsonPrimitive)))
        }
    }

    private fun readApplicationEvents(path: Path): List<JsonObject> {
        if (!Files.exists(path)) return emptyList()
        val text = Files.readString(path)
        return text.substringBeforeLast('\n', "").lineSequence().filter(String::isNotBlank)
            .map { Json.parseToJsonElement(it).jsonObject }.toList()
    }

    private fun awaitApplicationEvent(path: Path, event: String): JsonObject {
        path.fileSystem.newWatchService().use { watcher ->
            path.parent.register(watcher, ENTRY_CREATE, ENTRY_MODIFY)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (true) {
                val events = readApplicationEvents(path)
                check(events.none { it["event"]?.jsonPrimitive?.content == "error" }) { "Activated application failed: $events" }
                events.firstOrNull { it["event"]?.jsonPrimitive?.content == event }?.let { return it }
                val key = watcher.poll((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                    ?: error("No real activated application event '$event': $events")
                key.pollEvents()
                check(key.reset())
            }
        }
    }

    private fun awaitLogLine(path: Path, expected: String) {
        path.fileSystem.newWatchService().use { watcher ->
            path.parent.register(watcher, ENTRY_CREATE, ENTRY_MODIFY)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!Files.exists(path) || Files.readString(path).lineSequence().none { it == expected }) {
                val key = watcher.poll((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                    ?: error("The real application window did not consume '$expected'")
                key.pollEvents()
                check(key.reset())
            }
        }
    }

    private fun stopActivatedApplication(path: Path, executable: Path) {
        val events = readApplicationEvents(path)
        val started = events.firstOrNull {
            it["event"]?.jsonPrimitive?.content in setOf("process-started", "application-started")
        } ?: return
        val process = ProcessHandle.of(started.getValue("pid").jsonPrimitive.long).orElse(null)
        val windows = events.filter { it["event"]?.jsonPrimitive?.content == "window-started" }
            .mapNotNull { ProcessHandle.of(it.getValue("window_pid").jsonPrimitive.long).orElse(null) }
        try {
            if (process?.isAlive == true) {
                assertTrue(process.info().arguments().orElse(emptyArray()).contains(executable.toString()),
                    "Never terminate a process outside our scoped Application executable")
                process.destroy()
                try { process.onExit().get(10, TimeUnit.SECONDS) } catch (_: java.util.concurrent.TimeoutException) {
                    process.destroyForcibly(); process.onExit().get(10, TimeUnit.SECONDS)
                }
            }
        } finally {
            for (child in windows) {
                if (child.isAlive) {
                    assertTrue(child.info().arguments().orElse(emptyArray()).contains(AppA),
                        "Only this activated application's recorded native window may be reclaimed")
                    child.destroy()
                    try { child.onExit().get(5, TimeUnit.SECONDS) } catch (_: java.util.concurrent.TimeoutException) {
                        child.destroyForcibly(); child.onExit().get(5, TimeUnit.SECONDS)
                    }
                }
            }
        }
    }

    private fun desktopArgument(value: String): String = "\"" + value.replace("%", "%%").replace("\\", "\\\\")
        .replace("\"", "\\\"").replace("$", "\\$").replace("`", "\\`") + "\""

    private fun serviceArgument(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private companion object {
        const val AppA = "uk.yurin.kons.PortalNotificationA"
        const val AppB = "uk.yurin.kons.PortalNotificationB"
        const val Background = "uk.yurin.kons.PortalNotificationBackground"
        const val Probe = "uk.yurin.kons.PortalNotificationProbe"
        const val Frontend = "org.freedesktop.portal.Desktop"
        const val Backend = "org.freedesktop.impl.portal.desktop.kons"
        const val Legacy = "org.freedesktop.Notifications"
        const val PermissionStore = "org.freedesktop.impl.portal.PermissionStore"
        const val Documents = "org.freedesktop.portal.Documents"
        const val PortalRoot = "/org/freedesktop/portal/desktop"
    }
}

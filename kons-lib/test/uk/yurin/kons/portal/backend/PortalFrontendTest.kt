package uk.yurin.kons.portal.backend

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DesktopBus
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.support.PrivatePortalBus

/** Runs the installed frontend, not a stand-in implementing its well-known name. */
class PortalFrontendTest {
    @Test
    fun officialFrontendRoutesAccessAndEmitsSuccessAndCancellation() = runBlocking {
        withTimeout(90_000) {
            val root = Files.createTempDirectory("kons-portal-frontend-")
            val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val scope = CoroutineScope(dispatcher + SupervisorJob())
            val processes = ArrayList<Process>()
            var ownedBus: PrivatePortalBus? = null
            var ownedBackend: PortalBackendService? = null
            var ownedDialogs: PortalDialogHost? = null
            var primaryFailure: Throwable? = null
            try {
                val bus = PrivatePortalBus.start().also { ownedBus = it }
                val dialogs = PortalDialogHost(scope).also { ownedDialogs = it }
                val backend = PortalBackendService(scope, dialogs) { bus.connect() }.also { ownedBackend = it }
                val env = isolatedEnvironment(root, bus.address)
                val observer = bus.connect()
                startService("/usr/lib/xdg-permission-store", "org.freedesktop.impl.portal.PermissionStore", env, observer, root, processes)
                startService("/usr/lib/xdg-document-portal", "org.freedesktop.portal.Documents", env, observer, root, processes)
                backend.start().getOrThrow()
                startService("/usr/lib/xdg-desktop-portal", "org.freedesktop.portal.Desktop", env, observer, root, processes)
                for ((index, approved) in listOf(true, false).withIndex()) {
                    val appId = "uk.yurin.kons.PortalAccessSmoke$index"
                    val connection = withContext(Dispatchers.IO) { bus.connect() }
                    try {
                        connection.call(
                            FRONTEND, PORTAL_PATH, "org.freedesktop.host.portal.Registry", "Register",
                            "sa{sv}", listOf(appId, emptyMap<String, Variant<*>>()),
                        ).use { assertEquals("", it.signature) }
                        val token = "access_$index"
                        val sender = connection.uniqueName.removePrefix(":").replace('.', '_')
                        val handle = "/org/freedesktop/portal/desktop/request/$sender/$token"
                        val response = CompletableDeferred<UInt>()
                        val signal = withContext(Dispatchers.IO) {
                            connection.subscribeSignal(
                                "org.freedesktop.portal.Request", "Response", handle,
                                sender = checkNotNull(connection.getNameOwner(FRONTEND)),
                            ) { message ->
                                try {
                                    check(message.signature == "ua{sv}")
                                    check(message.values.size == 2)
                                    response.complete(message.uint(0))
                                } catch (error: Throwable) {
                                    response.completeExceptionally(error)
                                }
                            }
                        }
                        try {
                            connection.call(
                                FRONTEND, PORTAL_PATH, "org.freedesktop.portal.Camera", "AccessCamera",
                                "a{sv}", listOf(mapOf("handle_token" to Variant(token, "s"))),
                            ).use { reply ->
                                assertEquals("o", reply.signature)
                                assertEquals(handle, assertIs<DBusPath>(reply.values.single()).path)
                            }
                            val prompt = dialogs.prompt.filterNotNull().first { it.identity.handle == handle }
                            assertIs<PortalPrompt.Access>(prompt)
                            assertEquals(appId, prompt.identity.appId)
                            withContext(dispatcher) {
                                dialogs.complete(handle, if (approved) PortalDecision.Access(emptyMap()) else PortalDecision.Cancelled)
                            }
                            assertEquals(if (approved) 0u else 1u, response.await())
                            assertEquals(null, dialogs.prompt.value)
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { signal.close() }
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { connection.close() }
                    }
                }
                assertTrue(processes.all { it.isAlive }, "The real frontend and permission services must remain alive")
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                withContext(NonCancellable) {
                    var failure: Throwable? = null
                    suspend fun clean(action: suspend () -> Unit) {
                        try {
                            action()
                        } catch (error: Throwable) {
                            if (failure == null) failure = error else failure!!.addSuppressed(error)
                        }
                    }
                    clean { withContext(dispatcher) {
                        val backend = ownedBackend
                        if (backend != null) backend.close() else ownedDialogs?.close()
                    } }
                    clean { ownedBackend?.awaitClosed() }
                    processes.asReversed().forEach { process ->
                        clean {
                            withContext(Dispatchers.IO) {
                                process.destroy()
                                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                                    process.destroyForcibly()
                                    check(process.waitFor(5, TimeUnit.SECONDS)) { "Owned portal service did not exit" }
                                }
                                process.inputStream.close()
                                process.errorStream.close()
                                process.outputStream.close()
                            }
                        }
                    }
                    clean { withContext(Dispatchers.IO) { ownedBus?.close() } }
                    clean { scope.coroutineContext.job.cancelAndJoin() }
                    clean { dispatcher.close() }
                    clean { withContext(Dispatchers.IO) { root.toFile().deleteRecursively() } }
                    failure?.let { cleanup ->
                        val primary = primaryFailure
                        if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
                    }
                }
            }
        }
    }

    private fun isolatedEnvironment(root: Path, address: String): Map<String, String> {
        val environment = HashMap(System.getenv())
        for ((key, directory) in mapOf("HOME" to "home", "XDG_CONFIG_HOME" to "config", "XDG_DATA_HOME" to "data",
            "XDG_CACHE_HOME" to "cache", "XDG_STATE_HOME" to "state", "XDG_RUNTIME_DIR" to "runtime")) {
            val path = Files.createDirectories(root.resolve(directory))
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            environment[key] = path.toString()
        }
        val share = Files.createDirectories(root.resolve("share"))
        val portals = Files.createDirectories(share.resolve("xdg-desktop-portal/portals"))
        Files.writeString(portals.resolve("kons.portal"), "[portal]\nDBusName=org.freedesktop.impl.portal.desktop.kons\nInterfaces=org.freedesktop.impl.portal.Access;\nUseIn=Kons;\n")
        // XDG_DESKTOP_PORTAL_DIR overrides both descriptor and routing-config discovery.
        Files.writeString(portals.resolve("portals.conf"), "[preferred]\ndefault=none\norg.freedesktop.impl.portal.Access=kons\n")
        val applications = Files.createDirectories(share.resolve("applications"))
        repeat(2) { index ->
            Files.writeString(applications.resolve("uk.yurin.kons.PortalAccessSmoke$index.desktop"),
                "[Desktop Entry]\nType=Application\nName=Kons access smoke $index\nExec=/bin/true\n")
        }
        environment["DBUS_SESSION_BUS_ADDRESS"] = address
        environment["XDG_CURRENT_DESKTOP"] = "Kons"
        environment["XDG_DATA_DIRS"] = share.toString()
        environment["XDG_DESKTOP_PORTAL_DIR"] = portals.toString()
        environment["GSETTINGS_SCHEMA_DIR"] = "/usr/share/glib-2.0/schemas"
        environment["PIPEWIRE_RUNTIME_DIR"] = root.resolve("runtime").toString()
        environment.remove("DISPLAY")
        environment.remove("WAYLAND_DISPLAY")
        return environment
    }

    private suspend fun startService(
        executable: String,
        name: String,
        environment: Map<String, String>,
        connection: DesktopBus,
        root: Path,
        processes: MutableList<Process>,
    ) {
        val appeared = CompletableDeferred<Unit>()
        val registration = withContext(Dispatchers.IO) {
            connection.subscribeSignal(
                "org.freedesktop.DBus", "NameOwnerChanged", "/org/freedesktop/DBus", "org.freedesktop.DBus",
            ) { message ->
                try {
                    check(message.signature == "sss")
                    if (message.string(0) == name && message.string(2).isNotEmpty()) appeared.complete(Unit)
                } catch (error: Throwable) {
                    appeared.completeExceptionally(error)
                }
            }
        }
        try {
            val log = root.resolve(executable.substringAfterLast('/') + ".log").toFile()
            val process = ProcessBuilder(executable).apply {
                environment().clear()
                environment().putAll(environment)
                redirectErrorStream(true)
                redirectOutput(log)
            }.start()
            processes += process
            process.onExit().thenAccept {
                appeared.completeExceptionally(IllegalStateException("$executable exited ${it.exitValue()}: ${log.readText()}"))
            }
            try {
                withTimeout(30_000) { appeared.await() }
            } catch (error: Throwable) {
                throw IllegalStateException("$executable did not become ready: ${log.readText()}", error)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { registration.close() }
        }
    }

    private companion object {
        const val FRONTEND = "org.freedesktop.portal.Desktop"
        const val PORTAL_PATH = "/org/freedesktop/portal/desktop"
    }
}

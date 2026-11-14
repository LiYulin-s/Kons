package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import java.nio.file.Files
import java.nio.file.Path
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.freedesktop.dbus.types.UInt32
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.control.ShellPortalControlService
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.wlroots.WlrootsBackend

class PortalActivationNativeSmokeTest {
    @Test
    fun installedHelperAndBrokerActivationStartOnlyTheExistingIdleBackend() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        check(System.getenv("WLR_BACKENDS") in setOf("headless", "wayland"))
        val prefix = Path.of(checkNotNull(System.getenv("KONS_PORTAL_PREFIX")))
        val executable = prefix.resolve("bin/kons-shell")
        check(Files.isExecutable(executable)) { "Install the tested distribution before activation smoke" }
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifacts = Files.createTempDirectory(Files.createDirectories(repo.resolve("build/native-smoke/portals/activation")), "run-")
        val environment = System.getenv().toMutableMap().apply { remove("KONS_SESSION_READY_FILE") }
        check(environment.getValue("DBUS_SESSION_BUS_ADDRESS").startsWith("unix:path="))
        val failure = AtomicReference<Throwable?>()
        val backendRef = AtomicReference<WlrootsBackend?>()
        val ready = CompletableFuture<NativePortalHost>()
        val draws = AtomicLong()
        val states = ArrayList<PortalBackendState>()
        val helpers = ArrayList<Process>()
        val observer = DesktopBus.connect(environment.getValue("DBUS_SESSION_BUS_ADDRESS"))
        var owner: Thread? = null
        var native: NativePortalHost? = null
        var thrown: Throwable? = null
        fun helper(name: String): Process = ProcessBuilder(executable.toString(), "--activate-portal").apply {
            environment().clear(); environment().putAll(environment)
            redirectErrorStream(true)
            redirectOutput(artifacts.resolve("$name.log").toFile())
        }.start().also(helpers::add)
        fun completed(process: Process): Int {
            check(process.waitFor(30, TimeUnit.SECONDS)) { "Installed activation helper did not exit" }
            return process.exitValue()
        }
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = thrown
                if (previous == null) thrown = error else if (previous !== error) previous.addSuppressed(error)
            }
        }
        try {
            for (name in listOf(PortalBackendService.SERVICE_NAME, ShellPortalControlService.ServiceName, "org.freedesktop.Notifications", "org.freedesktop.portal.Desktop")) {
                assertNull(observer.getNameOwner(name), "Activation smoke requires an unowned private bus: $name")
            }
            assertTrue(completed(helper("absent-shell")) != 0)
            owner = thread(name = "kons-activation-owner") {
                try {
                    runCompose {
                        val backend = LocalWlroots.current
                        backendRef.set(backend)
                        val graphics = assertNotNull(LocalGraphics.current)
                        val session = rememberShellSession(startPortalEagerly = false)
                        SideEffect { ready.complete(NativePortalHost(backend, graphics, session, draws, failure)) }
                        Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                            KonsShell(ShellPreview.None, session)
                        }
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                    ready.completeExceptionally(error)
                }
            }
            val host = ready.get(30, TimeUnit.SECONDS).also { native = it }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var controlOwner: String? = null
            while (controlOwner == null) {
                failure.get()?.let { throw it }
                check(System.nanoTime() < deadline) { "Control service did not become available" }
                controlOwner = observer.getNameOwner(ShellPortalControlService.ServiceName)
                if (controlOwner == null) Thread.sleep(10)
            }
            host.onOwner {
                assertEquals(PortalBackendState.Idle, session.portal.backend.state.value)
                session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.portal.backend.state.collect { states += it }
                }
            }
            assertNull(observer.getNameOwner(PortalBackendService.SERVICE_NAME))
            val socket = host.backend.socketName
            val first = CompletableFuture.supplyAsync {
                observer.callBlocking("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "StartServiceByName",
                    "su", listOf(PortalBackendService.SERVICE_NAME, UInt32(0))).use { reply ->
                    assertEquals("u", reply.signature)
                    (reply.values.single() as UInt32).toLong()
                }
            }
            val second = helper("concurrent-helper")
            assertTrue(first.get(30, TimeUnit.SECONDS) in 1L..2L)
            assertEquals(0, completed(second))
            host.await("activated existing backend") { session.portal.backend.state.value == PortalBackendState.Running }
            val portalOwner = assertNotNull(observer.getNameOwner(PortalBackendService.SERVICE_NAME))
            assertEquals(controlOwner, observer.getNameOwner(ShellPortalControlService.ServiceName))
            assertEquals(socket, host.backend.socketName)
            host.onOwner { assertEquals(listOf(PortalBackendState.Idle, PortalBackendState.Starting, PortalBackendState.Running), states) }
            assertEquals(0, completed(helper("already-running")))
            assertEquals(portalOwner, observer.getNameOwner(PortalBackendService.SERVICE_NAME))
            host.capture(artifacts.resolve("existing-compositor-after-activation.png"))

            host.onOwner { session.portal.backend.close() }
            host.await("closed backend") { session.portal.backend.state.value == PortalBackendState.Closed }
            assertTrue(completed(helper("closed-backend")) != 0)
            assertNull(observer.getNameOwner(PortalBackendService.SERVICE_NAME))
            host.capture(artifacts.resolve("compositor-survives-rejected-restart.png"))
            host.onOwner { backend.requestStop() }
            owner.join(30_000)
            assertFalse(owner.isAlive)
            failure.get()?.let { throw it }
            assertNull(observer.getNameOwner(ShellPortalControlService.ServiceName))
            assertTrue(completed(helper("stopped-shell")) != 0)
            Files.writeString(artifacts.resolve("activation-results.txt"),
                "installed-helper=passed\nbroker-activation=passed\nsingle-idle-start=passed\nclosed-restart=rejected\nmissing-shell=rejected\n")
        } catch (error: Throwable) {
            thrown = error
            clean { Files.writeString(artifacts.resolve("failure.txt"), error.stackTraceToString()) }
        } finally {
            for (process in helpers) clean {
                if (process.isAlive) process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
                process.inputStream.close(); process.errorStream.close(); process.outputStream.close()
            }
            if (owner?.isAlive == true) {
                clean { native?.onOwner { backend.requestStop() } ?: backendRef.get()?.requestStop() }
                clean { owner.join(30_000); check(!owner.isAlive) { "Owned compositor did not stop" } }
            }
            clean { observer.close() }
            failure.get()?.let { error -> if (thrown == null) thrown = error else if (thrown !== error) thrown!!.addSuppressed(error) }
        }
        thrown?.let { throw it }
    }
}

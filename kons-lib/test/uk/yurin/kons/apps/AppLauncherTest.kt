package uk.yurin.kons.apps

import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AppLauncherTest {
    @TempDir
    lateinit var tmp: Path

    private fun app(exec: String, terminal: Boolean = false, path: String? = null) = DesktopApp(
        id = "x.desktop", name = "X", genericName = null, comment = null, icon = null, exec = exec,
        workingDirectory = path, terminal = terminal, keywords = emptyList(), categories = emptyList(),
        source = Path.of("/x.desktop"),
    )

    private fun bin(vararg programs: String): Path {
        val dir = tmp.resolve("bin").also { it.createDirectories() }
        for (program in programs) {
            dir.resolve(program).also { it.writeText("#!/bin/sh\n") }
                .setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return dir
    }

    @Test
    fun processAppliesTheConsumerEnvironmentPolicy() {
        val launcher = AppLauncher(
            dirs = XdgDirs(mapOf("HOME" to tmp.toString())),
            configureEnvironment = {
                it["KONS_TEST_SOCKET"] = "kons-test-1"
                it.remove("DISPLAY")
            },
        )
        val process = launcher.buildProcess(app("firefox --new-window %u", path = tmp.toString()))
        assertEquals(listOf("firefox", "--new-window"), process.command())
        assertEquals("kons-test-1", process.environment()["KONS_TEST_SOCKET"])
        assertFalse("DISPLAY" in process.environment())
        assertEquals(tmp.toFile(), process.directory())
    }

    @Test
    fun defaultLauncherAddsNoCompositorPolicy() {
        val launcher = AppLauncher(dirs = XdgDirs(mapOf("HOME" to tmp.toString())))
        val process = launcher.buildProcess(app("firefox"))
        assertFalse("KONS_TEST_SOCKET" in process.environment())
        // Untouched by the launcher: the inherited environment keeps its own X11 display if any.
        assertTrue("DISPLAY" in process.environment() || "DISPLAY" !in System.getenv())
    }

    @Test
    fun launchReportsAnEarlyFailureAndAcceptsALongRunningClient() = runBlocking {
        val launcher = AppLauncher(dirs = XdgDirs(mapOf("HOME" to tmp.toString())))

        val failed = launcher.launch(app("sh -c \"echo missing-library >&2; exit 3\""))
        assertEquals("missing-library", failed.exceptionOrNull()?.message)

        assertEquals(Unit, launcher.launch(app("sleep 30")).getOrNull())
    }

    @Test
    fun terminalAppsRunInsideTheConfiguredOrFirstInstalledTerminal() {
        val withEnv = AppLauncher(dirs = XdgDirs(mapOf("HOME" to tmp.toString(), "TERMINAL" to "myterm")))
        assertEquals(listOf("myterm", "-e", "htop"), withEnv.command(app("htop", terminal = true)))

        val path = bin("xterm", "konsole").toString()
        val installed = AppLauncher(dirs = XdgDirs(mapOf("HOME" to tmp.toString(), "PATH" to path)))
        // konsole is preferred over xterm in the known-terminal order.
        assertEquals(listOf("konsole", "-e", "htop"), installed.command(app("htop", terminal = true)))

        val none = AppLauncher(
            dirs = XdgDirs(mapOf("HOME" to tmp.toString(), "PATH" to tmp.resolve("empty").toString())),
        )
        assertNull(none.terminalCommand())
    }
}

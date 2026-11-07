package uk.yurin.kons.apps

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
            dir.resolve(program).also { it.writeText("#!/bin/sh\n") }.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return dir
    }

    @Test
    fun processUsesTheCompositorSocketAndNoHostX11() {
        val launcher = AppLauncher({ "kons-test-1" }, XdgDirs(mapOf("HOME" to tmp.toString())))
        val process = launcher.buildProcess(app("firefox --new-window %u", path = tmp.toString()))
        assertEquals(listOf("firefox", "--new-window"), process.command())
        assertEquals("kons-test-1", process.environment()["WAYLAND_DISPLAY"])
        assertFalse("DISPLAY" in process.environment())
        assertEquals(tmp.toFile(), process.directory())
    }

    @Test
    fun launchReportsAnEarlyFailureAndAcceptsALongRunningClient() = runBlocking {
        val launcher = AppLauncher({ null }, XdgDirs(mapOf("HOME" to tmp.toString())))

        val failed = launcher.launch(app("sh -c \"echo missing-library >&2; exit 3\""))
        assertEquals("missing-library", failed.exceptionOrNull()?.message)

        assertEquals(Unit, launcher.launch(app("sleep 30")).getOrNull())
    }

    @Test
    fun terminalAppsRunInsideTheConfiguredOrFirstInstalledTerminal() {
        val withEnv = AppLauncher({ null }, XdgDirs(mapOf("HOME" to tmp.toString(), "TERMINAL" to "myterm")))
        assertEquals(listOf("myterm", "-e", "htop"), withEnv.command(app("htop", terminal = true)))

        val path = bin("xterm", "konsole").toString()
        val installed = AppLauncher({ null }, XdgDirs(mapOf("HOME" to tmp.toString(), "PATH" to path)))
        // konsole is preferred over xterm in the known-terminal order.
        assertEquals(listOf("konsole", "-e", "htop"), installed.command(app("htop", terminal = true)))

        val none = AppLauncher({ null }, XdgDirs(mapOf("HOME" to tmp.toString(), "PATH" to tmp.resolve("empty").toString())))
        assertNull(none.terminalCommand())
    }

    @Test
    fun pinsPersistInOrderAndDefaultsPickOneAppPerRole() {
        val store = PinnedAppStore(tmp.resolve("config/kons/pinned-apps"))
        assertNull(store.load(), "never saved")
        store.save(listOf("b.desktop", "a.desktop"))
        assertEquals(listOf("b.desktop", "a.desktop"), store.load())
        store.save(emptyList())
        assertEquals(emptyList(), store.load(), "an emptied list stays empty instead of reseeding defaults")

        val installed = listOf("chromium.desktop", "foot.desktop", "org.kde.konsole.desktop", "mpv.desktop", "other.desktop")
        assertEquals(listOf("chromium.desktop", "org.kde.konsole.desktop", "mpv.desktop"), PinnedAppStore.defaults(installed))
    }
}

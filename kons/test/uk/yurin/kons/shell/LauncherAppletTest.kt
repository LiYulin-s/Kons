package uk.yurin.kons.shell

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.window.WindowId

class LauncherAppletTest {
    private lateinit var scope: CoroutineScope

    @BeforeEach
    fun setUp() {
        scope = CoroutineScope(Dispatchers.Default + Job())
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    private fun konsole() = DesktopApp(
        id = "org.kde.konsole.desktop",
        name = "Konsole",
        genericName = "Terminal",
        comment = null,
        icon = "utilities-terminal",
        exec = "konsole",
        workingDirectory = null,
        terminal = false,
        keywords = emptyList(),
        categories = emptyList(),
        source = Path.of("/usr/share/applications/org.kde.konsole.desktop"),
    )

    private fun host(wm: WindowManagerState, ok: Boolean = true) = LauncherHost(
        wm = wm,
        scope = scope,
        start = { if (ok) Result.success(Unit) else Result.failure(IllegalStateException("boom")) },
        timeoutMillis = 50,
    )

    @Test
    fun toggleRaisesOneLauncherSlotAndPickIsReplacedByTheWindow() = runBlocking {
        val wm = WindowManagerState(2)
        val window = WindowId(7)
        val host = host(wm)

        host.toggle()
        assertEquals(WorkspaceSlot.Launcher(AppletInstanceId(1)), wm.activeLauncher())
        assertEquals(LauncherHost.Phase.Browsing, host.states.getValue(1).phase)

        host.pick(konsole())
        val launching = host.states.getValue(1).phase
        assertTrue(launching is LauncherHost.Phase.Launching, "picking an app arms the launcher slot")

        val placed = host.onWindows(listOf(window))
        wm.sync(listOf(window))
        assertEquals(listOf(window), placed)
        assertEquals(listOf(WorkspaceSlot.Window(window)), wm.activeSlots())
        assertTrue(host.states.isEmpty(), "the launcher state is dropped once the window exists")

        // The keybinding toggles: raise again, then take it down.
        host.toggle()
        assertNotNull(wm.activeLauncher())
        host.toggle()
        assertNull(wm.activeLauncher())
    }

    @Test
    fun aFailedLaunchKeepsTheLauncherSlotWithItsReason() = runBlocking {
        val wm = WindowManagerState(2)
        val host = host(wm, ok = false)
        host.toggle()
        host.pick(konsole())
        withTimeout(TimeUnit.SECONDS.toMillis(3)) {
            while (host.states[1]?.phase !is LauncherHost.Phase.Failed) delay(5)
        }
        val failed = host.states.getValue(1).phase as LauncherHost.Phase.Failed
        assertEquals("boom", failed.message)
        assertEquals(1, wm.activeSlots().size)

        host.dismiss(1)
        assertTrue(wm.activeSlots().isEmpty())
        assertNull(wm.activeLauncher())
    }
}

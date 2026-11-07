package uk.yurin.kons.shell

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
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
    fun launchPlacesAPlaceholderThatTheMappedWindowReplaces() = runBlocking {
        val wm = WindowManagerState(2)
        val window = WindowId(7)
        val host = host(wm)

        host.launch(konsole())
        assertEquals(
            listOf(WorkspaceSlot.Applet(AppletKind.Launcher, AppletInstanceId(1))),
            wm.activeSlots(),
        )
        assertEquals("Konsole", host.states.getValue(1).appName)
        assertEquals(null, host.states.getValue(1).failure)

        val placed = host.onWindows(listOf(window))
        wm.sync(listOf(window))

        assertEquals(listOf(window), placed)
        assertEquals(listOf(WorkspaceSlot.Window(window)), wm.activeSlots())
        assertTrue(host.states.isEmpty(), "the placeholder state is dropped once the window exists")
    }

    @Test
    fun aFailedLaunchKeepsItsSlotUntilDismissed() = runBlocking {
        val wm = WindowManagerState(2)
        val host = host(wm, ok = false)
        host.launch(konsole())
        withTimeout(TimeUnit.SECONDS.toMillis(3)) {
            while (host.states[1]?.failure == null) delay(5)
        }
        assertEquals("boom", host.states.getValue(1).failure)
        assertEquals(1, wm.activeSlots().size)

        host.dismiss(1)
        assertTrue(wm.activeSlots().isEmpty())
        assertTrue(host.states.isEmpty())
    }
}

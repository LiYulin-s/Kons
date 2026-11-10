package uk.yurin.kons.shell

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.apps.ApplicationRepository
import uk.yurin.kons.apps.ApplicationWatchPaths
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.apps.DesktopAppScanner
import uk.yurin.kons.apps.IconThemeResolver
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.apps.createAppIconLoader
import uk.yurin.kons.shell.launcher.ShellLaunchCoordinator
import uk.yurin.kons.shell.launcher.ShellLaunchPhase
import uk.yurin.kons.shell.workspace.WindowManagerState

class ApplicationRepositoryTest {
    @TempDir
    lateinit var tmp: Path

    private val dataHome get() = tmp.resolve("data")

    private fun desktop(relative: String, vararg body: String) {
        val file = dataHome.resolve("applications").resolve(relative)
        file.parent.createDirectories()
        file.writeText((listOf("[Desktop Entry]", "Type=Application") + body).joinToString("\n"))
    }

    private fun repository(scope: CoroutineScope): ApplicationRepository {
        val dirs = XdgDirs(
            mapOf(
                "HOME" to tmp.resolve("home").toString(),
                "XDG_DATA_HOME" to dataHome.toString(),
                "XDG_DATA_DIRS" to tmp.resolve("system").toString(),
                "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
                "PATH" to "",
                "LC_ALL" to "C",
            ),
        )
        return ApplicationRepository(
            parentScope = scope,
            scanner = DesktopAppScanner(dirs, desktops = listOf("Kons"))::scan,
            defaultPins = { emptyList() },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = ApplicationWatchPaths.from(dirs),
        )
    }

    private suspend fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (true) {
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
            delay(20)
        }
    }

    @Test
    fun applicationRefreshDoesNotResetLaunchSessions() = runBlocking {
        val app = DesktopApp(
            id = "launch.desktop",
            name = "Launch",
            genericName = null,
            comment = null,
            icon = null,
            exec = "true",
            workingDirectory = null,
            terminal = false,
            keywords = emptyList(),
            categories = emptyList(),
            source = tmp.resolve("launch.desktop"),
        )
        desktop("launch.desktop", "Name=Launch", "Exec=true")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val coordinatorScope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope)
        val wm = WindowManagerState(1)
        val launchGate = CompletableDeferred<Result<Unit>>()
        val coordinator = ShellLaunchCoordinator(
            wm = wm,
            scope = coordinatorScope,
            launchApp = { launchGate.await() },
            timeoutMillis = 60_000,
        )
        try {
            repo.start()
            await("catalog") { repo.snapshot.byId["launch.desktop"] != null }
            val instance = assertNotNull(coordinator.toggle())
            coordinator.start(instance, app)
            assertTrue(coordinator.states[instance] is ShellLaunchPhase.Launching)

            desktop("launch.desktop", "Name=Launch Updated", "Exec=true")
            await("catalog refreshed") { repo.snapshot.byId["launch.desktop"]?.name == "Launch Updated" }
            assertTrue(
                coordinator.states[instance] is ShellLaunchPhase.Launching,
                "cache refreshes must not reset a launch session",
            )
        } finally {
            repo.close()
            launchGate.complete(Result.success(Unit))
            coordinatorScope.cancel()
            scope.cancel()
        }
    }
}

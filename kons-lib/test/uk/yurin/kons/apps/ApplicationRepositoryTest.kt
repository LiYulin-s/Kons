package uk.yurin.kons.apps

import androidx.compose.ui.graphics.toPixelMap
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ApplicationRepositoryTest {
    @TempDir
    lateinit var tmp: Path

    private val dataHome get() = tmp.resolve("data")
    private val systemData get() = tmp.resolve("system")
    private val configHome get() = tmp.resolve("config")
    private val pinFile get() = configHome.resolve("kons/pinned-apps")

    private fun xdg(): XdgDirs = XdgDirs(
        mapOf(
            "HOME" to tmp.resolve("home").toString(),
            "XDG_DATA_HOME" to dataHome.toString(),
            "XDG_DATA_DIRS" to systemData.toString(),
            "XDG_CONFIG_HOME" to configHome.toString(),
            "PATH" to "",
            "LC_ALL" to "C",
        ),
    )

    private fun watchPaths(): ApplicationWatchPaths = ApplicationWatchPaths(
        applicationRoots = listOf(dataHome.resolve("applications"), systemData.resolve("applications")),
        iconRoots = listOf(dataHome.resolve("icons")),
        themeFiles = listOf(configHome.resolve("kdeglobals")),
    ).normalized()

    private fun desktop(root: Path, relative: String, vararg body: String) {
        val file = root.resolve("applications").resolve(relative)
        file.parent.createDirectories()
        file.writeText((listOf("[Desktop Entry]", "Type=Application") + body).joinToString("\n"))
    }

    private fun svg(color: String): String =
        """<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32"><rect width="32" height="32" fill="$color"/></svg>"""

    private fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { walk ->
            walk.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun loadPins(): List<String>? =
        if (Files.isRegularFile(pinFile)) Files.readAllLines(pinFile).filter { it.isNotEmpty() } else null

    private fun savePins(ids: List<String>) {
        pinFile.parent.createDirectories()
        pinFile.writeText(ids.joinToString(separator = "\n", postfix = "\n"))
    }

    private fun repository(
        scope: CoroutineScope,
        scans: AtomicInteger? = null,
        scannerOverride: (() -> List<DesktopApp>)? = null,
    ): ApplicationRepository {
        val dirs = xdg()
        val real = DesktopAppScanner(dirs, desktops = listOf("Kons"))
        return ApplicationRepository(
            parentScope = scope,
            scanner = scannerOverride ?: {
                scans?.incrementAndGet()
                real.scan()
            },
            defaultPins = { emptyList() },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = watchPaths(),
            loadPins = ::loadPins,
            savePins = ::savePins,
            metadataLookup = real::lookupMetadata,
        )
    }

    private suspend fun await(label: String, timeoutMillis: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (true) {
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
            delay(20)
        }
    }

    private suspend fun awaitMetadata(repo: ApplicationRepository, id: String, name: String?) {
        withTimeout(15_000) {
            while (repo.lookupMetadata(listOf(id))[id]?.name != name) delay(20)
        }
    }

    @Test
    fun targetedMetadataUsesSnapshotForLauncherAppsAndRetainsRequestedKeys() = runBlocking {
        desktop(dataHome, "visible.desktop", "Name=Visible", "Exec=true", "Icon=visible")
        desktop(dataHome, "no-display.desktop", "Name=No display", "Exec=true", "NoDisplay=true")
        desktop(dataHome, "dbus.desktop", "Name=D-Bus only", "DBusActivatable=true")
        val dirs = xdg()
        val scanner = DesktopAppScanner(dirs, desktops = listOf("Kons"))
        val targeted = ConcurrentLinkedQueue<List<String>>()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = ApplicationRepository(
            parentScope = scope,
            scanner = scanner::scan,
            defaultPins = { emptyList() },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = watchPaths(),
            metadataLookup = { ids -> targeted.add(ids); scanner.lookupMetadata(ids) },
        )
        try {
            val result = repo.lookupMetadata(listOf("visible", "visible.desktop", "no-display", "dbus.desktop", "unknown"))
            assertEquals(setOf("visible", "visible.desktop", "no-display", "dbus.desktop"), result.keys)
            assertEquals(DesktopApplicationMetadata("visible.desktop", "Visible", "visible"), result["visible"])
            assertEquals("No display", result["no-display"]?.name)
            assertEquals("D-Bus only", result["dbus.desktop"]?.name)
            assertEquals(listOf(listOf("no-display", "dbus.desktop", "unknown")), targeted.toList())
            assertEquals(listOf("visible.desktop"), repo.snapshot.apps.map { it.id })
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun directoryRefreshInvalidatesNominatedMetadataIncludingHiddenTombstonesAndNestedIds() = runBlocking {
        desktop(systemData, "handler.desktop", "Name=System handler", "DBusActivatable=true")
        desktop(dataHome, "handler.desktop", "Name=Before", "DBusActivatable=true", "NoDisplay=true")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope)
        try {
            assertEquals("Before", repo.lookupMetadata(listOf("handler"))["handler"]?.name)
            assertTrue(repo.snapshot.apps.isEmpty(), "targeted metadata must not add an empty-Exec launcher app")
            assertTrue(repo.lookupMetadata(listOf("new-dir-literal-name")).isEmpty())

            desktop(dataHome, "handler.desktop", "Name=After", "DBusActivatable=true", "NoDisplay=true")
            awaitMetadata(repo, "handler", "After")
            desktop(dataHome, "new-dir/literal-name.desktop", "Name=New nested", "DBusActivatable=true")
            awaitMetadata(repo, "new-dir-literal-name", "New nested")
            desktop(dataHome, "handler.desktop", "Hidden=true")
            awaitMetadata(repo, "handler", null)
            assertTrue(repo.lookupMetadata(listOf("handler.desktop")).isEmpty(), "a tombstone also masks exact-ID queries")
            Files.delete(dataHome.resolve("applications/handler.desktop"))
            awaitMetadata(repo, "handler", "System handler")
            Files.delete(dataHome.resolve("applications/new-dir/literal-name.desktop"))
            awaitMetadata(repo, "new-dir-literal-name", null)
            assertTrue(repo.snapshot.apps.isEmpty())
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun injectedDefaultsAndPinCommandsWorkWithoutPersistenceCallbacks() = runBlocking {
        desktop(dataHome, "a.desktop", "Name=A", "Exec=true")
        desktop(dataHome, "b.desktop", "Name=B", "Exec=true")
        val defaults = AtomicInteger()
        val installedIds = CompletableDeferred<Set<String>>()
        val dirs = xdg()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = ApplicationRepository(
            parentScope = scope,
            scanner = DesktopAppScanner(dirs, desktops = listOf("Kons"))::scan,
            defaultPins = { ids ->
                defaults.incrementAndGet()
                installedIds.complete(ids.toSet())
                listOf("b.desktop")
            },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = watchPaths(),
        )
        try {
            repo.start()
            await("injected default pins") { repo.snapshot.pinnedIds == listOf("b.desktop") }
            assertEquals(setOf("a.desktop", "b.desktop"), installedIds.await())

            repo.pin("a.desktop")
            repo.movePinned("a.desktop", -1)
            repo.unpin("b.desktop")
            await("in-memory pin commands") { repo.snapshot.pinnedIds == listOf("a.desktop") }
            desktop(dataHome, "a.desktop", "Name=Updated", "Exec=true")
            await("refreshed metadata") { repo.snapshot.byId["a.desktop"]?.name == "Updated" }

            assertEquals(1, defaults.get(), "metadata refreshes must not reapply the injected pin policy")
            assertEquals(listOf("a.desktop"), repo.snapshot.pinnedApps.map { it.id })
            assertFalse(Files.exists(pinFile), "in-memory mode must not create a pin file")
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun savedEmptyPinsTakePrecedenceOverDefaultsWithoutAnImplicitWrite() = runBlocking {
        desktop(dataHome, "a.desktop", "Name=A", "Exec=true")
        savePins(emptyList())
        val savedContents = Files.readString(pinFile)
        val defaults = AtomicInteger()
        val saves = AtomicInteger()
        val dirs = xdg()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = ApplicationRepository(
            parentScope = scope,
            scanner = DesktopAppScanner(dirs, desktops = listOf("Kons"))::scan,
            defaultPins = {
                defaults.incrementAndGet()
                listOf("a.desktop")
            },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = watchPaths(),
            loadPins = ::loadPins,
            savePins = {
                saves.incrementAndGet()
                savePins(it)
            },
        )
        try {
            repo.start()
            await("catalog with saved empty pins") { repo.snapshot.byId["a.desktop"] != null }
            assertTrue(repo.snapshot.pinnedIds.isEmpty())
            assertEquals(0, defaults.get(), "an explicitly empty saved list is not a missing preference")
            assertEquals(0, saves.get(), "loading pins must not rewrite their persistence")
            assertEquals(savedContents, Files.readString(pinFile))
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun failedPinSavesKeepLastGoodPinsAndQueuedCommandsRecoverInOrder() = runBlocking {
        desktop(dataHome, "a.desktop", "Name=A", "Exec=true")
        desktop(dataHome, "b.desktop", "Name=B", "Exec=true")
        val failing = AtomicBoolean(true)
        val attempts = ConcurrentLinkedQueue<List<String>>()
        val dirs = xdg()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = ApplicationRepository(
            parentScope = scope,
            scanner = DesktopAppScanner(dirs, desktops = listOf("Kons"))::scan,
            defaultPins = { emptyList() },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = watchPaths(),
            loadPins = { emptyList() },
            savePins = { ids ->
                attempts.add(ids)
                if (failing.get()) throw IOException("pin write boom")
                savePins(ids)
            },
        )
        try {
            repo.start()
            await("catalog") { repo.snapshot.byId.size == 2 }
            repo.pin("a.desktop")
            await("pin save error") {
                repo.snapshot.errorMessage == "Pinned apps could not be saved: pin write boom"
            }
            assertTrue(repo.snapshot.pinnedIds.isEmpty(), "a failed save must not publish unsaved pins")

            failing.set(false)
            repo.pin("a.desktop")
            await("pin save recovery") { repo.snapshot.pinnedIds == listOf("a.desktop") }
            assertNull(repo.snapshot.errorMessage)
            repo.pin("b.desktop")
            repo.movePinned("b.desktop", -1)
            repo.unpin("a.desktop")
            await("queued pin commands") { repo.snapshot.pinnedIds == listOf("b.desktop") }
            assertEquals(listOf("b.desktop"), loadPins())
            assertEquals(
                listOf(
                    listOf("a.desktop"),
                    listOf("a.desktop"),
                    listOf("a.desktop", "b.desktop"),
                    listOf("b.desktop", "a.desktop"),
                    listOf("b.desktop"),
                ),
                attempts.toList(),
                "pin saves must follow the serialized command order, including a failed attempt",
            )
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun loadsOnceAndReusesTheSnapshotAcrossLauncherOpens() = runBlocking {
        desktop(dataHome, "editor.desktop", "Name=Editor", "Exec=true")
        val scans = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope, scans)
        try {
            repo.start()
            await("first scan") { repo.snapshot.byId["editor.desktop"]?.name == "Editor" }
            val scansAfterLoad = scans.get()
            assertTrue(scansAfterLoad >= 1)
            repeat(3) {
                assertTrue(repo.snapshot.byId.containsKey("editor.desktop"))
                assertNotNull(repo.snapshot.iconLoader)
            }
            delay(700)
            assertEquals(scansAfterLoad, scans.get(), "reading the launcher must not rescan")
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun successfullyEmptyCatalogIsCachedToo() = runBlocking {
        val scans = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope, scans)
        try {
            repo.start()
            await("first empty scan") { scans.get() >= 1 }
            delay(500)
            assertEquals(1, scans.get(), "a successful empty catalog must not rescan")
            assertTrue(repo.snapshot.apps.isEmpty())
            assertNull(repo.snapshot.errorMessage)
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun watchedFilesUpdateMetadataHiddenOverridesAndRootRecreation() = runBlocking {
        desktop(dataHome, "alpha.desktop", "Name=Alpha", "Exec=true")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope)
        try {
            repo.start()
            await("initial metadata") { repo.snapshot.byId["alpha.desktop"]?.name == "Alpha" }

            desktop(dataHome, "alpha.desktop", "Name=Renamed", "Exec=alpha --new")
            await("modified name and exec") {
                repo.snapshot.byId["alpha.desktop"]?.let { it.name == "Renamed" && it.exec == "alpha --new" } == true
            }

            desktop(dataHome, "sub/beta.desktop", "Name=Beta", "Exec=true")
            await("new subdirectory") { repo.snapshot.byId["sub-beta.desktop"]?.name == "Beta" }

            desktop(dataHome, "sub/beta.desktop", "Name=Beta", "Exec=true", "Hidden=true")
            await("hidden removes the id") { repo.snapshot.byId["sub-beta.desktop"] == null }

            desktop(systemData, "org.example.Tool.desktop", "Name=System Tool", "Exec=true")
            await("system entry") { repo.snapshot.byId["org.example.Tool.desktop"]?.name == "System Tool" }
            desktop(dataHome, "org.example.Tool.desktop", "Name=Hidden Tool", "Exec=true", "Hidden=true")
            await("user hidden masks the system entry") { repo.snapshot.byId["org.example.Tool.desktop"] == null }

            deleteRecursively(dataHome.resolve("applications"))
            await("removing the user root reveals the system entry") {
                repo.snapshot.byId["org.example.Tool.desktop"]?.name == "System Tool"
            }

            desktop(dataHome, "gamma.desktop", "Name=Gamma", "Exec=true")
            await("recreating the root adds new entries") { repo.snapshot.byId["gamma.desktop"] != null }
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun overlappingInvalidationsRunOneScanAtATimeAndKeepTheLatestState() = runBlocking {
        desktop(dataHome, "a.desktop", "Name=A", "Exec=true")
        val gate = CountDownLatch(1)
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val scans = AtomicInteger()
        val dirs = xdg()
        val real = DesktopAppScanner(dirs, desktops = listOf("Kons"))
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = ApplicationRepository(
            parentScope = scope,
            scanner = {
                scans.incrementAndGet()
                val now = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(now) { left, right -> maxOf(left, right) }
                try {
                    gate.await(10, TimeUnit.SECONDS)
                    real.scan()
                } finally {
                    inFlight.decrementAndGet()
                }
            },
            defaultPins = { emptyList() },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = watchPaths(),
            loadPins = ::loadPins,
            savePins = ::savePins,
        )
        try {
            repo.start()
            await("first scan started") { scans.get() >= 1 }
            desktop(dataHome, "b.desktop", "Name=B", "Exec=true")
            delay(400)
            gate.countDown()
            await("latest state") {
                repo.snapshot.byId["a.desktop"] != null && repo.snapshot.byId["b.desktop"] != null
            }
            assertEquals(1, maxInFlight.get(), "scans must never overlap")
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun iconChangesRefreshTheSharedGenerationWithoutRescanningMetadata() = runBlocking {
        dataHome.resolve("icons").createDirectories()
        val icon = dataHome.resolve("icons/accent.svg")
        icon.writeText(svg("#FF0000"))
        desktop(dataHome, "paint.desktop", "Name=Paint", "Exec=true", "Icon=accent")

        val absolute = tmp.resolve("outside/logo.svg")
        absolute.parent.createDirectories()
        absolute.writeText(svg("#0000FF"))
        desktop(dataHome, "logo.desktop", "Name=Logo", "Exec=true", "Icon=$absolute")

        val scans = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope, scans)
        try {
            repo.start()
            await("apps loaded") { repo.snapshot.byId["paint.desktop"] != null && repo.snapshot.byId["logo.desktop"] != null }
            val scansAfterLoad = scans.get()

            val firstLoader = assertNotNull(repo.snapshot.iconLoader)
            val firstPixels = assertNotNull(firstLoader.load("accent", 32)).toPixelMap()
            assertTrue(firstPixels[16, 16].red > 0.9f, "relative XDG icon starts red")

            icon.writeText(svg("#00FF00"))
            await("relative icon generation") { repo.snapshot.iconLoader !== firstLoader }
            val secondLoader = assertNotNull(repo.snapshot.iconLoader)
            val secondPixels = assertNotNull(secondLoader.load("accent", 32)).toPixelMap()
            assertTrue(secondPixels[16, 16].green > 0.9f, "replacing the SVG changes the rasterized icon")

            val absolutePixels = assertNotNull(secondLoader.load(absolute.toString(), 32)).toPixelMap()
            assertTrue(absolutePixels[16, 16].blue > 0.9f)
            absolute.writeText(svg("#FFFF00"))
            await("absolute icon generation") { repo.snapshot.iconLoader !== secondLoader }
            val thirdLoader = assertNotNull(repo.snapshot.iconLoader)
            val updatedAbsolute = assertNotNull(thirdLoader.load(absolute.toString(), 32)).toPixelMap()
            assertTrue(updatedAbsolute[16, 16].red > 0.9f && updatedAbsolute[16, 16].green > 0.9f)

            assertEquals(scansAfterLoad, scans.get(), "icon-only changes must not rescan metadata")
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun missingAndCorruptIconsRecoverWhenTheirFilesAreWritten() = runBlocking {
        val missing = tmp.resolve("late/missing.svg")
        desktop(dataHome, "late.desktop", "Name=Late", "Exec=true", "Icon=$missing")

        val corrupt = tmp.resolve("broken/repair.svg")
        corrupt.parent.createDirectories()
        corrupt.writeText("not an image")
        desktop(dataHome, "repair.desktop", "Name=Repair", "Exec=true", "Icon=$corrupt")

        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope)
        try {
            repo.start()
            await("entries loaded") {
                repo.snapshot.byId["late.desktop"] != null && repo.snapshot.byId["repair.desktop"] != null
            }
            val initialLoader = assertNotNull(repo.snapshot.iconLoader)
            assertNull(initialLoader.load(missing.toString(), 32))
            assertNull(initialLoader.load(corrupt.toString(), 32))

            // The missing file's parent did not exist; create it, let registration
            // settle, then create the icon itself.
            missing.parent.createDirectories()
            delay(500)
            missing.writeText(svg("#00FFFF"))
            await("missing icon appears") { repo.snapshot.iconLoader !== initialLoader }
            val repairedLoader = assertNotNull(repo.snapshot.iconLoader)
            assertNotNull(repairedLoader.load(missing.toString(), 32))

            corrupt.writeText(svg("#FF00FF"))
            await("corrupt icon repaired") { repo.snapshot.iconLoader !== repairedLoader }
            val repairedAgain = assertNotNull(repo.snapshot.iconLoader)
            assertNotNull(repairedAgain.load(corrupt.toString(), 32))
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun pinCommandsPersistInOrderAndSurviveReinstallation() = runBlocking {
        desktop(dataHome, "a.desktop", "Name=A", "Exec=true")
        desktop(dataHome, "b.desktop", "Name=B", "Exec=true")
        desktop(dataHome, "c.desktop", "Name=C", "Exec=true")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope)
        try {
            repo.start()
            await("apps loaded") { repo.snapshot.byId.size == 3 }

            repo.pin("a.desktop")
            await("first pin") { repo.snapshot.pinnedIds == listOf("a.desktop") }
            repo.pin("a.desktop")
            delay(200)
            assertEquals(listOf("a.desktop"), repo.snapshot.pinnedIds, "pin is idempotent")

            repo.pin("b.desktop")
            await("second pin") { repo.snapshot.pinnedIds == listOf("a.desktop", "b.desktop") }
            repo.movePinned("b.desktop", -1)
            await("reordered pins") { repo.snapshot.pinnedIds == listOf("b.desktop", "a.desktop") }
            assertEquals(listOf("b.desktop", "a.desktop"), loadPins())

            repo.unpin("a.desktop")
            repo.unpin("a.desktop")
            await("idempotent unpin") { repo.snapshot.pinnedIds == listOf("b.desktop") }
            delay(150)
            assertEquals(listOf("b.desktop"), loadPins())

            Files.delete(dataHome.resolve("applications/b.desktop"))
            await("uninstalled pin leaves the visible list") {
                repo.snapshot.apps.none { it.id == "b.desktop" } &&
                    repo.snapshot.pinnedIds == listOf("b.desktop") &&
                    repo.snapshot.pinnedApps.isEmpty()
            }

            desktop(dataHome, "b.desktop", "Name=B", "Exec=true")
            await("reinstalled pin returns in place") {
                repo.snapshot.pinnedApps.map { it.id } == listOf("b.desktop")
            }

            repo.close()
            val reloaded = repository(scope)
            try {
                reloaded.start()
                await("pins reloaded through the injected callbacks") {
                    reloaded.snapshot.pinnedIds == listOf("b.desktop") &&
                        reloaded.snapshot.pinnedApps.map { it.id } == listOf("b.desktop")
                }
            } finally {
                reloaded.close()
            }
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun scannerFailureKeepsTheLastGoodSnapshotAndRecovers() = runBlocking {
        desktop(dataHome, "stable.desktop", "Name=Stable", "Exec=true")
        val failing = AtomicBoolean(false)
        val dirs = xdg()
        val real = DesktopAppScanner(dirs, desktops = listOf("Kons"))
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = ApplicationRepository(
            parentScope = scope,
            scanner = {
                if (failing.get()) throw IOException("scanner boom")
                real.scan()
            },
            defaultPins = { emptyList() },
            iconLoaderFactory = { createAppIconLoader(IconThemeResolver(dirs)) },
            watchPaths = watchPaths(),
            loadPins = ::loadPins,
            savePins = ::savePins,
        )
        try {
            repo.start()
            await("initial snapshot") { repo.snapshot.byId["stable.desktop"]?.name == "Stable" }

            failing.set(true)
            desktop(dataHome, "stable.desktop", "Name=Broken", "Exec=true")
            await("refresh error") {
                repo.snapshot.errorMessage?.contains("Application refresh failed") == true
            }
            assertEquals("Stable", repo.snapshot.byId["stable.desktop"]?.name, "last good metadata is retained")

            failing.set(false)
            desktop(dataHome, "recovered.desktop", "Name=Recovered", "Exec=true")
            await("recovered snapshot") {
                repo.snapshot.byId["recovered.desktop"] != null &&
                    repo.snapshot.byId["stable.desktop"]?.name == "Broken"
            }
            assertNull(repo.snapshot.errorMessage)
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun removingEveryEntryPublishesAnEmptyCatalogInsteadOfAFailure() = runBlocking {
        desktop(dataHome, "only.desktop", "Name=Only", "Exec=true")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope)
        try {
            repo.start()
            await("initial") { repo.snapshot.byId["only.desktop"] != null }
            Files.delete(dataHome.resolve("applications/only.desktop"))
            await("empty catalog") { repo.snapshot.apps.isEmpty() }
            assertNull(repo.snapshot.errorMessage)
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun closeStopsWatchingAndPublication() = runBlocking {
        desktop(dataHome, "a.desktop", "Name=A", "Exec=true")
        val scans = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope, scans)
        try {
            repo.start()
            await("initial") { repo.snapshot.byId["a.desktop"] != null }
            val before = repo.snapshot
            val scansBefore = scans.get()
            repo.close()
            desktop(dataHome, "b.desktop", "Name=B", "Exec=true")
            delay(700)
            assertEquals(scansBefore, scans.get(), "closed repositories must not rescan")
            assertEquals(before, repo.snapshot, "closed repositories must not publish")
        } finally {
            repo.close()
            scope.cancel()
        }
    }

    @Test
    fun watcherBlockingRunTerminatesWhenClosed() {
        val paths = ApplicationWatchPaths(
            applicationRoots = listOf(dataHome.resolve("applications")),
            iconRoots = listOf(dataHome.resolve("icons")),
            themeFiles = emptyList(),
        )
        val watcher = ApplicationDirectoryWatcher(paths, onInvalidate = {}, onError = {})
        watcher.registerInitialDirectories()
        val thread = Thread({ watcher.run() }, "kons-watcher-test")
        thread.start()
        Thread.sleep(150)
        watcher.close()
        thread.join(5_000)
        assertFalse(thread.isAlive, "closing the watcher must unblock take()")
    }

    @Test
    fun closeIsIdempotentAndNeverCancelsTheParentScope() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope)
        try {
            repo.start()
            repo.close()
            repo.close()
            assertTrue(scope.isActive, "a repository owns only its child job")
            val probe = CompletableDeferred<Unit>()
            scope.launch { probe.complete(Unit) }
            withTimeout(5_000) { probe.await() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingTheParentStopsWatchingWithoutAnExplicitClose() = runBlocking {
        desktop(dataHome, "a.desktop", "Name=A", "Exec=true")
        val scans = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val repo = repository(scope, scans)
        try {
            repo.start()
            await("initial") { repo.snapshot.byId["a.desktop"] != null }
            val scansBefore = scans.get()
            scope.cancel()
            delay(300)
            desktop(dataHome, "b.desktop", "Name=B", "Exec=true")
            delay(900)
            assertEquals(scansBefore, scans.get(), "a cancelled parent stops the watcher")
            assertEquals(1, repo.snapshot.apps.size)
        } finally {
            repo.close()
            scope.cancel()
        }
    }

}

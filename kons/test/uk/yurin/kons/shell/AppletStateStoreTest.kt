package uk.yurin.kons.shell

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.jupiter.api.io.TempDir

class AppletStateStoreTest {
    @TempDir
    lateinit var tmp: Path

    private fun store() = AppletStateStore(file = tmp.resolve("applets.preferences_pb").toFile())

    private val json = Json {
        classDiscriminator = "class"
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Test
    fun persistedThemeLandsUnderItsClassName() = runBlocking {
        val store = store()
        val theme = Applet.Theme(darkTheme = false, wallpaperKind = WallpaperKind.Ember)
        store.persist(theme)
        val loaded = awaitLoaded(store, theme)
        assertEquals(listOf(theme), loaded)

        val raw = assertNotNull(store.raw("applet.uk.yurin.kons.shell.Applet.Theme"))
        assertTrue(raw.contains("\"class\":\"uk.yurin.kons.shell.Applet.Theme\""), raw)
        assertTrue(raw.contains("\"wallpaperKind\":\"Ember\""), raw)
    }

    @Test
    fun launcherPlaceholdersAreNeverWritten() = runBlocking {
        val store = store()
        store.persist(Applet.Launcher(appId = "org.kde.konsole.desktop", appName = "Konsole"))
        assertTrue(store.load().isEmpty())
        assertNull(store.raw("applet.uk.yurin.kons.shell.Applet.Launcher"))
    }

    @Test
    fun unknownClassesAndBadPayloadsDecodeToNull() {
        val serializer = serializer<Applet>()
        assertNull(decodeAppletState(null, json, serializer))
        assertNull(decodeAppletState("""{"class":"x.Nope","app":"nope"}""", json, serializer))
        assertNull(decodeAppletState("""{"class":"uk.yurin.kons.shell.Applet.Theme","darkTheme":"nope"}""", json, serializer))
        assertEquals(
            Applet.Theme(darkTheme = false),
            decodeAppletState("""{"class":"uk.yurin.kons.shell.Applet.Theme","darkTheme":false}""", json, serializer),
        )
    }

    /** DataStore writes are launched, so poll until the value is visible. */
    private suspend fun awaitLoaded(store: AppletStateStore, expected: Applet): List<Applet> {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (true) {
            val loaded = store.load()
            if (loaded.contains(expected)) return loaded
            check(System.nanoTime() < deadline) { "Persisted applet never appeared: $loaded" }
            Thread.sleep(10)
        }
    }
}

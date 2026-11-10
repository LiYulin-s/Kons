package uk.yurin.kons.shell

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.shell.applications.PinnedAppStore

class PinnedAppStoreTest {
    @TempDir
    lateinit var tmp: Path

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

    @Test
    fun pinStoreLivesUnderTheShellConfigDirectory() {
        val old = System.getProperty("user.home")
        try {
            System.setProperty("user.home", tmp.toString())
            val store = PinnedAppStore(XdgDirs(mapOf("HOME" to tmp.toString())))
            store.save(listOf("x.desktop"))
            assertEquals(
                listOf("x.desktop"),
                PinnedAppStore(tmp.resolve(".config/kons/pinned-apps")).load(),
            )
        } finally {
            System.setProperty("user.home", old)
        }
    }
}

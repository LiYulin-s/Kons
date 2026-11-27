package uk.yurin.kons.extra.launcher

import java.nio.file.Path
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import uk.yurin.kons.apps.DesktopApp

class CompactLauncherTest {
    @Test
    fun fuzzyRanksPrefixAheadOfSubstringAndSubsequence() {
        val apps = listOf(
            app("a.desktop", "File Transfer", null),
            app("b.desktop", "Firefox", "Web browser"),
            app("c.desktop", "My Firefox Profile", null),
        )
        val ranked = rankApps(apps, "fire", maxResults = 8)
        assertEquals(listOf("Firefox", "My Firefox Profile", "File Transfer"), ranked.map { it.name })

        val subseq = rankApps(apps, "ftr", maxResults = 8)
        assertEquals(listOf("File Transfer"), subseq.map { it.name })
    }

    private fun app(id: String, name: String, comment: String?): DesktopApp = DesktopApp(
        id = id,
        name = name,
        genericName = null,
        comment = comment,
        icon = null,
        exec = name.lowercase(),
        workingDirectory = null,
        terminal = false,
        keywords = emptyList(),
        categories = emptyList(),
        source = Path.of("/usr/share/applications/$id"),
    )
}

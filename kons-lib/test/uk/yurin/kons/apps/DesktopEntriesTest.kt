package uk.yurin.kons.apps

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopEntriesTest {
    @TempDir
    lateinit var tmp: Path

    private fun app(exec: String, icon: String? = "editor", name: String = "Editor") = DesktopApp(
        id = "editor.desktop", name = name, genericName = null, comment = null, icon = icon, exec = exec,
        workingDirectory = null, terminal = false, keywords = emptyList(), categories = emptyList(),
        source = Path.of("/usr/share/applications/editor.desktop"),
    )

    @Test
    fun onlyTheDesktopEntryGroupIsReadAndNamesAreLocalized() {
        val group = DesktopEntries.parseGroup(
            """
            # comment
            [Desktop Entry]
            Type=Application
            Name=Konsole
            Name[zh_CN]=Konsole 终端
            Name[zh]=终端
            Exec=konsole
            [Desktop Action NewWindow]
            Name=Open New Window
            Exec=konsole --new-window
            """.trimIndent().lines(),
        )
        assertEquals("konsole", group["Exec"])
        val zhCN = DesktopEntries.localeCandidates("zh_CN.UTF-8")
        assertEquals(listOf("zh_CN", "zh"), zhCN)
        assertEquals("Konsole 终端", DesktopEntries.localized(group, "Name", zhCN))
        assertEquals("终端", DesktopEntries.localized(group, "Name", DesktopEntries.localeCandidates("zh_TW")))
        assertEquals("Konsole", DesktopEntries.localized(group, "Name", DesktopEntries.localeCandidates("C")))
        assertEquals(
            listOf("sr_YU@Latn", "sr_YU", "sr@Latn", "sr"),
            DesktopEntries.localeCandidates("sr_YU.UTF-8@Latn"),
        )
    }

    @Test
    fun visibilityRulesFollowTheSpec() {
        fun visible(vararg lines: String, executable: Boolean = true) = DesktopEntries.toApp(
            "x.desktop", Path.of("/x.desktop"),
            DesktopEntries.parseGroup(listOf("[Desktop Entry]", "Type=Application", "Name=X", "Exec=x") + lines),
            emptyList(), listOf("Kons"), { executable },
        ) != null
        assertEquals(true, visible())
        assertEquals(false, visible("NoDisplay=true"))
        assertEquals(false, visible("Hidden=true"))
        assertEquals(false, visible("OnlyShowIn=KDE;GNOME;"))
        assertEquals(true, visible("OnlyShowIn=KDE;Kons;"))
        assertEquals(false, visible("NotShowIn=Kons;"))
        assertEquals(false, visible("TryExec=missing-binary", executable = false))
        assertNull(
            DesktopEntries.toApp(
                "l.desktop", Path.of("/l.desktop"),
                DesktopEntries.parseGroup(listOf("[Desktop Entry]", "Type=Link", "Name=L", "URL=https://x")),
                emptyList(), listOf("Kons"), { true },
            ),
        )
    }

    @Test
    fun execQuotingEscapesAndFieldCodes() {
        assertEquals(listOf("sh", "-c", "echo \"hi\" \$HOME"), DesktopEntries.tokenizeExec("sh -c \"echo \\\"hi\\\" \\\$HOME\""))
        // The `\\` string escape is applied before quoting: `\\\\` in the file is one backslash in the arg.
        assertEquals(listOf("a\\b"), DesktopEntries.tokenizeExec(DesktopEntries.unescape("\"a\\\\\\\\b\"")))
        assertEquals(listOf("prog", "with space"), DesktopEntries.tokenizeExec("prog  \"with space\" "))

        val expanded = DesktopEntries.expandFieldCodes(
            DesktopEntries.tokenizeExec("editor %U --name=%c %i %k 100%% %f"),
            app("unused"),
        )
        assertEquals(
            listOf("editor", "--name=Editor", "--icon", "editor", "/usr/share/applications/editor.desktop", "100%"),
            expanded,
        )
        // %i without an Icon key expands to nothing.
        assertEquals(listOf("editor"), DesktopEntries.expandFieldCodes(listOf("editor", "%i"), app("unused", icon = null)))
    }

    @Test
    fun listValuesAndStringEscapes() {
        assertEquals(listOf("a;b", "c"), DesktopEntries.splitList("a\\;b;c;"))
        assertEquals("tab\there\nline \\", DesktopEntries.unescape("tab\\there\\nline\\s\\\\"))
    }

    private fun entry(dir: Path, relative: String, vararg lines: String) {
        val file = dir.resolve("applications").resolve(relative)
        file.parent.createDirectories()
        file.writeText((listOf("[Desktop Entry]", "Type=Application") + lines).joinToString("\n"))
    }

    @Test
    fun scannerUsesDesktopFileIdsWithUserPrecedence() {
        val home = tmp.resolve("home")
        val user = home.resolve(".local/share")
        val system = tmp.resolve("system")
        entry(system, "org.example.Editor.desktop", "Name=System Editor", "Exec=editor")
        entry(user, "org.example.Editor.desktop", "Name=My Editor", "Exec=editor --mine")
        entry(system, "kde/konsole.desktop", "Name=Konsole", "Exec=konsole")
        entry(system, "gone.desktop", "Name=Gone", "Exec=gone")
        entry(user, "gone.desktop", "Name=Gone", "Exec=gone", "Hidden=true")
        Files.createDirectories(tmp.resolve("bin"))
        val dirs = XdgDirs(mapOf("HOME" to home.toString(), "XDG_DATA_DIRS" to system.toString(), "PATH" to tmp.resolve("bin").toString()))

        val apps = DesktopAppScanner(dirs, desktops = listOf("Kons")).scan()
        assertEquals(listOf("Konsole", "My Editor"), apps.map { it.name })
        assertEquals("kde-konsole.desktop", apps.first().id)
        assertEquals("editor --mine", apps.last().exec)
    }

    @Test
    fun searchRanksPrefixThenSubstringThenKeywords() {
        fun named(name: String, keywords: List<String> = emptyList()) =
            app("x", name = name).copy(id = "$name.desktop", keywords = keywords)
        val apps = listOf(named("Kate"), named("Konsole", listOf("terminal")), named("Spectacle"), named("Kalendar"))
        assertEquals(listOf("Kate", "Kalendar"), apps.search("ka").map { it.name })
        assertEquals(listOf("Spectacle"), apps.search("tac").map { it.name })
        assertEquals(listOf("Konsole"), apps.search("TERM").map { it.name })
        assertEquals(apps, apps.search("  "))
    }
}

package uk.yurin.kons.shell.applications

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import uk.yurin.kons.apps.XdgDirs

/**
 * Pinned desktop file IDs, one per line in `$XDG_CONFIG_HOME/kons/pinned-apps`.
 * Without a file, the first installed of a few common apps are pinned.
 */
internal class PinnedAppStore(private val file: Path) {
    constructor(dirs: XdgDirs = XdgDirs()) : this(dirs.configHome.resolve("kons/pinned-apps"))

    /** Saved pins, or null when nothing was ever saved. */
    fun load(): List<String>? {
        if (!file.isRegularFile()) return null
        return runCatching { file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }.distinct() }
            .getOrNull()
    }

    fun save(ids: List<String>) {
        file.parent?.createDirectories()
        file.writeText(ids.joinToString(separator = "\n", postfix = "\n"))
    }

    companion object {
        private val DefaultCandidates = listOf(
            listOf("firefox.desktop", "org.mozilla.firefox.desktop", "chromium.desktop", "google-chrome.desktop"),
            listOf("org.kde.konsole.desktop", "foot.desktop", "kitty.desktop", "org.gnome.Console.desktop", "Alacritty.desktop"),
            listOf("org.kde.dolphin.desktop", "org.gnome.Nautilus.desktop", "thunar.desktop"),
            listOf("org.kde.kate.desktop", "org.gnome.TextEditor.desktop", "code.desktop"),
            listOf("mpv.desktop", "vlc.desktop"),
        )

        /** One installed app per role (browser, terminal, files, editor, player). */
        fun defaults(installed: Collection<String>): List<String> =
            DefaultCandidates.mapNotNull { role -> role.firstOrNull { it in installed } }
    }
}

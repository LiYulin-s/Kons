package uk.yurin.kons.lyrics.host

import uk.yurin.kons.scope.MediaPlayerSummary

/**
 * Default player tokens allowed to auto-fetch and display lyrics.
 */
val DefaultLyricsWhitelist: Set<String> = setOf(
    "spotify",
    "music.youtube",
    "youtube-music",
    "strawberry",
    "clementine",
    "amberol",
    "elisa",
    "lollypop",
    "rhythmbox",
    "ncspot",
    "spotifyd",
    "mpd",
    "mopidy",
    "feishin",
    "cider",
    "tidal-hifi",
    "netease-cloud-music",
    "yesplaymusic",
    "deadbeef",
    "audacious",
    "g4music",
    "gapless",
    "kew",
    "cmus",
    "musikcube",
)

private val RdnPrefixes = listOf("org.", "com.", "io.", "net.", "app.", "dev.", "me.")
private val GenericRdnSuffixes = setOf("client", "app", "desktop", "player")

fun normalizePlayerToken(raw: String): String {
    var token = raw.trim().lowercase()
    if (token.startsWith("org.mpris.mediaplayer2.")) {
        token = token.removePrefix("org.mpris.mediaplayer2.")
    }
    val instanceIdx = token.indexOf(".instance")
    if (instanceIdx > 0) {
        token = token.substring(0, instanceIdx)
    }
    return token.removeSuffix(".desktop").trim()
}

fun extractPlayerWhitelistKey(player: MediaPlayerSummary): String {
    val desktop = player.desktopEntry?.let(::normalizePlayerToken)?.takeIf { it.isNotEmpty() }
    if (desktop != null) return desktop
    val bus = normalizePlayerToken(player.busName).takeIf { it.isNotEmpty() }
    if (bus != null) return bus
    return normalizePlayerToken(player.identity)
}

fun matchesLyricsWhitelist(
    player: MediaPlayerSummary,
    whitelist: Set<String>,
): Boolean {
    if (whitelist.isEmpty()) return false
    val normalizedWhitelist = whitelist.map(::normalizePlayerToken).filterTo(HashSet()) { it.isNotEmpty() }
    if (normalizedWhitelist.isEmpty()) return false

    val candidates = buildSet {
        normalizePlayerToken(player.busName).takeIf { it.isNotEmpty() }?.let(::add)
        player.desktopEntry?.let(::normalizePlayerToken)?.takeIf { it.isNotEmpty() }?.let { desktop ->
            add(desktop)
            // Extract flatpak/RDN leaf app id such as "lollypop" from "org.gnome.Lollypop",
            // while avoiding two-segment domains like "music.youtube".
            if (RdnPrefixes.any { desktop.startsWith(it) } && desktop.count { it == '.' } >= 2) {
                val leaf = desktop.substringAfterLast('.')
                if (leaf.isNotEmpty() && leaf !in GenericRdnSuffixes) add(leaf)
            }
        }
        normalizePlayerToken(player.identity).takeIf { it.isNotEmpty() }?.let(::add)
    }
    return candidates.any { it in normalizedWhitelist }
}

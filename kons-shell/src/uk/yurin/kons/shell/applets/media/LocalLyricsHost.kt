// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.media

import androidx.compose.runtime.staticCompositionLocalOf
import uk.yurin.kons.lyrics.host.LyricsHost
import uk.yurin.kons.mpris.MediaArtworkLoader

internal val LocalLyricsHost = staticCompositionLocalOf<LyricsHost?> { null }

internal val LocalMediaArtworkLoader = staticCompositionLocalOf<MediaArtworkLoader?> { null }

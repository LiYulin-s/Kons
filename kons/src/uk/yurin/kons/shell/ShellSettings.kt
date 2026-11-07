package uk.yurin.kons.shell

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.materialkolor.PaletteStyle

/** Shell-wide presentation preferences. Nothing here talks to native state. */
@Stable
internal class ShellSettings {
    var darkTheme by mutableStateOf(true)
    var dynamicColor by mutableStateOf(true)
    var paletteStyle by mutableStateOf<PaletteStyle>(PaletteStyle.TonalSpot)
    var wallpaper by mutableStateOf<Wallpaper>(Wallpaper.Aurora)
    var reduceTransparency by mutableStateOf(false)
    var nightLight by mutableStateOf(false)
    var brightness by mutableStateOf(1f) // 0.35..1
}

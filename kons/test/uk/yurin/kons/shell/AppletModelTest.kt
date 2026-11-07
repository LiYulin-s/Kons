package uk.yurin.kons.shell

import com.materialkolor.PaletteStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

class AppletModelTest {
    private val json = Json {
        classDiscriminator = "class"
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Test
    fun brightnessRoundTripsAndKeepsItsClassName() {
        val applet = Applet.Brightness(level = 0.5f, nightLight = true)
        val encoded = json.encodeToString(serializer<Applet>(), applet)
        assertTrue(encoded.contains("\"class\":\"uk.yurin.kons.shell.Applet.Brightness\""), encoded)
        assertEquals(applet, json.decodeFromString(serializer<Applet>(), encoded))
    }

    @Test
    fun settingsRoundTripAndUnknownEnumsFallBack() {
        val settings = SettingsState(
            darkTheme = false,
            dynamicColor = false,
            paletteStyle = PaletteStyle.Vibrant,
            wallpaperKind = WallpaperKind.Ember,
            reduceTransparency = true,
        )
        val encoded = json.encodeToString(SettingsState.serializer(), settings)
        assertEquals(settings, json.decodeFromString(SettingsState.serializer(), encoded))

        val fallback = json.decodeFromString(
            SettingsState.serializer(),
            """{"paletteStyle":"DoesNotExist","wallpaperKind":"Nope"}""",
        )
        assertEquals(PaletteStyle.TonalSpot, fallback.paletteStyle)
        assertEquals(WallpaperKind.Aurora, fallback.wallpaperKind)
    }

    @Test
    fun appletConfigDefaultsToEnabledAndInTopbar() {
        val config = AppletConfig()
        assertTrue(config.enabled)
        assertTrue(config.inTopbar)
        assertEquals(config, json.decodeFromString(AppletConfig.serializer(), json.encodeToString(AppletConfig.serializer(), config)))
        assertEquals(Applet.Brightness(), AppletKind.Brightness.create())
        assertFalse(json.decodeFromString(AppletConfig.serializer(), """{"enabled":false}""").enabled)
    }
}

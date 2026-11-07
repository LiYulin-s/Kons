package uk.yurin.kons.shell

import com.materialkolor.PaletteStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
    fun themeRoundTripsAndKeepsItsClassName() {
        val theme = Applet.Theme(
            darkTheme = false,
            dynamicColor = false,
            paletteStyle = PaletteStyle.Vibrant,
            wallpaperKind = WallpaperKind.Ember,
            reduceTransparency = true,
        )
        val encoded = json.encodeToString(serializer<Applet>(), theme)
        assertTrue(encoded.contains("\"class\":\"uk.yurin.kons.shell.Applet.Theme\""), encoded)
        assertEquals(theme, json.decodeFromString(serializer<Applet>(), encoded))
    }

    @Test
    fun unknownEnumNamesFallBackInsteadOfFailing() {
        val decoded = json.decodeFromString(
            serializer<Applet>(),
            """{"class":"uk.yurin.kons.shell.Applet.Theme","paletteStyle":"DoesNotExist","wallpaperKind":"Nope"}""",
        ) as Applet.Theme
        assertEquals(PaletteStyle.TonalSpot, decoded.paletteStyle)
        assertEquals(WallpaperKind.Aurora, decoded.wallpaperKind)
    }

    @Test
    fun kindsExposeDefaultsAndPersistence() {
        assertEquals(Applet.Theme(), AppletKind.Theme.create())
        assertEquals(Applet.Brightness(), AppletKind.Brightness.create())
        assertEquals(Applet.Apps, AppletKind.Apps.create())
        assertNull(AppletKind.Launcher.create())
        assertTrue(AppletKind.Theme.persisted)
        assertTrue(!AppletKind.Apps.persisted)
        assertTrue(!Applet.Launcher("a", "A").persisted)
    }
}

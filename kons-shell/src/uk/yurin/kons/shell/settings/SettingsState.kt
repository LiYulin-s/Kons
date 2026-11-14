package uk.yurin.kons.shell.settings

import androidx.compose.runtime.Immutable
import com.materialkolor.PaletteStyle
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.launcher.LauncherState

/** Shell appearance settings. Persisted as one value; independent of applets. */
@Immutable
@Serializable
internal data class SettingsState(
    val darkTheme: Boolean = true,
    val dynamicColor: Boolean = true,
    @Serializable(with = PaletteStyleSerializer::class) val paletteStyle: PaletteStyle = PaletteStyle.TonalSpot,
    val wallpaperKind: WallpaperPreferences = WallpaperPreferences(),
    val reduceTransparency: Boolean = false,
    val launcher: LauncherState = LauncherState(),
)

/** `com.materialkolor.PaletteStyle` is a third-party sealed type; store it by name. */
internal object PaletteStyleSerializer : KSerializer<PaletteStyle> {
    override val descriptor = PrimitiveSerialDescriptor("PaletteStyle", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: PaletteStyle) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): PaletteStyle =
        PaletteStyle.fromNameOrNull(decoder.decodeString()) ?: PaletteStyle.TonalSpot
}


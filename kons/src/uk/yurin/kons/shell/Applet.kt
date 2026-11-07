package uk.yurin.kons.shell

import androidx.compose.runtime.Immutable
import com.materialkolor.PaletteStyle
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Placeable applet categories, parallel to [LayoutKind]. Settings do not live here: shell
 * appearance is [SettingsState], while an applet is a widget that can be enabled and shown in the
 * topbar or in a layout slot.
 */
internal enum class AppletKind(val label: String) {
    Brightness("Brightness");

    fun create(): Applet = when (this) {
        Brightness -> Applet.Brightness()
    }
}

/**
 * An applet and its state, shaped like [Layout]: a sealed interface whose nested data class carries
 * its own parameters, so the value *is* the state. Serialized polymorphically with the
 * fully-qualified class name as discriminator (no `@SerialName`), which a future plugin registry
 * needs.
 */
@Immutable
@Serializable
internal sealed interface Applet {
    val label: String
    val kind: AppletKind

    @Serializable
    data class Brightness(val level: Float = 1f, val nightLight: Boolean = false) : Applet {
        override val label get() = "Brightness"
        override val kind get() = AppletKind.Brightness
    }
}

/** Where an applet is allowed to appear; owned by Settings, persisted per kind. */
@Immutable
@Serializable
internal data class AppletConfig(
    /** Disabled applets are removed from the layout and lose their topbar chip. */
    val enabled: Boolean = true,
    /** Show the compact rendering in the topbar. */
    val inTopbar: Boolean = true,
)

/** Shell appearance settings. Persisted as one value; independent of applets. */
@Immutable
@Serializable
internal data class SettingsState(
    val darkTheme: Boolean = true,
    val dynamicColor: Boolean = true,
    @Serializable(with = PaletteStyleSerializer::class) val paletteStyle: PaletteStyle = PaletteStyle.TonalSpot,
    @Serializable(with = WallpaperKindSerializer::class) val wallpaperKind: WallpaperKind = WallpaperKind.Aurora,
    val reduceTransparency: Boolean = false,
)

/** `com.materialkolor.PaletteStyle` is a third-party sealed type; store it by name. */
internal object PaletteStyleSerializer : KSerializer<PaletteStyle> {
    override val descriptor = PrimitiveSerialDescriptor("PaletteStyle", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: PaletteStyle) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): PaletteStyle =
        PaletteStyle.fromNameOrNull(decoder.decodeString()) ?: PaletteStyle.TonalSpot
}

/** Wallpaper presets by name; a preset removed in a future build falls back to Aurora. */
internal object WallpaperKindSerializer : KSerializer<WallpaperKind> {
    override val descriptor = PrimitiveSerialDescriptor("WallpaperKind", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: WallpaperKind) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): WallpaperKind {
        val name = decoder.decodeString()
        return WallpaperKind.entries.firstOrNull { it.name == name } ?: WallpaperKind.Aurora
    }
}

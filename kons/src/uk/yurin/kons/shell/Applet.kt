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
 * Applet categories, parallel to [LayoutKind]: a stable label for UI, [persisted] for storage, and
 * [create] for the default value of a restorable kind.
 */
internal enum class AppletKind(val label: String) {
    Theme("Theme"),
    Brightness("Brightness"),
    Apps("All apps"),
    Launcher("Launching");

    /** Restored/persisted kinds; false for the launcher (per-launch) and the stateless browser. */
    val persisted: Boolean get() = this == Theme || this == Brightness

    /** Default value for a restorable kind; null for [Launcher], which is created per launch. */
    fun create(): Applet? = when (this) {
        Theme -> Applet.Theme()
        Brightness -> Applet.Brightness()
        Apps -> Applet.Apps
        Launcher -> null
    }
}

/**
 * An applet and its state, shaped like [Layout]: a sealed interface whose nested data classes carry
 * their own parameters, so the value *is* the state.
 *
 * Serialized polymorphically with the fully-qualified class name as the type discriminator (no
 * `@SerialName` overrides), which is the identity a future plugin `SerializersModule` needs.
 */
@Immutable
@Serializable
internal sealed interface Applet {
    val label: String
    val kind: AppletKind

    /** Only restore-worthy applets are written to the store. */
    val persisted: Boolean get() = kind.persisted

    @Serializable
    data class Theme(
        val darkTheme: Boolean = true,
        val dynamicColor: Boolean = true,
        @Serializable(with = PaletteStyleSerializer::class) val paletteStyle: PaletteStyle = PaletteStyle.TonalSpot,
        @Serializable(with = WallpaperKindSerializer::class) val wallpaperKind: WallpaperKind = WallpaperKind.Aurora,
        val reduceTransparency: Boolean = false,
    ) : Applet {
        override val label get() = "Theme"
        override val kind get() = AppletKind.Theme
    }

    @Serializable
    data class Brightness(val level: Float = 1f, val nightLight: Boolean = false) : Applet {
        override val label get() = "Brightness"
        override val kind get() = AppletKind.Brightness
    }

    @Serializable
    data object Apps : Applet {
        override val label get() = "All apps"
        override val kind get() = AppletKind.Apps
    }

    /**
     * Ephemeral launcher placeholder: one value per launch, never persisted. It carries the app's
     * identity as strings because `DesktopApp` holds a `Path` and is not serializable.
     */
    @Serializable
    data class Launcher(
        val appId: String,
        val appName: String,
        val icon: String? = null,
        val failure: String? = null,
    ) : Applet {
        override val label get() = appName
        override val kind get() = AppletKind.Launcher
        override val persisted get() = false
    }
}

/** `com.materialkolor.PaletteStyle` is a third-party enum and cannot be annotated; store it by name. */
internal object PaletteStyleSerializer : KSerializer<PaletteStyle> {
    override val descriptor = PrimitiveSerialDescriptor("PaletteStyle", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: PaletteStyle) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): PaletteStyle =
        PaletteStyle.fromNameOrNull(decoder.decodeString()) ?: PaletteStyle.TonalSpot
}

/** Wallpaper presets by name; a preset removed in a future build falls back to [WallpaperKind.Aurora]. */
internal object WallpaperKindSerializer : KSerializer<WallpaperKind> {
    override val descriptor = PrimitiveSerialDescriptor("WallpaperKind", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: WallpaperKind) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): WallpaperKind {
        val name = decoder.decodeString()
        return WallpaperKind.entries.firstOrNull { it.name == name } ?: WallpaperKind.Aurora
    }
}

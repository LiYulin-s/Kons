package uk.yurin.kons.shell.appearance

import androidx.compose.runtime.Immutable
import java.nio.file.Path
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A saved image keeps its preset as the fallback if the image becomes unavailable. */
@Immutable
@Serializable(with = WallpaperPreferencesSerializer::class)
internal data class WallpaperPreferences(
    val preset: WallpaperKind = WallpaperKind.Aurora,
    val imagePath: String? = null,
) {
    val label: String get() = imagePath?.let { runCatching { Path.of(it).fileName.toString() }.getOrDefault(it) } ?: preset.label
}

/** Reads historical preset strings, but every explicit save uses the structured representation. */
internal object WallpaperPreferencesSerializer : KSerializer<WallpaperPreferences> {
    override val descriptor = buildClassSerialDescriptor("WallpaperPreferences") {
        element<String>("preset")
        element<String?>("imagePath")
    }

    override fun serialize(encoder: Encoder, value: WallpaperPreferences) {
        val json = encoder as? JsonEncoder ?: throw SerializationException("Wallpaper preferences require JSON")
        json.encodeJsonElement(buildJsonObject {
            put("preset", value.preset.name)
            put("imagePath", value.imagePath?.let(::JsonPrimitive) ?: JsonNull)
        })
    }

    override fun deserialize(decoder: Decoder): WallpaperPreferences {
        val json = decoder as? JsonDecoder ?: throw SerializationException("Wallpaper preferences require JSON")
        val value = json.decodeJsonElement()
        if (value is JsonPrimitive && value.isString) return WallpaperPreferences(preset(value.content))
        val fields = value as? JsonObject ?: throw SerializationException("Expected wallpaper object or preset name")
        val preset = fields["preset"]?.let {
            if (it !is JsonPrimitive || !it.isString) throw SerializationException("Invalid wallpaper preset")
            preset(it.content)
        } ?: WallpaperKind.Aurora
        val path = when (val image = fields["imagePath"]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (image.isString) image.content else throw SerializationException("Invalid wallpaper image path")
            else -> throw SerializationException("Invalid wallpaper image path")
        }
        return WallpaperPreferences(preset, path)
    }

    private fun preset(name: String): WallpaperKind = WallpaperKind.entries.firstOrNull { it.name == name } ?: WallpaperKind.Aurora
}

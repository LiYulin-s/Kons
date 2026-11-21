// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import kotlin.math.cbrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import uk.yurin.kons.scope.AudioDeviceSummary
import uk.yurin.kons.scope.AudioState

/**
 * Pure incremental parser for `pw-dump -m -N` JSON arrays.
 * Maintains the live PipeWire object graph by object ID and projects Audio/Sink & Audio/Source state.
 */
internal class PipeWireGraphParser {
    private val objects = LinkedHashMap<Int, JsonObject>()
    private val json = Json { ignoreUnknownKeys = true }

    fun applyFrame(arrayJson: String): AudioState? {
        val element = runCatching { json.parseToJsonElement(arrayJson) }.getOrNull() ?: return null
        val items = (element as? JsonArray) ?: return null
        for (item in items) {
            val obj = item as? JsonObject ?: continue
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
            val info = obj["info"]
            if (info == null || info is JsonNull) {
                objects.remove(id)
            } else {
                objects[id] = obj
            }
        }
        return project()
    }

    fun project(): AudioState {
        var defaultSinkName: String? = null
        var defaultSourceName: String? = null
        var configuredSinkName: String? = null
        var configuredSourceName: String? = null

        for (obj in objects.values) {
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
            if (type != "PipeWire:Interface:Metadata") continue
            val props = obj["props"] as? JsonObject ?: continue
            if (props["metadata.name"]?.jsonPrimitive?.contentOrNull != "default") continue
            val metadata = obj["metadata"] as? JsonArray ?: continue
            for (entry in metadata) {
                val entryObj = entry as? JsonObject ?: continue
                val key = entryObj["key"]?.jsonPrimitive?.contentOrNull ?: continue
                val valueName = (entryObj["value"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                when (key) {
                    "default.audio.sink" -> defaultSinkName = valueName
                    "default.audio.source" -> defaultSourceName = valueName
                    "default.configured.audio.sink" -> configuredSinkName = valueName
                    "default.configured.audio.source" -> configuredSourceName = valueName
                }
            }
        }

        val activeSinkName = defaultSinkName ?: configuredSinkName
        val activeSourceName = defaultSourceName ?: configuredSourceName

        val rawSinks = mutableListOf<AudioDeviceSummary>()
        val rawSources = mutableListOf<AudioDeviceSummary>()

        for (obj in objects.values) {
            if (obj["type"]?.jsonPrimitive?.contentOrNull != "PipeWire:Interface:Node") continue
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
            val info = obj["info"] as? JsonObject ?: continue
            val props = info["props"] as? JsonObject ?: continue
            val mediaClass = props["media.class"]?.jsonPrimitive?.contentOrNull ?: continue
            if (mediaClass != "Audio/Sink" && mediaClass != "Audio/Source") continue

            val name = props["node.name"]?.jsonPrimitive?.contentOrNull ?: "node-$id"
            val description = props["node.description"]?.jsonPrimitive?.contentOrNull
                ?: props["node.nick"]?.jsonPrimitive?.contentOrNull
                ?: name
            val (volume, muted) = extractVolumeAndMute(info)
            val isDefault = when (mediaClass) {
                "Audio/Sink" -> activeSinkName == name
                else -> activeSourceName == name
            }
            val summary = AudioDeviceSummary(
                id = id,
                name = name,
                description = description,
                volume = volume,
                muted = muted,
                isDefault = isDefault,
            )
            if (mediaClass == "Audio/Sink") rawSinks += summary else rawSources += summary
        }

        val sinks = finalizeDevices(rawSinks)
        val sources = finalizeDevices(rawSources)
        val defaultSink = sinks.firstOrNull { it.isDefault } ?: sinks.firstOrNull()
        val defaultSource = sources.firstOrNull { it.isDefault } ?: sources.firstOrNull()

        return AudioState(
            available = true,
            outputVolume = defaultSink?.volume ?: 0f,
            outputMuted = defaultSink?.muted ?: false,
            defaultSinkId = defaultSink?.id,
            sinks = sinks,
            inputVolume = defaultSource?.volume ?: 0f,
            inputMuted = defaultSource?.muted ?: false,
            defaultSourceId = defaultSource?.id,
            sources = sources,
            errorMessage = null,
        )
    }

    private fun finalizeDevices(list: List<AudioDeviceSummary>): List<AudioDeviceSummary> {
        if (list.isEmpty()) return emptyList()
        val sorted = list.sortedWith(compareByDescending<AudioDeviceSummary> { it.isDefault }.thenBy { it.description })
        if (sorted.any { it.isDefault }) return sorted
        return sorted.mapIndexed { idx, item -> if (idx == 0) item.copy(isDefault = true) else item }
    }

    private fun extractVolumeAndMute(info: JsonObject): Pair<Float, Boolean> {
        val params = info["params"] as? JsonObject ?: return 1f to false
        val propsArray = params["Props"] as? JsonArray ?: return 1f to false
        var resolvedMute = false
        var resolvedVolume: Float? = null

        for (element in propsArray) {
            val propsObj = element as? JsonObject ?: continue
            propsObj["mute"]?.jsonPrimitive?.booleanOrNull?.let { resolvedMute = it }
            val channels = (propsObj["channelVolumes"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.doubleOrNull }
                ?.takeIf { it.isNotEmpty() }
            if (channels != null) {
                val avgLinear = channels.average().coerceAtLeast(0.0)
                resolvedVolume = cbrt(avgLinear).toFloat().coerceIn(0f, 1.5f)
            } else if (resolvedVolume == null) {
                propsObj["volume"]?.jsonPrimitive?.doubleOrNull?.let { scalar ->
                    resolvedVolume = cbrt(scalar.coerceAtLeast(0.0)).toFloat().coerceIn(0f, 1.5f)
                }
            }
        }
        return (resolvedVolume ?: 1f) to resolvedMute
    }
}

/**
 * Incremental balanced JSON array splitter for streaming `pw-dump -m -N` output.
 * Accumulates lines/chunks until a complete top-level `[ ... ]` JSON array closes.
 */
internal class JsonArrayFrameBuffer {
    private val builder = StringBuilder()
    private var depth = 0
    private var inString = false
    private var escaped = false

    fun appendChunk(chunk: String): List<String> {
        val completed = mutableListOf<String>()
        for (ch in chunk) {
            if (depth == 0 && ch.isWhitespace()) continue
            if (depth == 0 && ch != '[') continue
            builder.append(ch)
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            completed += builder.toString()
                            builder.setLength(0)
                        }
                    }
                }
            }
        }
        return completed
    }
}

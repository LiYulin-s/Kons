// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import kotlin.math.cbrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import uk.yurin.kons.scope.AudioCardSummary
import uk.yurin.kons.scope.AudioDeviceFormFactor
import uk.yurin.kons.scope.AudioDeviceSummary
import uk.yurin.kons.scope.AudioProfileSummary
import uk.yurin.kons.scope.AudioState

/**
 * Pure incremental parser for `pw-dump -m -N` JSON arrays.
 * Maintains the live PipeWire object graph by object ID and projects Audio cards,
 * profiles, routes (including BlueZ AVRCP volume/mute), sinks, sources, and default routing.
 */
internal class PipeWireGraphParser {
    private val logger = LoggerFactory.getLogger(PipeWireGraphParser::class.java)
    private val objects = LinkedHashMap<Int, JsonObject>()
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        allowSpecialFloatingPointValues = true
    }

    fun reset() {
        objects.clear()
    }

    fun applyFrame(arrayJson: String): AudioState? {
        val element = runCatching { json.parseToJsonElement(arrayJson) }
            .onFailure { logger.debug("Skipping unparseable pw-dump frame: {}", it.message) }
            .getOrNull() ?: return null
        val items = (element as? JsonArray) ?: return null
        for (item in items) {
            val obj = item as? JsonObject ?: continue
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
            val hasInfo = obj.containsKey("info")
            val info = obj["info"]
            val hasMetadata = obj.containsKey("metadata")
            val hasType = obj.containsKey("type")
            // In `pw-dump -m`, removals are emitted as `{"id": N, "info": null}`.
            // `PipeWire:Interface:Metadata` objects intentionally omit `info` and carry `metadata` instead.
            if ((hasInfo && info is JsonNull) || (!hasInfo && !hasMetadata && !hasType)) {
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

        val devicesById = LinkedHashMap<Int, ParsedDevice>()

        for (obj in objects.values) {
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
            when (type) {
                "PipeWire:Interface:Metadata" -> {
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
                "PipeWire:Interface:Device" -> {
                    parseDevice(obj)?.let { parsed -> devicesById[parsed.card.id] = parsed }
                }
            }
        }

        val activeSinkName = defaultSinkName ?: configuredSinkName
        val activeSourceName = defaultSourceName ?: configuredSourceName

        val availableSinks = mutableListOf<AudioDeviceSummary>()
        val unavailableSinks = mutableListOf<AudioDeviceSummary>()
        val availableSources = mutableListOf<AudioDeviceSummary>()
        val unavailableSources = mutableListOf<AudioDeviceSummary>()

        for (obj in objects.values) {
            if (obj["type"]?.jsonPrimitive?.contentOrNull != "PipeWire:Interface:Node") continue
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
            val info = obj["info"] as? JsonObject ?: continue
            val props = info["props"] as? JsonObject ?: continue
            val mediaClass = props["media.class"]?.jsonPrimitive?.contentOrNull ?: continue
            if (mediaClass.endsWith("/Internal")) continue

            val isSink = mediaClass == "Audio/Sink" || mediaClass == "Audio/Duplex"
            val isSource = mediaClass == "Audio/Source" ||
                mediaClass == "Audio/Source/Virtual" ||
                mediaClass == "Audio/Duplex"
            if (!isSink && !isSource) continue

            val name = props["node.name"]?.jsonPrimitive?.contentOrNull ?: "node-$id"
            val description = props["node.description"]?.jsonPrimitive?.contentOrNull
                ?: props["node.nick"]?.jsonPrimitive?.contentOrNull
                ?: name
            val deviceId = props["device.id"]?.jsonPrimitive?.intOrNull
            val profileDevice = props["card.profile.device"]?.jsonPrimitive?.intOrNull
            val parentDevice = deviceId?.let { devicesById[it] }
            val isBluetooth = isBluetoothNode(props, name, parentDevice)
            val nodeVolume = extractPropsVolumeAndMute(info)

            if (isSink) {
                val route = parentDevice?.activeRoute(direction = "Output", profileDevice = profileDevice)
                val (volume, muted) = resolveVolumeAndMute(nodeVolume, route)
                val isDefault = activeSinkName == name
                val portAvailable = parentDevice?.isPortAvailable(direction = "Output", profileDevice = profileDevice) ?: true
                val formFactor = inferFormFactor(props, name, description, isBluetooth, isOutput = true)
                val summary = AudioDeviceSummary(
                    id = id,
                    name = name,
                    description = description,
                    volume = volume,
                    muted = muted,
                    isDefault = isDefault,
                    cardId = deviceId,
                    isBluetooth = isBluetooth,
                    formFactor = formFactor,
                    available = portAvailable,
                )
                if (portAvailable || isDefault) {
                    availableSinks += summary
                } else {
                    unavailableSinks += summary
                }
            }

            if (isSource) {
                val route = parentDevice?.activeRoute(direction = "Input", profileDevice = profileDevice)
                val (volume, muted) = resolveVolumeAndMute(nodeVolume, route)
                val isDefault = activeSourceName == name
                val portAvailable = parentDevice?.isPortAvailable(direction = "Input", profileDevice = profileDevice) ?: true
                val formFactor = inferFormFactor(props, name, description, isBluetooth, isOutput = false)
                val summary = AudioDeviceSummary(
                    id = id,
                    name = name,
                    description = description,
                    volume = volume,
                    muted = muted,
                    isDefault = isDefault,
                    cardId = deviceId,
                    isBluetooth = isBluetooth,
                    formFactor = formFactor,
                    available = portAvailable,
                )
                if (portAvailable || isDefault) {
                    availableSources += summary
                } else {
                    unavailableSources += summary
                }
            }
        }

        // If every sink/source was marked unavailable, fall back to showing them rather than an empty list.
        val resolvedSinks = if (availableSinks.isNotEmpty()) availableSinks else unavailableSinks.also { unavailableSinks.clear() }
        val resolvedSources = if (availableSources.isNotEmpty()) availableSources else unavailableSources.also { unavailableSources.clear() }

        val sinks = finalizeDevices(resolvedSinks)
        val sources = finalizeDevices(resolvedSources)
        val defaultSink = sinks.firstOrNull { it.isDefault } ?: sinks.firstOrNull()
        val defaultSource = sources.firstOrNull { it.isDefault } ?: sources.firstOrNull()

        val cards = devicesById.values
            .map { it.card }
            .sortedWith(compareByDescending<AudioCardSummary> { it.isBluetooth }.thenBy { it.description })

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
            cards = cards,
            unavailableSinks = unavailableSinks.sortedBy { it.description },
            unavailableSources = unavailableSources.sortedBy { it.description },
            errorMessage = null,
        )
    }

    private fun parseDevice(obj: JsonObject): ParsedDevice? {
        val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return null
        val info = obj["info"] as? JsonObject ?: return null
        val props = info["props"] as? JsonObject ?: return null
        val mediaClass = props["media.class"]?.jsonPrimitive?.contentOrNull
        if (mediaClass != null && mediaClass != "Audio/Device") return null

        val name = props["device.name"]?.jsonPrimitive?.contentOrNull ?: "device-$id"
        val description = props["device.description"]?.jsonPrimitive?.contentOrNull
            ?: props["device.nick"]?.jsonPrimitive?.contentOrNull
            ?: name
        val isBluetooth = props["device.api"]?.jsonPrimitive?.contentOrNull == "bluez5" ||
            name.startsWith("bluez_card.") ||
            props["device.bus"]?.jsonPrimitive?.contentOrNull == "bluetooth"

        val params = info["params"] as? JsonObject
        val profiles = buildList {
            val enumProfiles = params?.get("EnumProfile") as? JsonArray
            if (enumProfiles != null) {
                for (element in enumProfiles) {
                    val p = element as? JsonObject ?: continue
                    val idx = p["index"]?.jsonPrimitive?.intOrNull ?: continue
                    val pName = p["name"]?.jsonPrimitive?.contentOrNull ?: continue
                    val pDesc = p["description"]?.jsonPrimitive?.contentOrNull ?: pName
                    val avail = p["available"]?.jsonPrimitive?.contentOrNull != "no"
                    add(AudioProfileSummary(index = idx, name = pName, description = pDesc, available = avail))
                }
            }
        }
        val activeProfileIndex = (params?.get("Profile") as? JsonArray)
            ?.firstOrNull()
            ?.let { (it as? JsonObject)?.get("index")?.jsonPrimitive?.intOrNull }
            ?: -1

        val enumRoutes = buildList {
            val raw = params?.get("EnumRoute") as? JsonArray
            if (raw != null) {
                for (element in raw) {
                    val r = element as? JsonObject ?: continue
                    val direction = r["direction"]?.jsonPrimitive?.contentOrNull ?: continue
                    val available = r["available"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                    val devices = (r["devices"] as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.intOrNull }
                        ?.toSet()
                        ?: emptySet()
                    add(ParsedEnumRoute(direction = direction, available = available, devices = devices))
                }
            }
        }

        val activeRoutes = buildList {
            val raw = params?.get("Route") as? JsonArray
            if (raw != null) {
                for (element in raw) {
                    val r = element as? JsonObject ?: continue
                    val direction = r["direction"]?.jsonPrimitive?.contentOrNull ?: continue
                    val dev = r["device"]?.jsonPrimitive?.intOrNull ?: continue
                    val routeProps = r["props"] as? JsonObject ?: continue
                    val vol = extractVolumeFromPropsObject(routeProps)
                    add(ParsedActiveRoute(direction = direction, device = dev, volume = vol))
                }
            }
        }

        val card = AudioCardSummary(
            id = id,
            name = name,
            description = description,
            isBluetooth = isBluetooth,
            activeProfileIndex = activeProfileIndex,
            profiles = profiles,
        )
        return ParsedDevice(card = card, enumRoutes = enumRoutes, activeRoutes = activeRoutes)
    }

    private fun finalizeDevices(list: List<AudioDeviceSummary>): List<AudioDeviceSummary> {
        if (list.isEmpty()) return emptyList()
        val sorted = list.sortedWith(
            compareByDescending<AudioDeviceSummary> { it.isDefault }
                .thenByDescending { it.isBluetooth }
                .thenBy { it.description },
        )
        if (sorted.any { it.isDefault }) return sorted
        return sorted.mapIndexed { idx, item -> if (idx == 0) item.copy(isDefault = true) else item }
    }

    private fun extractPropsVolumeAndMute(info: JsonObject): VolumeReading {
        val params = info["params"] as? JsonObject ?: return VolumeReading()
        val propsArray = params["Props"] as? JsonArray ?: return VolumeReading()
        var resolvedMute: Boolean? = null
        var resolvedVolume: Float? = null

        for (element in propsArray) {
            val propsObj = element as? JsonObject ?: continue
            val reading = extractVolumeFromPropsObject(propsObj)
            if (reading.muted != null) resolvedMute = reading.muted
            if (reading.volume != null) resolvedVolume = reading.volume
        }
        return VolumeReading(volume = resolvedVolume, muted = resolvedMute)
    }

    private fun extractVolumeFromPropsObject(propsObj: JsonObject): VolumeReading {
        val muted = propsObj["mute"]?.jsonPrimitive?.booleanOrNull
        val channels = (propsObj["channelVolumes"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.doubleOrNull?.takeIf { v -> v.isFinite() } }
            ?.takeIf { it.isNotEmpty() }
        val volume = if (channels != null) {
            val avgLinear = channels.average().coerceAtLeast(0.0)
            cbrt(avgLinear).toFloat().coerceIn(0f, 1.5f)
        } else {
            propsObj["volume"]?.jsonPrimitive?.doubleOrNull
                ?.takeIf { it.isFinite() }
                ?.let { scalar -> cbrt(scalar.coerceAtLeast(0.0)).toFloat().coerceIn(0f, 1.5f) }
        }
        return VolumeReading(volume = volume, muted = muted)
    }

    private fun resolveVolumeAndMute(node: VolumeReading, route: ParsedActiveRoute?): Pair<Float, Boolean> {
        val routeVol = route?.volume
        val volume = routeVol?.volume ?: node.volume ?: 1f
        val muted = routeVol?.muted ?: node.muted ?: false
        return volume to muted
    }

    private fun isBluetoothNode(props: JsonObject, name: String, parentDevice: ParsedDevice?): Boolean {
        if (parentDevice?.card?.isBluetooth == true) return true
        val api = props["device.api"]?.jsonPrimitive?.contentOrNull
        if (api == "bluez5") return true
        if (props["device.bus"]?.jsonPrimitive?.contentOrNull == "bluetooth") return true
        return name.startsWith("bluez_output.") || name.startsWith("bluez_input.") || name.startsWith("bluez_")
    }

    private fun inferFormFactor(
        props: JsonObject,
        name: String,
        description: String,
        isBluetooth: Boolean,
        isOutput: Boolean,
    ): AudioDeviceFormFactor {
        val ff = props["device.form-factor"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val icon = props["device.icon-name"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        val lowerName = name.lowercase()
        val lowerDesc = description.lowercase()
        return when {
            ff == "headset" || icon.contains("headset") -> AudioDeviceFormFactor.Headset
            ff == "headphone" || ff == "headphones" || icon.contains("headphone") -> AudioDeviceFormFactor.Headphones
            ff == "hands-free" || icon.contains("hands-free") -> AudioDeviceFormFactor.HandsFree
            ff == "microphone" || icon.contains("microphone") -> AudioDeviceFormFactor.Microphone
            lowerName.contains("hdmi") || lowerDesc.contains("hdmi") || lowerDesc.contains("displayport") ->
                AudioDeviceFormFactor.Hdmi
            isBluetooth && isOutput -> AudioDeviceFormFactor.Headphones
            isBluetooth && !isOutput -> AudioDeviceFormFactor.Headset
            ff == "speaker" || ff == "internal" || icon.contains("speaker") -> AudioDeviceFormFactor.Speaker
            !isOutput -> AudioDeviceFormFactor.Microphone
            else -> AudioDeviceFormFactor.Speaker
        }
    }

    private data class VolumeReading(
        val volume: Float? = null,
        val muted: Boolean? = null,
    )

    private data class ParsedEnumRoute(
        val direction: String,
        val available: String,
        val devices: Set<Int>,
    )

    private data class ParsedActiveRoute(
        val direction: String,
        val device: Int,
        val volume: VolumeReading,
    )

    private data class ParsedDevice(
        val card: AudioCardSummary,
        val enumRoutes: List<ParsedEnumRoute>,
        val activeRoutes: List<ParsedActiveRoute>,
    ) {
        fun activeRoute(direction: String, profileDevice: Int?): ParsedActiveRoute? {
            if (profileDevice == null) return null
            return activeRoutes.firstOrNull { it.direction == direction && it.device == profileDevice }
        }

        fun isPortAvailable(direction: String, profileDevice: Int?): Boolean {
            if (profileDevice == null) return true
            val matching = enumRoutes.filter { it.direction == direction && profileDevice in it.devices }
            if (matching.isEmpty()) return true
            return matching.any { it.available != "no" }
        }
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

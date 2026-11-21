// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputCandidates
import uk.yurin.kons.inputmethod.InputMethodError
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodEvent
import uk.yurin.kons.inputmethod.InputMethodMessage
import uk.yurin.kons.inputmethod.InputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodRequest
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.TargetInputMethodOperation

internal const val FCITX_PROTOCOL_VERSION = 1
internal const val FCITX_SOURCE_PIN = "eb5b50216e70484a009933d9519db76005f1faf3"

/** The public API serializers are the payload model; there is no second wire DTO hierarchy. */
@OptIn(ExperimentalSerializationApi::class)
internal object FcitxWireCodec {
    private val json = Json {
        classDiscriminator = "type"
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        isLenient = false
        coerceInputValues = false
        serializersModule = SerializersModule {
            polymorphic(InputMethodOperation::class) {
                subclass(GlobalInputMethodOperation.Hello::class, GlobalInputMethodOperation.Hello.serializer())
                subclass(GlobalInputMethodOperation.Shutdown::class, GlobalInputMethodOperation.Shutdown.serializer())
                subclass(GlobalInputMethodOperation.ListInputMethods::class, GlobalInputMethodOperation.ListInputMethods.serializer())
                subclass(GlobalInputMethodOperation.Save::class, GlobalInputMethodOperation.Save.serializer())
                subclass(GlobalInputMethodOperation.SetEnabledInputMethods::class, GlobalInputMethodOperation.SetEnabledInputMethods.serializer())
                subclass(GlobalInputMethodOperation.SetCurrentInputMethod::class, GlobalInputMethodOperation.SetCurrentInputMethod.serializer())
                subclass(FcitxConfigOperation.ListAddons::class, FcitxConfigOperation.ListAddons.serializer())
                subclass(FcitxConfigOperation.GetConfig::class, FcitxConfigOperation.GetConfig.serializer())
                subclass(FcitxConfigOperation.SetConfig::class, FcitxConfigOperation.SetConfig.serializer())
            }
        }
    }
    private val envelopeKeys = setOf("version", "kind", "type", "requestId", "contextId", "focusGeneration", "payload")
    private val integer = Regex("-?(0|[1-9][0-9]*)")
    private val globalTypes = setOf(
        "hello", "shutdown", "list-input-methods", "list-addons", "save",
        "set-enabled-input-methods", "set-current-input-method", "get-config", "set-config",
    )
    private val emptyReplyTypes = setOf(
        "shutdown", "save", "set-enabled-input-methods", "set-current-input-method", "create-context",
        "activate-context", "deactivate-context", "destroy-context", "update-context", "reset",
        "move-preedit-cursor", "candidate-mode", "select-candidate", "page-candidates",
        "candidate-action", "candidate-tab", "activate-status-action",
    )
    private val replyTypes = globalTypes + emptyReplyTypes + setOf("key", "candidates", "candidate-actions", "status-actions")

    fun encode(request: InputMethodRequest): ByteArray {
        if (request.operation is GlobalInputMethodOperation && request.target != InputTargetToken.Global) invalid("Invalid global target")
        validateOperation(request.operation)
        val operation = json.encodeToJsonElement(InputMethodOperation.serializer(), request.operation).jsonObject
        val type = operation.getValue("type").jsonPrimitive.content
        val payload = JsonObject(operation.filterKeys { it != "type" })
        validateStrings(payload)
        val envelope = buildJsonObject {
            put("version", FCITX_PROTOCOL_VERSION)
            put("kind", "request")
            put("type", type)
            put("requestId", request.requestId)
            put("contextId", request.target.contextId)
            put("focusGeneration", request.target.focusGeneration)
            put("payload", payload)
        }
        val bytes = envelope.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..FCITX_MAX_FRAME_BYTES) invalid("Input method request exceeds frame limit")
        return bytes
    }

    fun decode(bytes: ByteArray): InputMethodMessage {
        if (bytes.size !in 1..FCITX_MAX_FRAME_BYTES) invalid("Invalid input method frame length")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            invalid("Invalid input method UTF-8")
        }
        try {
            val envelope = json.parseToJsonElement(text) as? JsonObject ?: invalid("Input method envelope is not an object")
            if (envelope.keys != envelopeKeys) invalid("Invalid input method envelope fields")
            val version = envelope.number("version")
            if (version != FCITX_PROTOCOL_VERSION.toLong()) {
                throw FcitxProtocolException(InputMethodErrorCode.UnsupportedVersion, "Unsupported input method protocol version")
            }
            val kind = envelope.string("kind")
            val type = envelope.string("type")
            val context = envelope.number("contextId")
            val generation = envelope.number("focusGeneration")
            if (context == 0L && generation != 0L) invalid("Invalid global generation")
            val target = InputTargetToken(context, generation)
            val id = envelope.getValue("requestId").let { value ->
                if (value == JsonNull) null else number(value, "request ID")
            }
            val payload = envelope.getValue("payload") as? JsonObject ?: invalid("Input method payload is not an object")
            return when (kind) {
                "reply" -> {
                    if (id == null) invalid("Missing input method reply ID")
                    if (type !in replyTypes) invalid("Unknown input method reply type")
                    if ((type in globalTypes) != (context == 0L)) invalid("Invalid input method reply target")
                    InputMethodMessage.Reply(id, target, type, decodeReply(type, payload))
                }
                "event" -> InputMethodMessage.Event(id, target, decodeEvent(type, payload))
                else -> invalid("Unexpected input method message kind")
            }
        } catch (error: FcitxProtocolException) {
            throw error
        } catch (_: SerializationException) {
            invalid("Malformed input method message payload")
        } catch (_: IllegalArgumentException) {
            invalid("Malformed input method message payload")
        }
    }

    private fun decodeReply(type: String, payload: JsonObject): InputMethodResult {
        if ("error" in payload) {
            if (payload.keys != setOf("error")) invalid("Invalid input method error reply")
            return InputMethodResult.Failure(decodeValue<InputMethodError>(payload.getValue("error")))
        }
        val value = when (type) {
            "hello" -> decodeValue<InputMethodValue.Hello>(payload).also {
                if (it.version != FCITX_PROTOCOL_VERSION) {
                    throw FcitxProtocolException(InputMethodErrorCode.UnsupportedVersion, "Unsupported input method hello version")
                }
                if (it.pin != FCITX_SOURCE_PIN) invalid("Unexpected input method source pin")
            }
            "key" -> decodeValue<InputMethodValue.Key>(payload)
            "list-input-methods" -> decodeValue<InputMethodValue.Methods>(payload)
            "list-addons" -> decodeValue<FcitxConfigValue.Addons>(payload)
            "candidate-actions", "status-actions" -> decodeValue<InputMethodValue.Actions>(payload)
            "get-config", "set-config" -> decodeValue<FcitxConfigValue.Configuration>(payload)
            "candidates" -> InputMethodValue.Candidates(decodeCandidates(payload))
            in emptyReplyTypes -> {
                if (payload.isNotEmpty()) invalid("Unexpected input method reply payload")
                InputMethodValue.Empty
            }
            else -> invalid("Unknown input method reply type")
        }
        return InputMethodResult.Success(value)
    }

    private fun decodeEvent(type: String, payload: JsonObject): InputMethodEvent = when (type) {
        "edit" -> decodeValue<InputMethodEvent.Edit>(payload).also { edit ->
            edit.surroundingRevision?.let { nonnegative(it) }
            edit.delete?.let { nonnegative(it.lengthCodePoints.toLong()) }
            edit.commit?.cursorCodePoints?.let { nonnegative(it.toLong()) }
        }
        "candidates" -> InputMethodEvent.Candidates(decodeCandidates(payload))
        "input-method-changed" -> decodeValue<InputMethodEvent.InputMethodChanged>(payload)
        "status-actions" -> decodeValue<InputMethodEvent.StatusActions>(payload)
        "availability" -> decodeValue<InputMethodEvent.Availability>(payload)
        "forward-key" -> decodeValue<InputMethodEvent.ForwardKey>(payload).also { key ->
            unsigned32(key.keysym)
            unsigned32(key.states)
            key.evdevCode?.let { nonnegative(it.toLong()) }
            nonnegative(key.timeMillis)
        }
        "request-input-method-selector" -> {
            if (payload.isNotEmpty()) invalid("Unexpected input method selector payload")
            InputMethodEvent.RequestInputMethodSelector
        }
        else -> invalid("Unknown input method event type")
    }

    private fun decodeCandidates(payload: JsonObject): InputCandidates = decodeValue<InputCandidates>(payload).also {
        nonnegative(it.candidateRevision)
        if (it.total < -1) invalid("Invalid candidate total")
        it.items.forEach { candidate -> nonnegative(candidate.index.toLong()) }
    }

    private inline fun <reified T> decodeValue(element: JsonElement): T = decodeValue(serializer<T>(), element)

    private fun <T> decodeValue(serializer: KSerializer<T>, element: JsonElement): T {
        validateShape(element, serializer.descriptor)
        return json.decodeFromJsonElement(serializer, element)
    }

    /** Serialization accepts quoted numbers by default; the protocol deliberately does not. */
    private fun validateShape(element: JsonElement, descriptor: SerialDescriptor) {
        if (element == JsonNull) {
            if (!descriptor.isNullable) invalid("Unexpected null input method field")
            return
        }
        when (descriptor.kind) {
            PrimitiveKind.STRING, SerialKind.ENUM -> {
                val value = element as? JsonPrimitive ?: invalid("Invalid input method string")
                if (!value.isString) invalid("Invalid input method string")
                validateString(value.content)
            }
            PrimitiveKind.BOOLEAN -> {
                val value = element as? JsonPrimitive ?: invalid("Invalid input method Boolean")
                if (value.isString || value.booleanOrNull == null) invalid("Invalid input method Boolean")
            }
            PrimitiveKind.INT, PrimitiveKind.LONG -> {
                val value = element as? JsonPrimitive ?: invalid("Invalid input method integer")
                if (value.isString || !integer.matches(value.content) || value.content.toLongOrNull() == null) {
                    invalid("Invalid input method integer")
                }
            }
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> {
                val value = element as? JsonPrimitive ?: invalid("Invalid input method number")
                if (value.isString || value.doubleOrNull?.isFinite() != true) invalid("Invalid input method number")
            }
            StructureKind.CLASS -> {
                val value = element as? JsonObject ?: invalid("Invalid input method object")
                if (value.keys.any { descriptor.getElementIndex(it) < 0 }) invalid("Unknown input method payload field")
                for (index in 0 until descriptor.elementsCount) {
                    val name = descriptor.getElementName(index)
                    val child = value[name]
                    val rawConfigChildren = descriptor.serialName == RawConfig.serializer().descriptor.serialName && name == "subItems"
                    if (child == null) {
                        if (!descriptor.isElementOptional(index) || rawConfigChildren) invalid("Missing input method payload field")
                    } else {
                        if (child == JsonNull && descriptor.isElementOptional(index) && !rawConfigChildren) {
                            invalid("Unexpected null optional input method field")
                        }
                        validateShape(child, descriptor.getElementDescriptor(index))
                    }
                }
            }
            StructureKind.LIST -> {
                val value = element as? JsonArray ?: invalid("Invalid input method array")
                val item = descriptor.getElementDescriptor(0)
                value.forEach { validateShape(it, item) }
            }
            else -> invalid("Unsupported input method payload value")
        }
    }

    private fun validateOperation(operation: InputMethodOperation) {
        when (operation) {
            is TargetInputMethodOperation.Key -> {
                nonnegative(operation.sequenceId)
                nonnegative(operation.deviceId)
                nonnegative(operation.evdevCode.toLong())
                unsigned32(operation.keysym)
                unsigned32(operation.states)
                if (operation.unicode !in 0..0x10ffff || operation.unicode in 0xd800..0xdfff) invalid("Invalid input method Unicode scalar")
                nonnegative(operation.timeMillis)
            }
            is TargetInputMethodOperation.UpdateContext -> {
                nonnegative(operation.hints)
                nonnegative(operation.capabilities)
                operation.surrounding?.let {
                    nonnegative(it.revision)
                    nonnegative(it.cursorBytes.toLong())
                    nonnegative(it.anchorBytes.toLong())
                }
                operation.cursorRect?.let {
                    if (!it.x.isFinite() || !it.y.isFinite() || !it.width.isFinite() || !it.height.isFinite()) invalid("Invalid input method rectangle")
                }
            }
            is TargetInputMethodOperation.MovePreeditCursor -> nonnegative(operation.cursor.toLong())
            is TargetInputMethodOperation.Candidates -> {
                nonnegative(operation.candidateRevision)
                nonnegative(operation.offset.toLong())
                if (operation.limit !in 1..16) invalid("Invalid candidate range limit")
            }
            is TargetInputMethodOperation.SelectCandidate -> {
                nonnegative(operation.candidateRevision)
                nonnegative(operation.index.toLong())
            }
            is TargetInputMethodOperation.PageCandidates -> {
                nonnegative(operation.candidateRevision)
                if (operation.delta != -1 && operation.delta != 1) invalid("Invalid candidate page delta")
            }
            is TargetInputMethodOperation.CandidateActions -> {
                nonnegative(operation.candidateRevision)
                nonnegative(operation.index.toLong())
            }
            is TargetInputMethodOperation.CandidateAction -> {
                nonnegative(operation.candidateRevision)
                nonnegative(operation.index.toLong())
            }
            is TargetInputMethodOperation.CandidateTab -> nonnegative(operation.candidateRevision)
            is GlobalInputMethodOperation.SetEnabledInputMethods -> {
                if (operation.ids.isEmpty() || operation.ids.distinct().size != operation.ids.size) invalid("Invalid enabled input method list")
            }
            else -> Unit
        }
    }

    private fun validateStrings(element: JsonElement) {
        when (element) {
            is JsonObject -> element.forEach { (key, value) -> validateString(key); validateStrings(value) }
            is JsonArray -> element.forEach(::validateStrings)
            is JsonPrimitive -> if (element.isString) validateString(element.content)
        }
    }

    private fun validateString(text: String) {
        var index = 0
        while (index < text.length) {
            val character = text[index++]
            if (character.isHighSurrogate()) {
                if (index == text.length || !text[index++].isLowSurrogate()) invalid("Invalid input method Unicode string")
            } else if (character.isLowSurrogate()) invalid("Invalid input method Unicode string")
        }
    }

    private fun JsonObject.string(name: String): String {
        val value = getValue(name) as? JsonPrimitive ?: invalid("Invalid input method envelope string")
        if (!value.isString) invalid("Invalid input method envelope string")
        return value.contentOrNull ?: invalid("Invalid input method envelope string")
    }

    private fun JsonObject.number(name: String): Long = number(getValue(name), name)

    private fun number(element: JsonElement, name: String): Long {
        val value = element as? JsonPrimitive ?: invalid("Invalid input method $name")
        if (value.isString || !integer.matches(value.content)) invalid("Invalid input method $name")
        return value.content.toLongOrNull()?.takeIf { it >= 0 } ?: invalid("Invalid input method $name")
    }

    private fun nonnegative(value: Long) {
        if (value < 0) invalid("Negative input method value")
    }

    private fun unsigned32(value: Long) {
        if (value !in 0..0xffff_ffffL) invalid("Invalid input method unsigned value")
    }

    private fun invalid(message: String): Nothing = throw FcitxProtocolException(InputMethodErrorCode.InvalidMessage, message)
}

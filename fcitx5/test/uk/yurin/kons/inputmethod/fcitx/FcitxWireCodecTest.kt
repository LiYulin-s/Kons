// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputKeySource
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodEvent
import uk.yurin.kons.inputmethod.InputMethodMessage
import uk.yurin.kons.inputmethod.InputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodRequest
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputPurpose
import uk.yurin.kons.inputmethod.InputRect
import uk.yurin.kons.inputmethod.InputSurrounding
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.TargetInputMethodOperation

class FcitxWireCodecTest {
    private val target = InputTargetToken(Long.MAX_VALUE, Long.MAX_VALUE)

    @Test
    fun everyOperationUsesTheFlatEnvelopeAndExactApiPayloadNames() {
        val operations = listOf<Pair<String, InputMethodOperation>>(
            "hello" to GlobalInputMethodOperation.Hello,
            "shutdown" to GlobalInputMethodOperation.Shutdown,
            "list-input-methods" to GlobalInputMethodOperation.ListInputMethods,
            "list-addons" to FcitxConfigOperation.ListAddons,
            "save" to GlobalInputMethodOperation.Save,
            "set-enabled-input-methods" to GlobalInputMethodOperation.SetEnabledInputMethods(listOf("keyboard-us", "pinyin")),
            "set-current-input-method" to GlobalInputMethodOperation.SetCurrentInputMethod("pinyin"),
            "get-config" to FcitxConfigOperation.GetConfig(InputConfigScope.Subconfig, "punctuation", "punctuationmap/zh_CN"),
            "set-config" to FcitxConfigOperation.SetConfig(InputConfigScope.Addon, "pinyin", cfg = RawConfig()),
            "create-context" to TargetInputMethodOperation.CreateContext("test.app"),
            "activate-context" to TargetInputMethodOperation.ActivateContext,
            "deactivate-context" to TargetInputMethodOperation.DeactivateContext,
            "destroy-context" to TargetInputMethodOperation.DestroyContext,
            "update-context" to TargetInputMethodOperation.UpdateContext(null, InputPurpose.Normal, 0, 0, null, false),
            "key" to testKey(),
            "reset" to TargetInputMethodOperation.Reset,
            "move-preedit-cursor" to TargetInputMethodOperation.MovePreeditCursor(2),
            "candidate-mode" to TargetInputMethodOperation.SetCandidateMode(CandidateMode.Bulk),
            "candidates" to TargetInputMethodOperation.Candidates(8, CandidateMode.Bulk, 16, 16),
            "select-candidate" to TargetInputMethodOperation.SelectCandidate(8, CandidateMode.Paged, 2),
            "page-candidates" to TargetInputMethodOperation.PageCandidates(8, CandidateMode.Paged, -1),
            "candidate-actions" to TargetInputMethodOperation.CandidateActions(8, CandidateMode.Bulk, 19),
            "candidate-action" to TargetInputMethodOperation.CandidateAction(8, CandidateMode.Bulk, 19, 47),
            "candidate-tab" to TargetInputMethodOperation.CandidateTab(8, CandidateMode.Bulk, 91),
            "status-actions" to TargetInputMethodOperation.StatusActions,
            "activate-status-action" to TargetInputMethodOperation.ActivateStatusAction(47),
        )
        for ((type, operation) in operations) {
            val destination = if (operation is GlobalInputMethodOperation) InputTargetToken.Global else target
            val envelope = Json.parseToJsonElement(FcitxWireCodec.encode(InputMethodRequest(Long.MAX_VALUE, destination, operation)).decodeToString()).jsonObject
            assertEquals(setOf("version", "kind", "type", "requestId", "contextId", "focusGeneration", "payload"), envelope.keys)
            assertEquals("request", envelope.getValue("kind").jsonPrimitive.content)
            assertEquals(type, envelope.getValue("type").jsonPrimitive.content)
            assertEquals(Long.MAX_VALUE, envelope.getValue("requestId").jsonPrimitive.long)
            assertEquals(destination.contextId, envelope.getValue("contextId").jsonPrimitive.long)
            assertFalse("type" in envelope.getValue("payload").jsonObject)
        }
        assertEquals(
            Json.parseToJsonElement("""{"source":"osk","sequenceId":7,"deviceId":0,"evdevCode":30,"keysym":97,"unicode":97,"states":64,"pressed":true,"repeat":false,"timeMillis":19}"""),
            encodedPayload(testKey()),
        )
        assertEquals(
            Json.parseToJsonElement("""{"candidateRevision":8,"mode":"bulk","index":19,"actionId":47}"""),
            encodedPayload(TargetInputMethodOperation.CandidateAction(8, CandidateMode.Bulk, 19, 47)),
        )
    }

    @Test
    fun updateContextKeepsNullDistinctFromEmptyAndDoesNotAlterUtf8Offsets() {
        val empty = TargetInputMethodOperation.UpdateContext(null, InputPurpose.Pin, 4, 8, null, true)
        assertEquals(JsonNull, encodedPayload(empty)["surrounding"])
        assertEquals(JsonNull, encodedPayload(empty)["cursorRect"])
        val update = empty.copy(
            surrounding = InputSurrounding("A中😀", 8, 1, Long.MAX_VALUE),
            cursorRect = InputRect(-2f, 3f, 0f, 19f),
        )
        val payload = encodedPayload(update)
        assertEquals("pin", payload.getValue("purpose").jsonPrimitive.content)
        assertEquals(8L, payload.getValue("surrounding").jsonObject.getValue("cursorBytes").jsonPrimitive.long)
        assertEquals("A中😀", payload.getValue("surrounding").jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun configRoundTripPreservesUnknownValuesCommentsChildOrderAndNullChildren() {
        val cfg = RawConfig("", "root comment", "", arrayOf(
            RawConfig("Unknown", "nested comment", "保留😀", null),
            RawConfig("List", "", "", arrayOf(RawConfig("1", "second"), RawConfig("0", "first"))),
            RawConfig("Empty", "", "", emptyArray()),
        ))
        val payload = encodedPayload(FcitxConfigOperation.SetConfig(InputConfigScope.Addon, "pinyin", cfg = cfg))
        assertEquals(setOf("scope", "name", "path", "cfg"), payload.keys)
        val response = wireMessage("reply", "set-config", """{"cfg":${payload.getValue("cfg")},"desc":${payload.getValue("cfg")}}""", 1, InputTargetToken.Global)
        val result = assertIs<InputMethodResult.Success>(assertIs<InputMethodMessage.Reply>(FcitxWireCodec.decode(response)).result)
        val configuration = assertIs<FcitxConfigValue.Configuration>(result.value)
        assertEquals(cfg, configuration.cfg)
        assertNull(configuration.cfg.subItems!![0].subItems)
        assertContentEquals(emptyArray(), configuration.cfg.subItems!![2].subItems)
    }

    @Test
    fun editsKeepOmittedMembersWhileExplicitEmptyPreeditClears() {
        val initial = decodeEvent("edit", """{"surroundingRevision":9,"preedit":{"text":"中😀","cursorBeginBytes":3,"cursorEndBytes":7}}""")
        val unchanged = decodeEvent("edit", """{"surroundingRevision":10,"commit":{"text":"A"}}""")
        val cleared = decodeEvent("edit", """{"surroundingRevision":null,"preedit":{"text":"","cursorBeginBytes":0,"cursorEndBytes":0}}""")
        assertEquals(7, assertIs<InputMethodEvent.Edit>(initial).preedit!!.cursorEndBytes)
        assertNull(assertIs<InputMethodEvent.Edit>(unchanged).preedit)
        assertEquals("A", unchanged.commit!!.text)
        assertEquals("", assertIs<InputMethodEvent.Edit>(cleared).preedit!!.text)
        assertNull(cleared.surroundingRevision)
    }

    @Test
    fun typedReplyAndEventVariantsDoNotMixUnconsumedAcknowledgementsWithForwardKeys() {
        val hello = assertIs<InputMethodMessage.Reply>(FcitxWireCodec.decode(wireMessage(
            "reply", "hello", """{"version":1,"pin":"$FCITX_SOURCE_PIN","state":"Ready"}""", Long.MAX_VALUE, InputTargetToken.Global,
        )))
        assertEquals(Long.MAX_VALUE, hello.requestId)
        assertEquals(InputMethodAvailability.Ready, assertIs<InputMethodValue.Hello>(assertIs<InputMethodResult.Success>(hello.result).value).state)
        val ack = assertIs<InputMethodMessage.Reply>(FcitxWireCodec.decode(wireMessage("reply", "key", """{"consumed":false}""", 19, target)))
        assertFalse(assertIs<InputMethodValue.Key>(assertIs<InputMethodResult.Success>(ack.result).value).consumed)
        val forward = assertIs<InputMethodMessage.Event>(FcitxWireCodec.decode(wireMessage(
            "event", "forward-key", """{"keysym":4294967295,"states":64,"pressed":false,"timeMillis":9223372036854775807}""", null, target,
        )))
        assertNull(forward.requestId)
        val forwardedKey = assertIs<InputMethodEvent.ForwardKey>(forward.event)
        assertNull(forwardedKey.evdevCode)
        assertEquals(0xffff_ffffL, forwardedKey.keysym)
        val candidates = assertIs<InputMethodEvent.Candidates>(decodeEvent("candidates", testCandidates()))
        assertEquals(31, candidates.candidates.items.single().index)
        assertEquals(91, candidates.candidates.tabs.single().id)
        val actions = assertIs<InputMethodMessage.Reply>(FcitxWireCodec.decode(wireMessage(
            "reply", "candidate-actions", """{"items":[{"id":47,"text":"Forget","isSeparator":false,"icon":"","isCheckable":true,"isChecked":false}]}""", 20, target,
        )))
        assertEquals(47, assertIs<InputMethodValue.Actions>(assertIs<InputMethodResult.Success>(actions.result).value).items.single().id)
        assertIs<InputMethodEvent.RequestInputMethodSelector>(decodeEvent("request-input-method-selector", "{}"))
    }

    @Test
    fun errorsUseThePayloadAndExactDefinedCodes() {
        val codes = listOf(
            "unsupported-version", "invalid-message", "unknown-context", "stale-context",
            "stale-candidates", "invalid-config", "io-error", "unavailable",
        )
        for ((index, code) in codes.withIndex()) {
            val reply = assertIs<InputMethodMessage.Reply>(FcitxWireCodec.decode(wireMessage(
                "reply", "key", """{"error":{"code":"$code","message":"reason"}}""", 1, target,
            )))
            assertEquals(InputMethodErrorCode.entries[index], assertIs<InputMethodResult.Failure>(reply.result).error.code)
        }
    }

    @Test
    fun malformedEnvelopeIdsVersionsKindsAndPayloadsAreTerminalProtocolErrors() {
        val valid = wireMessage("reply", "key", """{"consumed":true}""", 1, target).decodeToString()
        val invalid = listOf(
            valid.replace("\"requestId\":1", "\"requestId\":-1"),
            valid.replace("\"requestId\":1", "\"requestId\":9223372036854775808"),
            valid.replace("\"requestId\":1", "\"requestId\":1.0"),
            valid.replace("\"requestId\":1", "\"requestId\":1e0"),
            valid.replace("\"requestId\":1", "\"requestId\":\"1\""),
            valid.replace("\"requestId\":1", "\"requestId\":null"),
            valid.replace("\"kind\":\"reply\"", "\"kind\":\"request\""),
            valid.replace("\"type\":\"key\"", "\"type\":\"unknown\""),
            valid.replace("\"consumed\":true", "\"consumed\":\"true\""),
            valid.replace("\"consumed\":true", "\"consumed\":true,\"extra\":0"),
            valid.replace("\"payload\":", "\"extra\":0,\"payload\":"),
            wireMessage("reply", "hello", "{}", 1, InputTargetToken(0, 1)).decodeToString(),
            wireMessage("event", "edit", """{"surroundingRevision":null,"preedit":null}""", null, target).decodeToString(),
            wireMessage("event", "edit", """{"surroundingRevision":"9"}""", null, target).decodeToString(),
            wireMessage("event", "edit", """{"surroundingRevision":-1}""", null, target).decodeToString(),
            wireMessage("event", "edit", """{"surroundingRevision":null}""", null, target).decodeToString()
                .replace("""{"surroundingRevision":null}""", """{"surroundingRevision":null,"commit":{"text":"\ud800"}}"""),
            wireMessage("event", "edit", """{"surroundingRevision":null}""", null, target).decodeToString()
                .replace("""{"surroundingRevision":null}""", """{"surroundingRevision":null,"commit":{"text":"\udc00"}}"""),
            wireMessage("reply", "key", """{"error":{"code":"unavailable","message":"x"},"consumed":true}""", 1, target).decodeToString(),
        )
        invalid.forEach { input -> assertEquals(InputMethodErrorCode.InvalidMessage, assertFailsWith<FcitxProtocolException> { FcitxWireCodec.decode(input.toByteArray()) }.code) }
        assertEquals(InputMethodErrorCode.UnsupportedVersion, assertFailsWith<FcitxProtocolException> {
            FcitxWireCodec.decode(valid.replace("\"version\":1", "\"version\":2").toByteArray())
        }.code)
        assertFailsWith<FcitxProtocolException> {
            FcitxWireCodec.decode(wireMessage("reply", "hello", """{"version":1,"pin":"other","state":"Ready"}""", 1, InputTargetToken.Global))
        }
        listOf(byteArrayOf(0xc0.toByte(), 0xaf.toByte()), byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()), byteArrayOf(0xf0.toByte(), 0x9f.toByte())).forEach { bytes ->
            assertFailsWith<FcitxProtocolException> { FcitxWireCodec.decode(bytes) }
        }
    }

    @Test
    fun invalidRequestValuesNeverBecomeDifferentCandidateOrKeyRequests() {
        listOf<InputMethodOperation>(
            TargetInputMethodOperation.Candidates(-1, CandidateMode.Bulk, 0, 16),
            TargetInputMethodOperation.Candidates(1, CandidateMode.Bulk, 0, 17),
            TargetInputMethodOperation.SelectCandidate(1, CandidateMode.Paged, -1),
            TargetInputMethodOperation.PageCandidates(1, CandidateMode.Paged, 0),
            testKey().copy(sequenceId = -1),
            testKey().copy(keysym = 0x1_0000_0000),
            testKey().copy(unicode = 0xd800),
            TargetInputMethodOperation.CreateContext("\ud800"),
            GlobalInputMethodOperation.SetEnabledInputMethods(emptyList()),
            GlobalInputMethodOperation.SetEnabledInputMethods(listOf("pinyin", "pinyin")),
        ).forEach { operation ->
            val destination = if (operation is GlobalInputMethodOperation) InputTargetToken.Global else target
            assertFailsWith<FcitxProtocolException> { FcitxWireCodec.encode(InputMethodRequest(1, destination, operation)) }
        }
    }

    @Test
    fun framingHandlesShortZeroReadsWritesAndCoalescedUtf8Frames() {
        val first = wireMessage("event", "edit", """{"surroundingRevision":null,"commit":{"text":"中😀é👩‍💻"}}""", null, target)
        val second = wireMessage("reply", "key", """{"consumed":true}""", 3, target)
        val bytes = ByteArrayOutputStream()
        val channel = object : WritableByteChannel {
            private var count = 0
            override fun isOpen() = true
            override fun close() = Unit
            override fun write(source: ByteBuffer): Int {
                if (++count % 3 == 0) return 0
                val length = minOf(2, source.remaining())
                repeat(length) { bytes.write(source.get().toInt()) }
                return length
            }
        }
        FcitxFrameWriter(channel).apply { write(first); write(second) }
        assertEquals(first.size, ByteBuffer.wrap(bytes.toByteArray(), 0, 4).int)
        assertTrue(first.size > first.decodeToString().length)
        val input = ShortReadChannel(bytes.toByteArray())
        val reader = FcitxFrameReader(input)
        assertContentEquals(first, reader.read())
        assertContentEquals(second, reader.read())
        assertNull(reader.read())
        assertIs<InputMethodMessage.Event>(FcitxWireCodec.decode(first))
    }

    @Test
    fun framingRejectsEveryTruncationAndUnsignedInvalidLengthButAcceptsTheExactLimit() {
        val body = "中文😀".toByteArray()
        val framed = ByteArrayOutputStream().also { FcitxFrameWriter(Channels.newChannel(it)).write(body) }.toByteArray()
        for (length in 1 until framed.size) {
            assertFailsWith<FcitxProtocolException> { FcitxFrameReader(ShortReadChannel(framed.copyOf(length))).read() }
        }
        for (length in listOf(0, FCITX_MAX_FRAME_BYTES + 1, -1)) {
            assertFailsWith<FcitxProtocolException> { FcitxFrameReader(ShortReadChannel(ByteBuffer.allocate(4).putInt(length).array())).read() }
        }
        val limit = ByteArray(FCITX_MAX_FRAME_BYTES) { 32 }
        val encoded = ByteArrayOutputStream().also { FcitxFrameWriter(Channels.newChannel(it)).write(limit) }.toByteArray()
        assertContentEquals(limit, FcitxFrameReader(Channels.newChannel(encoded.inputStream())).read())
        assertFailsWith<FcitxProtocolException> { FcitxFrameWriter(Channels.newChannel(ByteArrayOutputStream())).write(ByteArray(0)) }
    }

    private fun encodedPayload(operation: InputMethodOperation): JsonObject {
        val destination = if (operation is GlobalInputMethodOperation) InputTargetToken.Global else target
        return Json.parseToJsonElement(FcitxWireCodec.encode(InputMethodRequest(1, destination, operation)).decodeToString()).jsonObject.getValue("payload").jsonObject
    }

    private fun decodeEvent(type: String, payload: String): InputMethodEvent =
        assertIs<InputMethodMessage.Event>(FcitxWireCodec.decode(wireMessage("event", type, payload, null, target))).event
}

internal fun testKey(): TargetInputMethodOperation.Key = TargetInputMethodOperation.Key(InputKeySource.Osk, 7, 0, 30, 97, 97, 64, true, false, 19)

internal fun wireMessage(kind: String, type: String, payload: String, requestId: Long?, target: InputTargetToken): ByteArray = buildJsonObject {
    put("version", 1)
    put("kind", kind)
    put("type", type)
    put("requestId", requestId?.let(::JsonPrimitive) ?: JsonNull)
    put("contextId", target.contextId)
    put("focusGeneration", target.focusGeneration)
    put("payload", Json.parseToJsonElement(payload))
}.toString().toByteArray()

internal fun testCandidates(): String = """{"candidateRevision":8,"mode":"bulk","items":[{"label":"1","text":"你好","comment":"greeting","spaceBetweenComment":true,"index":31}],"cursorIndex":31,"hasPrev":true,"hasNext":true,"total":-1,"layoutHint":"horizontal","auxiliary":"nihao","tabs":[{"id":91,"text":"Words","selected":true}]}"""

private class ShortReadChannel(private val bytes: ByteArray) : ReadableByteChannel {
    private var position = 0
    private var count = 0
    override fun isOpen() = true
    override fun close() = Unit
    override fun read(destination: ByteBuffer): Int {
        if (position == bytes.size) return -1
        if (++count % 3 == 0) return 0
        val length = minOf(destination.remaining(), 2, bytes.size - position)
        destination.put(bytes, position, length)
        position += length
        return length
    }
}

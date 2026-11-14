package uk.yurin.kons.pipewire

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.pipewire.generated.PipeWireNative as Spa
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class SpaPodCodecTest {
    private val expected = RawVideoFormat(641, 479, 2564, 30, 1)

    @Test
    fun parsesIndependentFixedFormatBytesForBothParameterIds() {
        assertEquals(expected, parse(wireFormat()))
        assertEquals(expected, parse(wireFormat(id = Spa.SPA_PARAM_EnumFormat())))
        assertEquals(expected, parse(wireFormat(properties = requiredProperties() + optionalProperties())))
    }

    @Test
    fun copiesTransientNativeCallbackValuesWithoutRetainingItsArena() {
        val result = Arena.ofConfined().use { arena ->
            val segment = copyTo(arena, wireFormat())
            SpaPodCodec.parseFormat(MemorySegment.ofAddress(segment.address()))
        }
        assertEquals(expected, result)
        assertEquals(2564, result!!.stride)
    }

    @Test
    fun acceptsAbsentFormatAndRejectsOtherObjectAndParameterTypes() {
        assertNull(SpaPodCodec.parseFormat(MemorySegment.NULL))
        assertNull(parse(patch(wireFormat(), 4, Spa.SPA_TYPE_Int())))
        assertNull(parse(patch(wireFormat(), 8, Spa.SPA_TYPE_OBJECT_ParamBuffers())))
        assertNull(parse(wireFormat(id = Spa.SPA_PARAM_Buffers())))
        assertNull(parse(wireFormat(properties = emptyList())))
    }

    @Test
    fun rejectsEveryBoundedTruncationBeforeReadingOutsideTheSegment() {
        assertFailsWith<IllegalArgumentException> { SpaPodCodec.parseFormat(MemorySegment.ofArray(byteArrayOf())) }
        Arena.ofConfined().use { arena ->
            val segment = copyTo(arena, wireFormat())
            for (size in 1 until segment.byteSize().toInt()) {
                assertFailsWith<IllegalArgumentException>("truncated to $size bytes") {
                    SpaPodCodec.parseFormat(segment.asSlice(0, size.toLong()))
                }
            }
        }
    }

    @Test
    fun rejectsUnalignedPointersAndInvalidObjectBodySizes() {
        val bytes = wireFormat()
        Arena.ofConfined().use { arena ->
            val storage = arena.allocate(bytes.size.toLong() + 8, 8)
            val unaligned = storage.asSlice(1, bytes.size.toLong())
            unaligned.copyFrom(MemorySegment.ofArray(bytes))
            assertFailsWith<IllegalArgumentException> { SpaPodCodec.parseFormat(unaligned) }
        }
        for (size in listOf(0, 1, 4, 7, 9, 15, Spa.SPA_POD_MAX_SIZE(), -1)) {
            assertMalformed(patch(bytes, 0, size))
        }
        // An aligned object extent containing only half a property header is still invalid.
        assertMalformed(patch(bytes.copyOf(24), 0, 16))
    }

    @Test
    fun checksPropertyBodyAndPaddingExtentsUsingUnsignedSizes() {
        val bytes = wireFormat()
        for (size in listOf(9, Spa.SPA_POD_MAX_SIZE(), Int.MAX_VALUE, -1)) {
            assertMalformed(patch(bytes, 24, size))
        }
        val unknown = Property(UNKNOWN_KEY, Spa.SPA_TYPE_Bytes(), byteArrayOf(1, 2, 3))
        val padded = wireFormat(properties = requiredProperties() + unknown, padding = 0x5a)
        assertEquals(expected, parse(padded), "padding bytes need not be zero")
        val offset = 16 + requiredProperties().sumOf { paddedSize(16 + it.body.size) }
        assertMalformed(patch(padded, offset + 8, 9))
        assertMalformed(patch(padded.copyOf(padded.size - 1), 0, padded.size - 9))
    }

    @Test
    fun skipsLegalUnknownPropertiesIncludingOddSizedAndEmptyBodies() {
        for (size in 0..17) {
            val unknown = Property(UNKNOWN_KEY, Spa.SPA_TYPE_Bytes(), ByteArray(size) { it.toByte() })
            assertEquals(expected, parse(wireFormat(properties = listOf(unknown) + requiredProperties() + unknown)))
        }
        val unknownChoice = choice(
            Property(UNKNOWN_KEY, Spa.SPA_TYPE_Int(), integers(17)),
            Spa.SPA_CHOICE_Range(),
            values = integers(17, 1, 30),
        )
        assertEquals(expected, parse(wireFormat(properties = requiredProperties() + unknownChoice)))
    }

    @Test
    fun rejectsMissingRequiredAndDuplicateKnownProperties() {
        val properties = requiredProperties()
        for (index in properties.indices) {
            assertNull(parse(wireFormat(properties = properties.filterIndexed { i, _ -> i != index })))
            assertMalformed(wireFormat(properties = properties + properties[index]))
        }
        val optional = optionalProperties().first()
        assertMalformed(wireFormat(properties = properties + optional + optional))
    }

    @Test
    fun rejectsWrongKnownTypesAndNoncanonicalPrimitiveBodySizes() {
        val properties = requiredProperties()
        for (property in properties) {
            val wrongType = if (property.type == Spa.SPA_TYPE_Id()) Spa.SPA_TYPE_Int() else Spa.SPA_TYPE_Id()
            assertMalformed(wireFormat(properties = replace(properties, property.copy(type = wrongType))))
            assertMalformed(wireFormat(properties = replace(properties, property.copy(body = property.body + integers(0)))))
            assertMalformed(wireFormat(properties = replace(properties, property.copy(body = property.body.copyOf(property.body.size - 1)))))
        }
    }

    @Test
    fun rejectsUnsupportedMediaPixelFormatsDimensionsAndRates() {
        val wrongScalars = listOf(
            id(Spa.SPA_FORMAT_mediaType(), Spa.SPA_MEDIA_TYPE_video() + 1),
            id(Spa.SPA_FORMAT_mediaSubtype(), Spa.SPA_MEDIA_SUBTYPE_raw() + 1),
            id(Spa.SPA_FORMAT_VIDEO_format(), Spa.SPA_VIDEO_FORMAT_BGRA() + 1),
        )
        for (property in wrongScalars) {
            assertNull(parse(wireFormat(properties = replace(requiredProperties(), property))))
        }
        for ((width, height) in listOf(0 to 479, 641 to 0, -1 to 479, 641 to -1, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertNull(parse(wireFormat(width, height)), "$width x $height")
        }
        for ((numerator, denominator) in listOf(0 to 1, 30 to 0, 60 to 2, 29 to 1, -1 to 1, 30 to -1)) {
            val rate = Property(Spa.SPA_FORMAT_VIDEO_framerate(), Spa.SPA_TYPE_Fraction(), integers(numerator, denominator))
            assertNull(parse(wireFormat(properties = replace(requiredProperties(), rate))))
        }
    }

    @Test
    fun rejectsColorInterlaceAspectAndMultiviewChangesAndAllModifiers() {
        val properties = requiredProperties() + optionalProperties()
        for (property in optionalProperties()) {
            val modified = patch(property.body, 0, ByteBuffer.wrap(property.body).order(ByteOrder.nativeOrder()).int + 1)
            assertNull(parse(wireFormat(properties = replace(properties, property.copy(body = modified)))))
        }
        val modifier = Property(Spa.SPA_FORMAT_VIDEO_modifier(), Spa.SPA_TYPE_Long(), ByteArray(8))
        assertNull(parse(wireFormat(properties = properties + modifier)), "even a zero modifier requests DMA-BUF semantics")
        val maximumRate = Property(Spa.SPA_FORMAT_VIDEO_maxFramerate(), Spa.SPA_TYPE_Fraction(), integers(60, 1))
        assertNull(parse(wireFormat(properties = properties + maximumRate)))
    }

    @Test
    fun readsFixedNoneChoicesButNeverTreatsAnUnfixedDefaultAsNegotiated() {
        for (property in requiredProperties()) {
            val fixed = choice(property, Spa.SPA_CHOICE_None())
            assertEquals(expected, parse(wireFormat(properties = replace(requiredProperties(), fixed))))
            // libspa permits additional values after the current value even for Choice None.
            val extra = choice(property, Spa.SPA_CHOICE_None(), values = property.body + property.body)
            assertEquals(expected, parse(wireFormat(properties = replace(requiredProperties(), extra))))
            for ((kind, count) in listOf(Spa.SPA_CHOICE_Enum() to 2, Spa.SPA_CHOICE_Range() to 3, Spa.SPA_CHOICE_Step() to 4)) {
                val unfixed = choice(property, kind, values = repeatBytes(property.body, count))
                assertNull(parse(wireFormat(properties = replace(requiredProperties(), unfixed))))
            }
            assertNull(parse(wireFormat(properties = replace(requiredProperties(), choice(property, Spa.SPA_CHOICE_None(), flags = 1)))))
        }
    }

    @Test
    fun rejectsMalformedChoiceHeadersChildTypesSizesCountsAndKinds() {
        val property = requiredProperties()[2]
        for (size in 0 until 16) {
            val short = property.copy(type = Spa.SPA_TYPE_Choice(), body = ByteArray(size))
            assertMalformed(wireFormat(properties = replace(requiredProperties(), short)))
        }
        val fixed = choice(property, Spa.SPA_CHOICE_None())
        val malformedBodies = listOf(
            patch(fixed.body, 0, 99),
            patch(fixed.body, 8, 0),
            patch(fixed.body, 8, -1),
            patch(fixed.body, 8, 3),
            patch(fixed.body, 12, Spa.SPA_TYPE_Int()),
            fixed.body.copyOf(16),
            fixed.body + byteArrayOf(0),
        )
        for (body in malformedBodies) {
            assertMalformed(wireFormat(properties = replace(requiredProperties(), fixed.copy(body = body))))
        }
        for ((kind, count) in listOf(Spa.SPA_CHOICE_None() to 0, Spa.SPA_CHOICE_Enum() to 0, Spa.SPA_CHOICE_Flags() to 0, Spa.SPA_CHOICE_Range() to 2, Spa.SPA_CHOICE_Step() to 3)) {
            val short = choice(property, kind, values = repeatBytes(property.body, count))
            assertMalformed(wireFormat(properties = replace(requiredProperties(), short)))
        }
        val unknown = fixed.copy(key = UNKNOWN_KEY, body = patch(fixed.body, 8, 0))
        assertMalformed(wireFormat(properties = requiredProperties() + unknown))
    }

    @Test
    fun rejectsInvalidBuilderDimensionsAndParsesTheIntBufferBoundary() {
        Arena.ofConfined().use { arena ->
            for ((width, height) in listOf(0 to 1, 1 to 0, -1 to 1, 1 to -1, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE, Int.MAX_VALUE to Int.MAX_VALUE)) {
                assertFailsWith<IllegalArgumentException> { SpaPodCodec.format(arena, width, height) }
                assertFailsWith<IllegalArgumentException> { SpaPodCodec.buffers(arena, width, height) }
            }
        }
        assertEquals(RawVideoFormat(Int.MAX_VALUE / 4, 1, Int.MAX_VALUE - 3, 30, 1), parse(wireFormat(Int.MAX_VALUE / 4, 1)))
    }

    /** Opt-in compiler/header integration: the oracle uses libspa's builder and its own raw parser. */
    @Test
    fun matchesIndependentLibspaBuilderBytesAndParsesItsFormats() {
        assumeTrue(System.getenv("KONS_SPA_POD_FIXTURE") == "1", "KONS_SPA_POD_FIXTURE=1 is not set")
        val source = listOf(
            Path.of("test/fixtures/pipewire/spa-pod-fixture.c"),
            Path.of("kons-base/test/fixtures/pipewire/spa-pod-fixture.c"),
        ).firstOrNull { Files.isRegularFile(it) }?.toAbsolutePath() ?: fail("Missing independent C POD fixture")
        val directory = Files.createTempDirectory("kons-spa-pod-fixture")
        try {
            val log = directory.resolve("command.stderr")
            val cflags = command(listOf("pkg-config", "--cflags", "libspa-0.2"), directory, log)
                .toString(Charsets.UTF_8).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                .flatMap { flag -> if (flag.startsWith("-I")) listOf("-isystem", flag.removePrefix("-I")) else listOf(flag) }
            val executable = directory.resolve("spa-pod-fixture")
            command(listOf("cc", "-std=gnu11", "-Wall", "-Wextra", "-Werror") + cflags +
                listOf(source.toString(), "-o", executable.toString()), directory, log)
            fun fixture(kind: String, width: Int, height: Int): ByteArray =
                command(listOf(executable.toString(), kind, width.toString(), height.toString()), directory, log)
            for ((width, height) in listOf(1 to 1, 641 to 479, 1920 to 1080, Int.MAX_VALUE / 4 to 1, 1 to Int.MAX_VALUE / 4)) {
                Arena.ofConfined().use { arena ->
                    assertContentEquals(fixture("enum-format", width, height), SpaPodCodec.format(arena, width, height).toArray(ValueLayout.JAVA_BYTE))
                    assertContentEquals(fixture("buffers", width, height), SpaPodCodec.buffers(arena, width, height).toArray(ValueLayout.JAVA_BYTE))
                }
                for (kind in listOf("enum-format", "format", "format-none", "format-unknown", "chrome-format")) {
                    assertEquals(RawVideoFormat(width, height, width * 4, 30, 1), parse(fixture(kind, width, height)), kind)
                }
            }
            Arena.ofConfined().use { arena ->
                assertContentEquals(command(listOf(executable.toString(), "header-meta"), directory, log), SpaPodCodec.headerMeta(arena).toArray(ValueLayout.JAVA_BYTE))
            }
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }

    private data class Property(val key: Int, val type: Int, val body: ByteArray, val flags: Int = 0)

    // This test wire writer is independent of production code and uses the documented fixed-width
    // SPA wire grammar, not jextract layout offsets or SpaPodCodec's builder/parser helpers.
    private fun wireFormat(
        width: Int = 641,
        height: Int = 479,
        id: Int = Spa.SPA_PARAM_Format(),
        properties: List<Property> = requiredProperties(width, height),
        padding: Int = 0,
    ): ByteArray {
        val size = 16 + properties.sumOf { paddedSize(16 + it.body.size) }
        val bytes = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())
        bytes.putInt(size - 8).putInt(Spa.SPA_TYPE_Object()).putInt(Spa.SPA_TYPE_OBJECT_Format()).putInt(id)
        for (property in properties) {
            bytes.putInt(property.key).putInt(property.flags).putInt(property.body.size).putInt(property.type).put(property.body)
            while (bytes.position() % 8 != 0) bytes.put(padding.toByte())
        }
        return bytes.array()
    }

    private fun requiredProperties(width: Int = 641, height: Int = 479): List<Property> = listOf(
        id(Spa.SPA_FORMAT_mediaType(), Spa.SPA_MEDIA_TYPE_video()),
        id(Spa.SPA_FORMAT_mediaSubtype(), Spa.SPA_MEDIA_SUBTYPE_raw()),
        id(Spa.SPA_FORMAT_VIDEO_format(), Spa.SPA_VIDEO_FORMAT_BGRA()),
        Property(Spa.SPA_FORMAT_VIDEO_size(), Spa.SPA_TYPE_Rectangle(), integers(width, height)),
        Property(Spa.SPA_FORMAT_VIDEO_framerate(), Spa.SPA_TYPE_Fraction(), integers(30, 1)),
    )

    private fun optionalProperties(): List<Property> = listOf(
        Property(Spa.SPA_FORMAT_VIDEO_views(), Spa.SPA_TYPE_Int(), integers(1)),
        id(Spa.SPA_FORMAT_VIDEO_interlaceMode(), Spa.SPA_VIDEO_INTERLACE_MODE_PROGRESSIVE()),
        Property(Spa.SPA_FORMAT_VIDEO_pixelAspectRatio(), Spa.SPA_TYPE_Fraction(), integers(1, 1)),
        id(Spa.SPA_FORMAT_VIDEO_multiviewMode(), Spa.SPA_VIDEO_MULTIVIEW_MODE_MONO()),
        id(Spa.SPA_FORMAT_VIDEO_multiviewFlags(), Spa.SPA_VIDEO_MULTIVIEW_FLAGS_NONE()),
        id(Spa.SPA_FORMAT_VIDEO_colorRange(), Spa.SPA_VIDEO_COLOR_RANGE_0_255()),
        id(Spa.SPA_FORMAT_VIDEO_colorMatrix(), Spa.SPA_VIDEO_COLOR_MATRIX_RGB()),
        id(Spa.SPA_FORMAT_VIDEO_transferFunction(), Spa.SPA_VIDEO_TRANSFER_SRGB()),
        id(Spa.SPA_FORMAT_VIDEO_colorPrimaries(), Spa.SPA_VIDEO_COLOR_PRIMARIES_BT709()),
    )

    private fun id(key: Int, value: Int): Property = Property(key, Spa.SPA_TYPE_Id(), integers(value))

    private fun choice(property: Property, kind: Int, flags: Int = 0, values: ByteArray = property.body): Property =
        property.copy(type = Spa.SPA_TYPE_Choice(), body = integers(kind, flags, property.body.size, property.type) + values)

    private fun integers(vararg values: Int): ByteArray = ByteBuffer.allocate(values.size * 4).order(ByteOrder.nativeOrder()).apply {
        values.forEach { putInt(it) }
    }.array()

    private fun repeatBytes(bytes: ByteArray, count: Int): ByteArray = ByteArray(bytes.size * count) { bytes[it % bytes.size] }

    private fun replace(properties: List<Property>, replacement: Property): List<Property> =
        properties.map { if (it.key == replacement.key) replacement else it }

    private fun paddedSize(size: Int): Int = (size + 7) and -8

    private fun patch(bytes: ByteArray, offset: Int, value: Int): ByteArray = bytes.copyOf().also {
        ByteBuffer.wrap(it).order(ByteOrder.nativeOrder()).putInt(offset, value)
    }

    private fun copyTo(arena: Arena, bytes: ByteArray): MemorySegment = arena.allocate(bytes.size.toLong(), 8).also {
        it.copyFrom(MemorySegment.ofArray(bytes))
    }

    private fun parse(bytes: ByteArray): RawVideoFormat? = Arena.ofConfined().use { SpaPodCodec.parseFormat(copyTo(it, bytes)) }

    private fun assertMalformed(bytes: ByteArray) {
        assertFailsWith<IllegalArgumentException> { parse(bytes) }
    }

    private fun command(arguments: List<String>, directory: Path, stderr: Path): ByteArray {
        val process = ProcessBuilder(arguments).directory(directory.toFile()).redirectError(stderr.toFile()).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(3, TimeUnit.SECONDS)
            fail("Timed out: ${arguments.joinToString(" ")}")
        }
        val output = process.inputStream.use { it.readBytes() }
        assertEquals(0, process.exitValue(), "${arguments.joinToString(" ")}\n${Files.readString(stderr)}")
        return output
    }

    private companion object {
        const val UNKNOWN_KEY = 0x7f000001
    }
}

package uk.yurin.kons.pipewire

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import uk.yurin.kons.pipewire.generated.PipeWireNative as Spa
import uk.yurin.kons.pipewire.generated.spa_fraction
import uk.yurin.kons.pipewire.generated.spa_meta_header
import uk.yurin.kons.pipewire.generated.spa_pod
import uk.yurin.kons.pipewire.generated.spa_pod_choice
import uk.yurin.kons.pipewire.generated.spa_pod_choice_body
import uk.yurin.kons.pipewire.generated.spa_pod_object
import uk.yurin.kons.pipewire.generated.spa_pod_object_body
import uk.yurin.kons.pipewire.generated.spa_pod_prop
import uk.yurin.kons.pipewire.generated.spa_rectangle

/** The copied, pointer-free result of a fixed BGRA negotiation. Stride is not a Format property. */
internal data class RawVideoFormat(
    val width: Int,
    val height: Int,
    val stride: Int,
    val framerateNumerator: Int,
    val framerateDenominator: Int,
)

/**
 * The deliberately finite SPA dialect used by the MemFd producer: upright, progressive, square-pixel
 * BGRA/sRGB at exactly 30/1, three single-plane buffers, and Header metadata. All offsets and ABI
 * sizes come from the installed jextract layouts. POD sizes exclude their own header; properties
 * include their value's header and advance to the next eight-byte boundary.
 *
 * Builders allocate only in the caller's negotiation arena. Parsing must happen inside the native
 * param callback: no callback pointer or slice is retained in [RawVideoFormat]. The producer must
 * also compare the parsed dimensions with the dimensions of its current capture generation.
 */
internal object SpaPodCodec {
    private val alignment = Spa.SPA_POD_ALIGN().toLong()
    private val podSize = spa_pod.sizeof()
    private val objectSize = spa_pod_object.sizeof()
    private val propertySize = spa_pod_prop.sizeof()
    private val choiceSize = spa_pod_choice.sizeof()
    private val choiceBodySize = spa_pod_choice_body.sizeof()
    private val intSize = Spa.C_INT.byteSize()

    private const val MEDIA_TYPE = 1 shl 0
    private const val MEDIA_SUBTYPE = 1 shl 1
    private const val VIDEO_FORMAT = 1 shl 2
    private const val SIZE = 1 shl 3
    private const val FRAMERATE = 1 shl 4
    private const val MAX_FRAMERATE = 1 shl 5
    private const val VIEWS = 1 shl 6
    private const val INTERLACE = 1 shl 7
    private const val PIXEL_ASPECT = 1 shl 8
    private const val MULTIVIEW = 1 shl 9
    private const val MULTIVIEW_FLAGS = 1 shl 10
    private const val COLOR_RANGE = 1 shl 11
    private const val COLOR_MATRIX = 1 shl 12
    private const val TRANSFER = 1 shl 13
    private const val PRIMARIES = 1 shl 14
    private const val MODIFIER = 1 shl 15
    private const val REQUIRED = MEDIA_TYPE or MEDIA_SUBTYPE or VIDEO_FORMAT or SIZE or FRAMERATE

    fun format(arena: Arena, width: Int, height: Int): MemorySegment {
        requireValidDimensions(width, height)
        val bytes = objectSize + 11 * paddedPropertySize(intSize) +
            paddedPropertySize(spa_rectangle.sizeof()) + 3 * paddedPropertySize(spa_fraction.sizeof())
        return PodBuilder(arena, bytes, Spa.SPA_TYPE_OBJECT_Format(), Spa.SPA_PARAM_EnumFormat()).apply {
            id(Spa.SPA_FORMAT_mediaType(), Spa.SPA_MEDIA_TYPE_video())
            id(Spa.SPA_FORMAT_mediaSubtype(), Spa.SPA_MEDIA_SUBTYPE_raw())
            id(Spa.SPA_FORMAT_VIDEO_format(), Spa.SPA_VIDEO_FORMAT_BGRA())
            rectangle(Spa.SPA_FORMAT_VIDEO_size(), width, height)
            fraction(Spa.SPA_FORMAT_VIDEO_framerate(), 30, 1)
            fraction(Spa.SPA_FORMAT_VIDEO_maxFramerate(), 30, 1)
            int(Spa.SPA_FORMAT_VIDEO_views(), 1)
            id(Spa.SPA_FORMAT_VIDEO_interlaceMode(), Spa.SPA_VIDEO_INTERLACE_MODE_PROGRESSIVE())
            fraction(Spa.SPA_FORMAT_VIDEO_pixelAspectRatio(), 1, 1)
            id(Spa.SPA_FORMAT_VIDEO_multiviewMode(), Spa.SPA_VIDEO_MULTIVIEW_MODE_MONO())
            id(Spa.SPA_FORMAT_VIDEO_multiviewFlags(), Spa.SPA_VIDEO_MULTIVIEW_FLAGS_NONE())
            id(Spa.SPA_FORMAT_VIDEO_colorRange(), Spa.SPA_VIDEO_COLOR_RANGE_0_255())
            id(Spa.SPA_FORMAT_VIDEO_colorMatrix(), Spa.SPA_VIDEO_COLOR_MATRIX_RGB())
            id(Spa.SPA_FORMAT_VIDEO_transferFunction(), Spa.SPA_VIDEO_TRANSFER_SRGB())
            id(Spa.SPA_FORMAT_VIDEO_colorPrimaries(), Spa.SPA_VIDEO_COLOR_PRIMARIES_BT709())
        }.finish()
    }

    fun buffers(arena: Arena, width: Int, height: Int): MemorySegment {
        requireValidDimensions(width, height)
        val stride = width * 4
        val bytes = objectSize + 5 * paddedPropertySize(intSize) +
            paddedPropertySize(choiceBodySize + intSize)
        return PodBuilder(arena, bytes, Spa.SPA_TYPE_OBJECT_ParamBuffers(), Spa.SPA_PARAM_Buffers()).apply {
            int(Spa.SPA_PARAM_BUFFERS_buffers(), 3)
            int(Spa.SPA_PARAM_BUFFERS_blocks(), 1)
            int(Spa.SPA_PARAM_BUFFERS_size(), stride * height)
            int(Spa.SPA_PARAM_BUFFERS_stride(), stride)
            int(Spa.SPA_PARAM_BUFFERS_align(), 16)
            flags(Spa.SPA_PARAM_BUFFERS_dataType(), 1 shl Spa.SPA_DATA_MemFd())
        }.finish()
    }

    fun headerMeta(arena: Arena): MemorySegment = PodBuilder(
        arena,
        objectSize + 2 * paddedPropertySize(intSize),
        Spa.SPA_TYPE_OBJECT_ParamMeta(),
        Spa.SPA_PARAM_Meta(),
    ).apply {
        id(Spa.SPA_PARAM_META_type(), Spa.SPA_META_Header())
        int(Spa.SPA_PARAM_META_size(), Math.toIntExact(spa_meta_header.sizeof()))
    }.finish()

    /**
     * Returns null for absent/unsupported formats; malformed PODs throw [IllegalArgumentException].
     * A native address-only segment is accepted because callbacks carry no allocation extent. Its
     * header is read first and the advertised extent is capped by SPA_POD_MAX_SIZE before widening.
     * Bounded segments are never widened, so truncated fixtures or owned buffers fail before access.
     * Unknown properties are skipped using their checked, padded extent, not a guessed value type.
     */
    fun parseFormat(pointer: MemorySegment): RawVideoFormat? {
        if (pointer.isNative && pointer.address() == 0L) return null
        require(pointer.address() and (alignment - 1) == 0L) { "Unaligned SPA POD" }
        val addressOnly = pointer.isNative && pointer.byteSize() == 0L
        require(addressOnly || pointer.byteSize() >= podSize) { "Truncated SPA POD header" }
        val header = if (addressOnly) pointer.reinterpret(podSize) else pointer.asSlice(0, podSize)
        val bodySize = unsigned(spa_pod.size(header))
        require(bodySize < unsigned(Spa.SPA_POD_MAX_SIZE())) { "SPA POD exceeds the size limit" }
        val totalSize = podSize + bodySize
        require(addressOnly || totalSize <= pointer.byteSize()) { "Truncated SPA POD body" }
        if (spa_pod.type(header) != Spa.SPA_TYPE_Object()) return null
        require(totalSize >= objectSize && totalSize % alignment == 0L) { "Invalid SPA object extent" }
        val pod = if (addressOnly) pointer.reinterpret(totalSize) else pointer.asSlice(0, totalSize)
        val body = spa_pod_object.body(pod)
        if (spa_pod_object_body.type(body) != Spa.SPA_TYPE_OBJECT_Format()) return null
        val id = spa_pod_object_body.id(body)
        if (id != Spa.SPA_PARAM_Format() && id != Spa.SPA_PARAM_EnumFormat()) return null

        var seen = 0
        var supported = true
        var width = 0
        var height = 0
        var offset = objectSize
        while (offset < totalSize) {
            require(totalSize - offset >= propertySize) { "Truncated SPA property header" }
            val property = pod.asSlice(offset, propertySize)
            val valueSize = unsigned(spa_pod.size(spa_pod_prop.value(property)))
            require(valueSize < unsigned(Spa.SPA_POD_MAX_SIZE())) { "SPA property exceeds the size limit" }
            val extent = paddedPropertySize(valueSize)
            require(extent <= totalSize - offset) { "Truncated SPA property value or padding" }
            val value = pod.asSlice(offset + spa_pod_prop.`value$offset`(), podSize + valueSize)
            if (spa_pod.type(value) == Spa.SPA_TYPE_Choice()) validateChoice(value)
            when (spa_pod_prop.key(property)) {
                Spa.SPA_FORMAT_mediaType() -> {
                    seen = mark(seen, MEDIA_TYPE)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_MEDIA_TYPE_video()) && supported
                }
                Spa.SPA_FORMAT_mediaSubtype() -> {
                    seen = mark(seen, MEDIA_SUBTYPE)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_MEDIA_SUBTYPE_raw()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_format() -> {
                    seen = mark(seen, VIDEO_FORMAT)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_FORMAT_BGRA()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_size() -> {
                    seen = mark(seen, SIZE)
                    val position = fixedBodyOffset(value, Spa.SPA_TYPE_Rectangle(), spa_rectangle.sizeof())
                    if (position < 0) {
                        supported = false
                    } else {
                        val rectangle = value.asSlice(position, spa_rectangle.sizeof())
                        width = spa_rectangle.width(rectangle)
                        height = spa_rectangle.height(rectangle)
                    }
                }
                Spa.SPA_FORMAT_VIDEO_framerate() -> {
                    seen = mark(seen, FRAMERATE)
                    supported = matchesFraction(value, 30, 1) && supported
                }
                Spa.SPA_FORMAT_VIDEO_maxFramerate() -> {
                    seen = mark(seen, MAX_FRAMERATE)
                    supported = matchesFraction(value, 30, 1) && supported
                }
                Spa.SPA_FORMAT_VIDEO_views() -> {
                    seen = mark(seen, VIEWS)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Int(), 1) && supported
                }
                Spa.SPA_FORMAT_VIDEO_interlaceMode() -> {
                    seen = mark(seen, INTERLACE)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_INTERLACE_MODE_PROGRESSIVE()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_pixelAspectRatio() -> {
                    seen = mark(seen, PIXEL_ASPECT)
                    supported = matchesFraction(value, 1, 1) && supported
                }
                Spa.SPA_FORMAT_VIDEO_multiviewMode() -> {
                    seen = mark(seen, MULTIVIEW)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_MULTIVIEW_MODE_MONO()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_multiviewFlags() -> {
                    seen = mark(seen, MULTIVIEW_FLAGS)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_MULTIVIEW_FLAGS_NONE()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_colorRange() -> {
                    seen = mark(seen, COLOR_RANGE)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_COLOR_RANGE_0_255()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_colorMatrix() -> {
                    seen = mark(seen, COLOR_MATRIX)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_COLOR_MATRIX_RGB()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_transferFunction() -> {
                    seen = mark(seen, TRANSFER)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_TRANSFER_SRGB()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_colorPrimaries() -> {
                    seen = mark(seen, PRIMARIES)
                    supported = matchesScalar(value, Spa.SPA_TYPE_Id(), Spa.SPA_VIDEO_COLOR_PRIMARIES_BT709()) && supported
                }
                Spa.SPA_FORMAT_VIDEO_modifier() -> {
                    seen = mark(seen, MODIFIER)
                    fixedBodyOffset(value, Spa.SPA_TYPE_Long(), Spa.C_LONG_LONG.byteSize())
                    supported = false // A modifier belongs to DMA-BUF, never this MemFd dialect.
                }
            }
            offset += extent
        }
        if (!supported || seen and REQUIRED != REQUIRED || !validDimensions(width, height)) return null
        return RawVideoFormat(width, height, width * 4, 30, 1)
    }

    private fun mark(seen: Int, bit: Int): Int {
        require(seen and bit == 0) { "Duplicate SPA format property" }
        return seen or bit
    }

    private fun matchesScalar(value: MemorySegment, type: Int, expected: Int): Boolean {
        val offset = fixedBodyOffset(value, type, intSize)
        return offset >= 0 && value.get(Spa.C_INT, offset) == expected
    }

    private fun matchesFraction(value: MemorySegment, numerator: Int, denominator: Int): Boolean {
        val offset = fixedBodyOffset(value, Spa.SPA_TYPE_Fraction(), spa_fraction.sizeof())
        if (offset < 0) return false
        val fraction = value.asSlice(offset, spa_fraction.sizeof())
        return spa_fraction.num(fraction) == numerator && spa_fraction.denom(fraction) == denominator
    }

    private fun fixedBodyOffset(value: MemorySegment, type: Int, size: Long): Long {
        if (spa_pod.type(value) != Spa.SPA_TYPE_Choice()) {
            require(spa_pod.type(value) == type && unsigned(spa_pod.size(value)) == size) {
                "Wrong SPA format property type or size"
            }
            return podSize
        }
        val choice = spa_pod_choice.body(value)
        val child = spa_pod_choice_body.child(choice)
        require(spa_pod.type(child) == type && unsigned(spa_pod.size(child)) == size) {
            "Wrong SPA choice child type or size"
        }
        if (spa_pod_choice_body.type(choice) != Spa.SPA_CHOICE_None() || spa_pod_choice_body.flags(choice) != 0) return -1
        return choiceSize
    }

    private fun validateChoice(value: MemorySegment) {
        val size = unsigned(spa_pod.size(value))
        require(size >= choiceBodySize) { "Truncated SPA choice header" }
        val choice = spa_pod_choice.body(value)
        val child = spa_pod_choice_body.child(choice)
        val childSize = unsigned(spa_pod.size(child))
        val payload = size - choiceBodySize
        require(childSize > 0 && payload % childSize == 0L) { "Invalid SPA choice child extent" }
        val count = payload / childSize
        val minimum = when (spa_pod_choice_body.type(choice)) {
            Spa.SPA_CHOICE_None(), Spa.SPA_CHOICE_Enum(), Spa.SPA_CHOICE_Flags() -> 1
            Spa.SPA_CHOICE_Range() -> 3
            Spa.SPA_CHOICE_Step() -> 4
            else -> throw IllegalArgumentException("Unknown SPA choice kind")
        }
        require(count >= minimum) { "Truncated SPA choice values" }
    }

    private fun validDimensions(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width.toLong() * 4 <= Int.MAX_VALUE.toLong() / height

    private fun requireValidDimensions(width: Int, height: Int) {
        require(validDimensions(width, height)) { "BGRA dimensions must fit a positive SPA Int buffer size" }
    }

    private fun unsigned(value: Int): Long = value.toLong() and 0xffff_ffffL

    private fun paddedPropertySize(bodySize: Long): Long =
        (propertySize + bodySize + alignment - 1) and -alignment

    private class PodBuilder(arena: Arena, bytes: Long, type: Int, id: Int) {
        private val segment = arena.allocate(bytes, alignment)
        private var offset = objectSize

        init {
            spa_pod.size(segment, Math.toIntExact(bytes - podSize))
            spa_pod.type(segment, Spa.SPA_TYPE_Object())
            val body = spa_pod_object.body(segment)
            spa_pod_object_body.type(body, type)
            spa_pod_object_body.id(body, id)
        }

        fun id(key: Int, value: Int) = scalar(key, Spa.SPA_TYPE_Id(), value)
        fun int(key: Int, value: Int) = scalar(key, Spa.SPA_TYPE_Int(), value)

        private fun scalar(key: Int, type: Int, value: Int) {
            val pod = property(key, type, intSize)
            pod.set(Spa.C_INT, podSize, value)
        }

        fun rectangle(key: Int, width: Int, height: Int) {
            val pod = property(key, Spa.SPA_TYPE_Rectangle(), spa_rectangle.sizeof())
            val value = pod.asSlice(podSize, spa_rectangle.sizeof())
            spa_rectangle.width(value, width)
            spa_rectangle.height(value, height)
        }

        fun fraction(key: Int, numerator: Int, denominator: Int) {
            val pod = property(key, Spa.SPA_TYPE_Fraction(), spa_fraction.sizeof())
            val value = pod.asSlice(podSize, spa_fraction.sizeof())
            spa_fraction.num(value, numerator)
            spa_fraction.denom(value, denominator)
        }

        fun flags(key: Int, mask: Int) {
            val pod = property(key, Spa.SPA_TYPE_Choice(), choiceBodySize + intSize)
            val body = spa_pod_choice.body(pod)
            spa_pod_choice_body.type(body, Spa.SPA_CHOICE_Flags())
            val child = spa_pod_choice_body.child(body)
            spa_pod.size(child, Math.toIntExact(intSize))
            spa_pod.type(child, Spa.SPA_TYPE_Int())
            pod.set(Spa.C_INT, choiceSize, mask)
        }

        private fun property(key: Int, type: Int, size: Long): MemorySegment {
            val extent = paddedPropertySize(size)
            val property = segment.asSlice(offset, extent)
            spa_pod_prop.key(property, key)
            val value = property.asSlice(spa_pod_prop.`value$offset`(), podSize + size)
            spa_pod.size(value, Math.toIntExact(size))
            spa_pod.type(value, type)
            offset += extent
            return value
        }

        fun finish(): MemorySegment {
            check(offset == segment.byteSize()) { "SPA builder extent mismatch" }
            return segment
        }
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import uk.yurin.kons.inputmethod.InputMethodErrorCode

internal class FcitxProtocolException(
    val code: InputMethodErrorCode,
    message: String,
) : IOException(message)

internal const val FCITX_MAX_FRAME_BYTES = 1_048_576

/** Channels may return short reads, including a header split over four reads. */
internal class FcitxFrameReader(private val channel: ReadableByteChannel) {
    private val header = ByteBuffer.allocate(Int.SIZE_BYTES)

    /** Null means EOF between frames; EOF inside either part is an invalid frame. */
    fun read(): ByteArray? {
        header.clear()
        if (!fill(header, allowEmptyEof = true)) return null
        header.flip()
        val length = header.int.toLong() and 0xffff_ffffL
        if (length !in 1L..FCITX_MAX_FRAME_BYTES.toLong()) {
            throw FcitxProtocolException(InputMethodErrorCode.InvalidMessage, "Invalid input method frame length")
        }
        val body = ByteBuffer.allocate(length.toInt())
        fill(body, allowEmptyEof = false)
        return body.array()
    }

    private fun fill(buffer: ByteBuffer, allowEmptyEof: Boolean): Boolean {
        while (buffer.hasRemaining()) {
            when (channel.read(buffer)) {
                -1 -> {
                    if (allowEmptyEof && buffer.position() == 0) return false
                    throw FcitxProtocolException(InputMethodErrorCode.InvalidMessage, "Truncated input method frame")
                }
                0 -> Thread.yield()
            }
        }
        return true
    }
}

/** One owner writes complete frames; a short channel write never loses a suffix. */
internal class FcitxFrameWriter(private val channel: WritableByteChannel) {
    private val header = ByteBuffer.allocate(Int.SIZE_BYTES)

    fun write(body: ByteArray) {
        if (body.size !in 1..FCITX_MAX_FRAME_BYTES) {
            throw FcitxProtocolException(InputMethodErrorCode.InvalidMessage, "Invalid input method frame length")
        }
        header.clear()
        header.putInt(body.size)
        header.flip()
        drain(header)
        drain(ByteBuffer.wrap(body))
    }

    private fun drain(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) == 0) Thread.yield()
        }
    }
}

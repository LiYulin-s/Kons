package uk.yurin.wlroots.ffm

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.charset.Charset

/**
 * Small FFM helpers shared by the native wrappers. They deliberately do not
 * own or close memory; ownership stays with the Arena or native object that
 * produced the segment.
 */

/** True when this pointer-shaped segment contains the native NULL address. */
fun MemorySegment.isNullAddress(): Boolean = address() == 0L

/**
 * Reads a NUL-terminated UTF-8 string from a pointer-shaped segment.
 *
 * Returns null for a native NULL pointer. The returned value is copied into
 * the JVM heap; the segment is not retained.
 */
fun MemorySegment.cStringOrNull(
    charset: Charset = Charsets.UTF_8,
): String? {
    if (isNullAddress()) return null
    return reinterpret(Long.MAX_VALUE).getString(0, charset)
}

/** Allocates a NUL-terminated UTF-8 copy of [value] in this arena. */
fun Arena.allocateCString(value: String): MemorySegment =
    allocateFrom(value, Charsets.UTF_8)

/** Returns the native address as an unsigned decimal/hex diagnostic string. */
fun MemorySegment.addressString(): String =
    if (isNullAddress()) "NULL" else "0x" + address().toULong().toString(16)

package uk.yurin.kons.window

/** Stable identity of one mapped window; native addresses are never identities. */
@JvmInline
public value class WindowId(public val value: Long)

package uk.yurin.wlroots

/**
 * Stable identities assigned by the backend. Native allocator addresses may be
 * reused, so they are never used as identities in published state.
 */
@JvmInline
public value class OutputId(public val value: Long)

@JvmInline
public value class ToplevelId(public val value: Long)

@JvmInline
public value class InputDeviceId(public val value: Long)

@JvmInline
public value class SurfaceId(public val value: Long)

package org.jetbrains.skia.impl

import java.lang.ref.Reference

/**
 * Peer for reference counted native object.
 */
abstract class RefCnt : Managed {
    protected constructor(ptr: NativePointer) : super(ptr, _FinalizerHolder.PTR, true)
    protected constructor(ptr: NativePointer, allowClose: Boolean) : super(ptr, _FinalizerHolder.PTR, allowClose)

    /**
     * Number of references on underlying native object.
     */
    val refCount: Int
        get() = try {
            Stats.onNativeCall()
            _nGetRefCount(_ptr)
        } finally {
            Reference.reachabilityFence(this)
        }

    override fun toString() = refCntToString(super.toString(), 0L)

    private object _FinalizerHolder {
        val PTR = _nGetFinalizer()
    }

    companion object {
        @JvmStatic
        external fun _nGetFinalizer(): NativePointer
        @JvmStatic
        external fun _nGetRefCount(ptr: NativePointer): Int
    }
}

internal fun RefCnt.refCntToString(managedString: String, nullPointer: NativePointer) = buildString {
    append(managedString)
    setLength(length - 1)  // remove trailing ')'

    if (_ptr == nullPointer) {
        append(", disposed")
    } else {
        append(", refCount=")
        append(refCount)
    }

    append(')')
}

internal fun RefCnt_nGetFinalizer() = RefCnt._nGetFinalizer()

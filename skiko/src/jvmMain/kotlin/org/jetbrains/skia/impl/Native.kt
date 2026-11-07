package org.jetbrains.skia.impl

import org.jetbrains.skia.ManagedString
import org.jetbrains.skiko.InternalSkikoApi
import java.lang.ref.Reference

typealias NativePointer = Long

@InternalSkikoApi
typealias InteropPointer = java.lang.Object

abstract class Native(ptr: NativePointer) {
    internal var _ptr: NativePointer

    companion object {
        val NullPointer: NativePointer
            get() = 0L
    }

    override fun toString(): String {
        return javaClass.simpleName + "(_ptr=0x" + _ptr.toString(16) + ")"
    }

    override fun equals(other: Any?): Boolean {
        return try {
            if (this === other) return true
            if (null == other) return false
            if (!javaClass.isInstance(other)) return false
            val nOther = other as Native
            if (_ptr == nOther._ptr) true else nativeEquals(nOther)
        } finally {
            Reference.reachabilityFence(this)
            Reference.reachabilityFence(other)
        }
    }

    // FIXME two different pointers might point to equal objects
    override fun hashCode(): Int {
        return java.lang.Long.hashCode(_ptr)
    }

    internal open fun nativeEquals(other: Native?): Boolean {
        return false
    }

    init {
        if (ptr == NullPointer) throw RuntimeException("Can't wrap nullptr")
        _ptr = ptr
    }
}

internal fun reachabilityBarrier(obj: Any?) {
    Reference.reachabilityFence(obj)
}

internal fun getPtr(n: Native?): NativePointer = n?._ptr ?: Native.NullPointer

@Suppress("RETURN_TYPE_MISMATCH") // Hack to pass nulls as InteropPointer
@InternalSkikoApi
open class InteropScope() {
    fun toInterop(string: String?): InteropPointer = string

    fun toInterop(array: ByteArray?): InteropPointer = array
    fun toInteropForResult(array: ByteArray?): InteropPointer = toInterop(array)
    fun InteropPointer.fromInterop(result: ByteArray) {}

    fun toInterop(array: ShortArray?): InteropPointer = array
    fun toInteropForResult(array: ShortArray?): InteropPointer = toInterop(array)
    fun InteropPointer.fromInterop(result: ShortArray) {}

    fun toInterop(array: IntArray?): InteropPointer = array
    fun toInteropForResult(array: IntArray?): InteropPointer = toInterop(array)
    fun InteropPointer.fromInterop(result: IntArray) {}

    fun toInterop(array: LongArray?): InteropPointer = array
    fun InteropPointer.fromInterop(result: LongArray) {}

    fun toInterop(array: FloatArray?): InteropPointer = array
    fun toInteropForResult(array: FloatArray?): InteropPointer = toInterop(array)
    fun InteropPointer.fromInterop(result: FloatArray) {}

    fun toInterop(array: DoubleArray?): InteropPointer = array
    fun toInteropForResult(array: DoubleArray?): InteropPointer = toInterop(array)
    fun InteropPointer.fromInterop(result: DoubleArray) {}

    fun toInterop(array: NativePointerArray?): InteropPointer = array?.backing
    fun toInteropForResult(array: NativePointerArray?): InteropPointer = toInterop(array)
    fun InteropPointer.fromInterop(result: NativePointerArray) {}

    fun toInterop(stringArray: Array<String>?): InteropPointer = stringArray
    fun InteropPointer.fromInteropNativePointerArray(): NativePointerArray =
        NativePointerArray((this as LongArray).size, this)
    inline fun <reified T> InteropPointer.fromInterop(decoder: ArrayInteropDecoder<T>): Array<T> =
        this@fromInterop as Array<T>
    fun toInteropForArraysOfPointers(interopPointers: Array<InteropPointer>): InteropPointer = interopPointers

    // Callbacks
    fun callback(callback: (() -> Unit)?): InteropPointer = callback
    fun intCallback(callback: (() -> Int)?): InteropPointer = callback
    fun nativePointerCallback(callback: (() -> NativePointer)?): InteropPointer = callback
    fun interopPointerCallback(callback: (() -> InteropPointer)?): InteropPointer = callback
    fun booleanCallback(callback: (() -> Boolean)?): InteropPointer = callback

    // Virtual methods
    fun virtual(method: () -> Unit) = callback(method)
    fun virtualInt(method: () -> Int) = intCallback(method)
    fun virtualNativePointer(method: () -> NativePointer) = nativePointerCallback(method)
    fun virtualInteropPointer(method: () -> InteropPointer) = interopPointerCallback(method)
    fun virtualBoolean(method: () -> Boolean) = booleanCallback(method)

    fun release() {}
}

internal object theScope : InteropScope()
internal inline fun <T> interopScope(block: InteropScope.() -> T): T {
    return theScope.block()
}

internal inline fun withResult(result: ByteArray, block: InteropScope.(InteropPointer) -> Unit): ByteArray = interopScope {
    val handle = toInteropForResult(result)
    block(handle)
    handle.fromInterop(result)
    result
}

internal inline fun withNullableResult(result: ByteArray, block: InteropScope.(InteropPointer) -> Boolean): ByteArray? = interopScope {
    val handle = toInteropForResult(result)
    return if (block(handle)) {
        handle.fromInterop(result)
        result
    } else {
        null
    }
}

internal inline fun withResult(result: FloatArray, block: InteropScope.(InteropPointer) -> Unit): FloatArray = interopScope {
    val handle = toInteropForResult(result)
    block(handle)
    handle.fromInterop(result)
    result
}

internal inline fun withNullableResult(result: FloatArray, block: InteropScope.(InteropPointer) -> Boolean): FloatArray? = interopScope {
    val handle = toInteropForResult(result)
    val blockResult = block(handle)
    if (blockResult) {
        handle.fromInterop(result)
        result
    } else {
        null
    }
}

internal inline fun withResult(result: IntArray, block: InteropScope.(InteropPointer) -> Unit): IntArray = interopScope {
    val handle = toInteropForResult(result)
    block(handle)
    handle.fromInterop(result)
    result
}

internal inline fun withNullableResult(result: IntArray, block: InteropScope.(InteropPointer) -> Boolean): IntArray? = interopScope {
    val handle = toInteropForResult(result)
    return if (block(handle)) {
        handle.fromInterop(result)
        result
    } else {
        null
    }
}

internal inline fun withResult(result: ShortArray, block: InteropScope.(InteropPointer) -> Unit): ShortArray = interopScope {
    val handle = toInteropForResult(result)
    block(handle)
    handle.fromInterop(result)
    result
}

internal inline fun withResult(result: DoubleArray, block: InteropScope.(InteropPointer) -> Unit): DoubleArray = interopScope {
    val handle = toInteropForResult(result)
    block(handle)
    handle.fromInterop(result)
    result
}

internal inline fun withResult(result: NativePointerArray, block: InteropScope.(InteropPointer) -> Unit): NativePointerArray = interopScope {
    val handle = toInteropForResult(result)
    block(handle)
    handle.fromInterop(result)
    result
}

/**
 * Creates String from SkString* result and deletes SkString*.
 */
internal inline fun withStringResult(block: () -> NativePointer): String {
    return ManagedString(block()).use { it.toString() }
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun withStringResult(pointer: NativePointer): String {
    return ManagedString(pointer).use { it.toString() }
}

/**
 * Creates String from SkString* result. Caller must ensure pointer to be valid.
 * It is caller responsibility to destroy underlying SkString. Use it if pointer
 * is received from reference (SkString&)
 */
internal inline fun withStringReferenceResult(block: () -> NativePointer): String {
    val string = ManagedString(block(), false)
    return string.toString()
}

internal inline fun withStringReferenceNullableResult(block: () -> NativePointer): String? {
    val ptr = block()
    if (ptr == Native.NullPointer) return null

    val string = ManagedString(ptr, false)
    return string.toString()
}

@InternalSkikoApi
interface ArrayInteropDecoder<T> {
    fun getArrayElement(array: InteropPointer, index: Int): T
    fun getArraySize(array: InteropPointer): Int
    fun disposeArray(array: InteropPointer)
}

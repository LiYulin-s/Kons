package org.jetbrains.skia.impl

class NativePointerArray constructor(size: Int, internal val backing: LongArray) {

    constructor(size: Int) : this(size, LongArray(size))

    operator fun get(index: Int): NativePointer {
        return backing[index]
    }

    operator fun set(index: Int, value: NativePointer) {
        backing[index] = value
    }

    val size: Int
        get() = backing.size
}

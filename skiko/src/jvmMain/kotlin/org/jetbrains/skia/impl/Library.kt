package org.jetbrains.skia.impl

/**
 * Object representing native library containing non-Kotlin part of Skiko.
 */
class Library {
    companion object {
        @JvmStatic
        fun staticLoad() {
            org.jetbrains.skiko.Library.load()
        }

        @JvmStatic
        external fun _nAfterLoad()
    }
}

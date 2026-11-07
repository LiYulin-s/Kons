package org.jetbrains.skia.impl

import java.util.concurrent.ConcurrentHashMap

/**
 * Statistics of native operations.
 */
object Stats {
    var enabled = System.getProperty("skiko.collect.stat")?.toBoolean() ?: false
    var nativeCalls: Long = 0
    var allocated: MutableMap<String, Int> = ConcurrentHashMap()
    fun onNativeCall() {
        if (enabled) nativeCalls++
    }

    fun onAllocated(className: String) {
        if (enabled) allocated.merge(className, 1) { a: Int, b: Int ->
            a + b
        }
    }

    fun onDeallocated(className: String) {
        if (enabled) allocated.merge(className, -1) { a: Int, b: Int ->
            a + b
        }
    }
}

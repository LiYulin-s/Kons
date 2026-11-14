package uk.yurin.kons.portal.notification

import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.JAVA_INT
import org.freedesktop.dbus.FileDescriptor
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.types.Variant

/** Action targets outlive AddNotification, unlike its borrowed received file descriptors. */
internal class NotificationTarget private constructor(
    val variant: Variant<*>,
    private val descriptors: List<Int>,
) : AutoCloseable {
    private var closed = false

    fun copy(): NotificationTarget {
        check(!closed) { "Notification target is closed" }
        return own(variant)
    }

    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        descriptors.forEach { descriptor ->
            try {
                NotificationTargetDescriptors.close(descriptor)
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    companion object {
        fun own(variant: Variant<*>): NotificationTarget {
            if (!containsDescriptor(variant)) return NotificationTarget(variant, emptyList())
            val descriptors = ArrayList<Int>()
            try {
                val owned = copyValue(variant, descriptors) as Variant<*>
                return NotificationTarget(owned, descriptors)
            } catch (error: Throwable) {
                descriptors.forEach { descriptor ->
                    runCatching { NotificationTargetDescriptors.close(descriptor) }.exceptionOrNull()?.let(error::addSuppressed)
                }
                throw error
            }
        }

        private fun containsDescriptor(value: Any?): Boolean = when (value) {
            is FileDescriptor -> true
            is Variant<*> -> containsDescriptor(value.value)
            is Struct -> value.parameters.any(::containsDescriptor)
            is Array<*> -> value.any(::containsDescriptor)
            is List<*> -> value.any(::containsDescriptor)
            is Map<*, *> -> value.any { containsDescriptor(it.key) || containsDescriptor(it.value) }
            else -> false
        }

        private fun copyValue(value: Any?, descriptors: MutableList<Int>): Any? = when (value) {
            is FileDescriptor -> {
                val duplicate = NotificationTargetDescriptors.duplicate(value.intFileDescriptor)
                descriptors += duplicate
                FileDescriptor(duplicate)
            }
            is Variant<*> -> Variant(checkNotNull(copyValue(value.value, descriptors)), value.sig)
            is Struct -> value.parameters.map { copyValue(it, descriptors) }.toTypedArray()
            is Array<*> -> value.map { copyValue(it, descriptors) }.toTypedArray()
            is List<*> -> value.map { copyValue(it, descriptors) }
            is Map<*, *> -> value.entries.associate { copyValue(it.key, descriptors) to copyValue(it.value, descriptors) }
            else -> value
        }
    }
}

/** Linux fcntl is used only for retained handle-valued action parameters, never for icon IO. */
private object NotificationTargetDescriptors {
    private val linker = Linker.nativeLinker()
    private val symbols = linker.defaultLookup()
    private val duplicate = linker.downcallHandle(
        symbols.find("fcntl").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
        Linker.Option.firstVariadicArg(2),
    )
    private val close = linker.downcallHandle(symbols.find("close").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT))

    fun duplicate(descriptor: Int): Int {
        val result = (duplicate.invokeWithArguments(descriptor, 1030, 0) as Number).toInt() // F_DUPFD_CLOEXEC
        check(result >= 0) { "Unable to retain notification action descriptor" }
        return result
    }

    fun close(descriptor: Int) {
        check((close.invokeWithArguments(descriptor) as Number).toInt() == 0) { "Unable to close retained notification action descriptor" }
    }
}

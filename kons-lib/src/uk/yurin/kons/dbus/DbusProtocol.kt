package uk.yurin.kons.dbus

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

class DbusFailure(val name: String, message: String) : RuntimeException(message)

/** Flat method arguments only. Nested protocol values use named dbus-java Struct classes. */
class DbusCall internal constructor(
    val sender: String,
    val path: String,
    val interfaceName: String,
    val member: String,
    val signature: String,
    val values: List<Any?>,
) {
    fun string(index: Int): String = values.getOrNull(index) as? String ?: invalid(index)
    fun objectPath(index: Int): String = (values.getOrNull(index) as? DBusPath)?.path ?: invalid(index)
    fun uint(index: Int): UInt = (values.getOrNull(index) as? UInt32)?.toLong()?.toUInt() ?: invalid(index)

    fun strings(index: Int): List<String> {
        val value = sequence(index)
        if (value.any { it !is String }) invalid(index)
        @Suppress("UNCHECKED_CAST")
        return value as List<String>
    }

    fun options(index: Int): Map<String, Variant<*>> {
        val value = values.getOrNull(index) as? Map<*, *> ?: invalid(index)
        if (value.any { it.key !is String || it.value !is Variant<*> }) invalid(index)
        @Suppress("UNCHECKED_CAST")
        return value as Map<String, Variant<*>>
    }

    private fun sequence(index: Int): List<*> = when (val value = values.getOrNull(index)) {
        is List<*> -> value
        is Array<*> -> value.asList()
        else -> invalid(index)
    }

    private fun invalid(index: Int): Nothing =
        throw DbusFailure("org.freedesktop.DBus.Error.InvalidArgs", "Invalid argument $index to $interfaceName.$member")
}

/** An incoming reply owns its received descriptors; close it after consuming or duplicating them. */
class DbusReply(val signature: String = "", val values: List<Any?> = emptyList()) : AutoCloseable {
    internal var releaseReceived: (() -> Unit)? = null
    override fun close() { releaseReceived?.invoke() }
}

data class DbusMethod(
    val name: String,
    val inputSignature: String,
    val outputSignature: String,
    val inputNames: List<String> = emptyList(),
    val outputNames: List<String> = emptyList(),
    val captureContext: (DbusCall) -> CoroutineContext = { EmptyCoroutineContext },
    val handler: suspend (DbusCall) -> DbusReply,
)

data class DbusSignalSpec(val name: String, val signature: String, val names: List<String> = emptyList())

data class DbusInterface(
    val name: String,
    val methods: List<DbusMethod> = emptyList(),
    val properties: Map<String, Variant<*>> = emptyMap(),
    val signals: List<DbusSignalSpec> = emptyList(),
)

internal class DbusExport(
    val context: CoroutineContext,
    val interfaces: Map<String, DbusInterface>,
    val authorize: (String) -> Unit,
) {
    val methods = interfaces.mapValues { (_, value) -> value.methods.associateBy { it.name } }
    val xml = interfaces.values.joinToString("") { it.introspectionXml() }
}

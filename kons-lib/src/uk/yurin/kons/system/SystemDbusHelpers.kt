// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import kotlinx.coroutines.CancellationException
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DesktopBus

internal const val DBUS_IFACE = "org.freedesktop.DBus"
internal const val DBUS_PATH = "/org/freedesktop/DBus"
internal const val DBUS_PROPERTIES_IFACE = "org.freedesktop.DBus.Properties"
internal const val DBUS_OBJECT_MANAGER_IFACE = "org.freedesktop.DBus.ObjectManager"

internal fun unwrapVariant(raw: Any?): Any? = (raw as? Variant<*>)?.value ?: raw

internal suspend fun readAllDbusProperties(
    bus: DesktopBus,
    destination: String,
    path: String,
    interfaceName: String,
): Map<String, Any?> {
    val reply = bus.call(
        destination = destination,
        path = path,
        interfaceName = DBUS_PROPERTIES_IFACE,
        member = "GetAll",
        signature = "s",
        values = listOf(interfaceName),
    )
    return reply.use { incoming ->
        @Suppress("UNCHECKED_CAST")
        val raw = incoming.values.firstOrNull() as? Map<Any?, Any?> ?: return@use emptyMap()
        raw.entries.mapNotNull { (k, v) ->
            val key = k as? String ?: return@mapNotNull null
            key to unwrapVariant(v)
        }.toMap()
    }
}

internal suspend fun setDbusProperty(
    bus: DesktopBus,
    destination: String,
    path: String,
    interfaceName: String,
    propertyName: String,
    value: Variant<*>,
) {
    bus.call(
        destination = destination,
        path = path,
        interfaceName = DBUS_PROPERTIES_IFACE,
        member = "Set",
        signature = "ssv",
        values = listOf(interfaceName, propertyName, value),
    ).close()
}

internal suspend fun safeHasNameOwner(bus: DesktopBus, busName: String): Boolean =
    try {
        bus.getNameOwner(busName) != null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        false
    }

internal fun anyToString(raw: Any?): String? = unwrapVariant(raw) as? String

internal fun anyToBoolean(raw: Any?): Boolean? = unwrapVariant(raw) as? Boolean

internal fun anyToInt(raw: Any?): Int? = when (val value = unwrapVariant(raw)) {
    is Number -> value.toInt()
    else -> null
}

internal fun anyToUIntPercent(raw: Any?): Int? = when (val value = unwrapVariant(raw)) {
    is Byte -> value.toInt() and 0xFF
    is Number -> value.toInt()
    else -> null
}

internal fun anyToLong(raw: Any?): Long? = when (val value = unwrapVariant(raw)) {
    is Number -> value.toLong()
    else -> null
}

internal fun anyToDouble(raw: Any?): Double? = when (val value = unwrapVariant(raw)) {
    is Number -> value.toDouble()
    else -> null
}

internal fun anyToObjectPath(raw: Any?): String? = when (val value = unwrapVariant(raw)) {
    is DBusPath -> value.path
    is String -> value
    else -> null
}

internal fun anyToObjectPaths(raw: Any?): List<String> = when (val value = unwrapVariant(raw)) {
    is Iterable<*> -> value.mapNotNull(::anyToObjectPath)
    is Array<*> -> value.mapNotNull(::anyToObjectPath)
    else -> emptyList()
}

internal fun anyToBytes(raw: Any?): ByteArray? = when (val value = unwrapVariant(raw)) {
    is ByteArray -> value
    is Array<*> -> ByteArray(value.size) { i -> (value[i] as? Number)?.toByte() ?: 0 }
    is List<*> -> ByteArray(value.size) { i -> (value[i] as? Number)?.toByte() ?: 0 }
    else -> null
}

internal fun anyToNestedStringMap(raw: Any?): Map<String, Any?> {
    val map = unwrapVariant(raw) as? Map<*, *> ?: return emptyMap()
    return map.entries.mapNotNull { (k, v) ->
        val key = k as? String ?: return@mapNotNull null
        key to unwrapVariant(v)
    }.toMap()
}

package uk.yurin.kons.dbus

import java.lang.reflect.Type
import org.freedesktop.dbus.Marshalling

internal fun DbusInterface.introspectionXml(): String = buildString {
    append("<interface name=\"").append(xml(name)).append("\">")
    for (method in methods) {
        append("<method name=\"").append(xml(method.name)).append("\">")
        appendArguments(method.inputSignature, method.inputNames, "in")
        appendArguments(method.outputSignature, method.outputNames, "out")
        append("</method>")
    }
    for ((name, value) in properties) {
        append("<property name=\"").append(xml(name)).append("\" type=\"")
            .append(xml(value.sig)).append("\" access=\"read\"/>")
    }
    for (signal in signals) {
        append("<signal name=\"").append(xml(signal.name)).append("\">")
        appendArguments(signal.signature, signal.names, null)
        append("</signal>")
    }
    append("</interface>")
}

private fun StringBuilder.appendArguments(signature: String, names: List<String>, direction: String?) {
    var offset = 0
    var index = 0
    val type = ArrayList<Type>(1)
    while (offset < signature.length) {
        type.clear()
        val length = Marshalling.getJavaType(signature.substring(offset), type, 1)
        require(length > 0 && type.size == 1) { "Invalid D-Bus declaration signature $signature" }
        append("<arg type=\"").append(xml(signature.substring(offset, offset + length))).append('"')
        names.getOrNull(index)?.let { append(" name=\"").append(xml(it)).append('"') }
        direction?.let { append(" direction=\"").append(it).append('"') }
        append("/>")
        index++
        offset += length
    }
    require(names.isEmpty() || names.size == index) { "D-Bus argument name count differs from signature $signature" }
}

internal fun xml(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

internal const val StandardIntrospection = """<interface name="org.freedesktop.DBus.Peer"><method name="Ping"/><method name="GetMachineId"><arg type="s" name="machine_uuid" direction="out"/></method></interface><interface name="org.freedesktop.DBus.Introspectable"><method name="Introspect"><arg type="s" name="xml_data" direction="out"/></method></interface><interface name="org.freedesktop.DBus.Properties"><method name="Get"><arg type="s" name="interface_name" direction="in"/><arg type="s" name="property_name" direction="in"/><arg type="v" name="value" direction="out"/></method><method name="GetAll"><arg type="s" name="interface_name" direction="in"/><arg type="a{sv}" name="props" direction="out"/></method><method name="Set"><arg type="s" name="interface_name" direction="in"/><arg type="s" name="property_name" direction="in"/><arg type="v" name="value" direction="in"/></method></interface>"""

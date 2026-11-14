package uk.yurin.kons.portal.wire

import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.portal.dialog.PortalChoice
import uk.yurin.kons.portal.dialog.PortalChoiceOption

/** Backend methods return two D-Bus arguments, not a single struct. */
internal data class PortalResponse(
    val response: UInt,
    val results: Map<String, Variant<*>> = emptyMap(),
) {
    fun toReply(): DbusReply = DbusReply("ua{sv}", listOf(UInt32(response.toLong()), results))
}

internal class PortalChoiceOptionWire(
    @field:Position(0) val id: String,
    @field:Position(1) val label: String,
) : Struct()

@JvmSuppressWildcards
internal class PortalChoiceWire(
    @field:Position(0) val id: String,
    @field:Position(1) val label: String,
    @field:Position(2) val options: List<PortalChoiceOptionWire>,
    @field:Position(3) val selected: String,
) : Struct()

internal class PortalChoiceResult(
    @field:Position(0) val id: String,
    @field:Position(1) val value: String,
) : Struct()

internal fun invalidPortalArgument(message: String): Nothing =
    throw DbusFailure("org.freedesktop.portal.Error.InvalidArgument", message)

internal fun portalAccessDenied(): Nothing =
    throw DbusFailure("org.freedesktop.DBus.Error.AccessDenied", "Only the current portal frontend may call this method")

internal inline fun <reified T : Any> Map<String, Variant<*>>.option(name: String): T? {
    val variant = this[name] ?: return null
    val signature = when (T::class) {
        String::class -> "s"
        Boolean::class -> "b"
        else -> error("Use an explicit typed decoder for a structured portal option")
    }
    if (variant.sig != signature || variant.value !is T) invalidPortalArgument("Invalid type for $name")
    return variant.value as T
}

internal fun wireArray(value: Any?): List<*> = when (value) {
    is List<*> -> value
    is Array<*> -> value.asList()
    else -> invalidPortalArgument("Expected a portal array")
}

internal fun wireStruct(value: Any?, size: Int): List<*> {
    val fields = wireArray(if (value is Struct) value.parameters else value)
    if (fields.size != size) invalidPortalArgument("Incorrect portal struct field count")
    return fields
}

internal fun wireString(value: Any?): String = value as? String ?: invalidPortalArgument("Expected a portal string")

internal fun Map<String, Variant<*>>.portalChoices(): List<PortalChoice> {
    val value = this["choices"] ?: return emptyList()
    if (value.sig != "a(ssa(ss)s)") invalidPortalArgument("Invalid type for choices")
    val ids = HashSet<String>()
    return wireArray(value.value).map { entry ->
        val fields = wireStruct(entry, 4)
        val choice = PortalChoiceWire(
            wireString(fields[0]), wireString(fields[1]),
            wireArray(fields[2]).map { option ->
                val optionFields = wireStruct(option, 2)
                PortalChoiceOptionWire(wireString(optionFields[0]), wireString(optionFields[1]))
            },
            wireString(fields[3]),
        )
        if (choice.id.isEmpty() || !ids.add(choice.id)) invalidPortalArgument("Duplicate or empty choice ID")
        if (choice.label.isEmpty()) invalidPortalArgument("Empty choice label")
        val optionIds = HashSet<String>()
        choice.options.forEach {
            if (it.id.isEmpty() || !optionIds.add(it.id)) invalidPortalArgument("Duplicate or empty option ID")
            if (it.label.isEmpty()) invalidPortalArgument("Empty choice option label")
        }
        if (choice.options.isEmpty()) {
            if (choice.selected != "" && choice.selected != "true" && choice.selected != "false") invalidPortalArgument("Invalid boolean choice")
        } else if (choice.selected.isNotEmpty() && choice.selected !in optionIds) {
            invalidPortalArgument("Unknown selected option")
        }
        PortalChoice(choice.id, choice.label, choice.options.map { PortalChoiceOption(it.id, it.label) }, choice.selected)
    }
}

internal fun List<PortalChoice>.encodeSelection(selected: Map<String, String>): List<PortalChoiceResult> {
    if (selected.keys != mapTo(HashSet()) { it.id }) invalidPortalArgument("Incomplete choice selection")
    return map { choice ->
        val value = selected.getValue(choice.id)
        val valid = if (choice.options.isEmpty()) value == "true" || value == "false"
        else choice.options.any { it.id == value }
        if (!valid) invalidPortalArgument("Invalid choice selection")
        PortalChoiceResult(choice.id, value)
    }
}

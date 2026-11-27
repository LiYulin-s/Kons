package uk.yurin.kons.extra.appindicator

import org.freedesktop.dbus.types.Variant

/**
 * Pure parser for `com.canonical.dbusmenu.GetLayout` recursive tuples `(ia{sv}av)`.
 */
object DbusMenuParser {
    fun parseLayoutRoot(rawNode: Any?): List<TrayMenuNode> {
        val root = parseNode(rawNode) ?: return emptyList()
        return cleanMenuItems(root.children)
    }

    fun parseNode(raw: Any?): TrayMenuNode? {
        val parts = unwrapTuple(raw) ?: return null
        if (parts.size < 3) return null
        val id = (parts[0] as? Number)?.toInt() ?: return null
        val props = extractPropertyMap(parts[1])
        val rawChildren = extractList(parts[2])

        val type = props.string("type").orEmpty()
        val isSeparator = type.equals("separator", ignoreCase = true)
        val visible = props.boolean("visible", default = true)
        val enabled = props.boolean("enabled", default = true)
        val label = stripMnemonic(props.string("label").orEmpty())
        val toggleType = props.string("toggle-type").orEmpty()
        val toggleState = props.int("toggle-state", default = -1)
        val iconName = props.string("icon-name")?.takeIf { it.isNotBlank() }

        val children = rawChildren.mapNotNull { child ->
            val unwrapped = if (child is Variant<*>) child.value else child
            parseNode(unwrapped)
        }

        return TrayMenuNode(
            id = id,
            label = label,
            enabled = enabled,
            visible = visible,
            isSeparator = isSeparator,
            toggleType = toggleType,
            toggleState = toggleState,
            iconName = iconName,
            children = cleanMenuItems(children),
        )
    }

    /** Strips GTK/Qt single-underscore mnemonics (`_Open` -> `Open`) while preserving escaped `__` -> `_`. */
    fun stripMnemonic(raw: String): String {
        if ('_' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '_') {
                if (i + 1 < raw.length && raw[i + 1] == '_') {
                    out.append('_')
                    i += 2
                } else {
                    i += 1
                }
            } else {
                out.append(c)
                i += 1
            }
        }
        return out.toString().trim()
    }

    internal fun cleanMenuItems(items: List<TrayMenuNode>): List<TrayMenuNode> {
        val visible = items.filter { it.visible && (it.isSeparator || it.label.isNotBlank() || it.children.isNotEmpty()) }
        val result = ArrayList<TrayMenuNode>(visible.size)
        for (item in visible) {
            if (item.isSeparator) {
                if (result.isEmpty() || result.last().isSeparator) continue
            }
            result += item
        }
        while (result.isNotEmpty() && result.last().isSeparator) {
            result.removeAt(result.lastIndex)
        }
        return result
    }

    private fun unwrapTuple(raw: Any?): List<Any?>? {
        val value = if (raw is Variant<*>) raw.value else raw
        return when (value) {
            is Array<*> -> value.asList()
            is List<*> -> value
            else -> null
        }
    }

    private fun extractPropertyMap(raw: Any?): Map<String, Any?> {
        val value = if (raw is Variant<*>) raw.value else raw
        val map = value as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, Any?>(map.size)
        for ((k, v) in map) {
            val key = k as? String ?: continue
            out[key] = if (v is Variant<*>) v.value else v
        }
        return out
    }

    private fun extractList(raw: Any?): List<Any?> {
        val value = if (raw is Variant<*>) raw.value else raw
        return when (value) {
            is List<*> -> value
            is Array<*> -> value.asList()
            else -> emptyList()
        }
    }

    private fun Map<String, Any?>.string(key: String): String? = this[key] as? String
    private fun Map<String, Any?>.boolean(key: String, default: Boolean): Boolean = (this[key] as? Boolean) ?: default
    private fun Map<String, Any?>.int(key: String, default: Int): Int = (this[key] as? Number)?.toInt() ?: default
}

// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.inputmethod

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uk.yurin.kons.inputmethod.fcitx.InputConfigAddress
import uk.yurin.kons.inputmethod.fcitx.InputConfigScope
import uk.yurin.kons.inputmethod.fcitx.RawConfig
import uk.yurin.kons.inputmethod.fcitx.ConfigDescriptor
import uk.yurin.kons.inputmethod.fcitx.ConfigDescriptor.ConfigList.ConfigListValue
import uk.yurin.kons.inputmethod.fcitx.ConfigType

/**
 * Editable draft of one native cfg/desc pair returned by `get-config`.
 * Unknown nodes, comments and child order survive every edit: [apply] clones
 * the whole cfg tree and only rewrites the leaves the descriptor claims.
 * List fields replace only their numeric children; fields absent from the
 * original cfg are written only after the user actually changes them, so a
 * clean apply never invents nodes.
 */
internal class InputMethodConfigDraft(
    val cfg: RawConfig,
    val topLevel: ConfigDescriptor.ConfigTopLevelDef,
) {
    val fields: List<ConfigFieldDraft> =
        topLevel.values.map { ConfigFieldDraft.of(it, cfg, topLevel.customTypes) }

    /** The first field failing its native constraint, or null when the draft applies cleanly. */
    fun firstInvalid(): ConfigFieldDraft? = fields.firstOrNull { it.validate() != null }

    /** Clones [cfg] and applies the draft. The source tree is never mutated. */
    fun apply(): RawConfig {
        val result = cfg.deepCopy()
        fields.forEach { it.applyTo(result) }
        return result
    }

    companion object {
        fun of(cfg: RawConfig, desc: RawConfig): Result<InputMethodConfigDraft> =
            ConfigDescriptor.parseTopLevel(desc).mapCatching { InputMethodConfigDraft(cfg, it) }
    }
}

internal sealed class ConfigFieldDraft {
    abstract val descriptor: ConfigDescriptor<*, *>

    val name: String get() = descriptor.name

    /** Native fields without a description are displayed by their option name. */
    val title: String
        get() = descriptor.description?.takeUnless { it.isBlank() } ?: name

    val tooltip: String? get() = descriptor.tooltip?.takeUnless { it.isBlank() }

    /** Constraint failure text for Apply; null when the current value is legal. */
    abstract fun validate(): String?

    /** True when the user changed the value away from the loaded cfg. */
    abstract val dirty: Boolean

    /**
     * Writes this field under [parent]. Absent untouched nodes stay absent
     * unless [force] requests a fully populated element subtree (new list
     * elements serialise every default instead of an empty group).
     */
    abstract fun applyTo(parent: RawConfig, force: Boolean = false)

    companion object {
        fun of(
            descriptor: ConfigDescriptor<*, *>,
            container: RawConfig?,
            customTypes: List<ConfigDescriptor.ConfigCustomTypeDef>,
        ): ConfigFieldDraft {
            val node = container?.findByName(descriptor.name)
            return when (descriptor) {
                is ConfigDescriptor.ConfigBool -> BoolDraft(descriptor, node)
                is ConfigDescriptor.ConfigInt -> IntDraft(descriptor, node)
                is ConfigDescriptor.ConfigString -> StringDraft(descriptor, node)
                is ConfigDescriptor.ConfigKey -> KeyDraft(descriptor, node)
                is ConfigDescriptor.ConfigEnum -> EnumDraft(descriptor, node)
                is ConfigDescriptor.ConfigCustom -> {
                    val def = descriptor.customTypeDef
                        ?: customTypes.firstOrNull { it.name == descriptor.ty.typeName }
                    if (def != null) {
                        CustomDraft(descriptor, node, def, customTypes)
                    } else {
                        // A custom type without its definition keeps its raw tree.
                        RawDraft(descriptor, node, default = null)
                    }
                }
                is ConfigDescriptor.ConfigEnumList -> EnumListDraft(descriptor, node)
                is ConfigDescriptor.ConfigList -> ListDraft(descriptor, node, customTypes)
                is ConfigDescriptor.ConfigExternal -> ExternalDraft(descriptor)
                is ConfigDescriptor.ConfigRaw ->
                    RawDraft(descriptor, node, default = descriptor.defaultValue)
            }
        }
    }
}

internal class BoolDraft(
    override val descriptor: ConfigDescriptor.ConfigBool,
    node: RawConfig?,
) : ConfigFieldDraft() {
    private val original = node?.value?.equals("True", ignoreCase = true) ?: descriptor.defaultValue ?: false
    var value by mutableStateOf(original)
    override val dirty get() = value != original
    override fun validate(): String? = null
    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        // Boolean options serialize as the native "True"/"False" tokens.
        parent.getOrCreate(name).value = if (value) "True" else "False"
    }
}

internal class IntDraft(
    override val descriptor: ConfigDescriptor.ConfigInt,
    node: RawConfig?,
) : ConfigFieldDraft() {
    private val present = node != null
    private val original = node?.value ?: descriptor.defaultValue?.toString() ?: ""
    var text by mutableStateOf(original)
    override val dirty get() = text != original

    /** Keeps the entered text even when invalid so Apply can report it. */
    fun parsed(): Int? = text.trim().toIntOrNull()

    override fun validate(): String? {
        if (!dirty && !present) return null
        val value = parsed() ?: return "$title must be an integer"
        descriptor.intMin?.let { if (value < it) return "$title must be at least $it" }
        descriptor.intMax?.let { if (value > it) return "$title must be at most $it" }
        return null
    }

    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        parent.getOrCreate(name).value = text.trim()
    }
}

internal class StringDraft(
    override val descriptor: ConfigDescriptor.ConfigString,
    node: RawConfig?,
) : ConfigFieldDraft() {
    private val original = node?.value ?: descriptor.defaultValue ?: ""
    var text by mutableStateOf(original)
    override val dirty get() = text != original
    override fun validate(): String? = null
    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        parent.getOrCreate(name).value = text
    }
}

internal class KeyDraft(
    override val descriptor: ConfigDescriptor.ConfigKey,
    node: RawConfig?,
) : ConfigFieldDraft() {
    private val present = node != null
    private val original = node?.value ?: descriptor.defaultValue ?: ""
    var text by mutableStateOf(original)
    override val dirty get() = text != original

    override fun validate(): String? {
        if (!dirty && !present) return null
        return keyConstraintError(
            text.trim(),
            allowModifierOnly = descriptor.allowModifierOnly == true,
            allowModifierLess = descriptor.allowModifierLess == true,
        )?.let { "$title: $it" }
    }

    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        parent.getOrCreate(name).value = text.trim()
    }
}

internal class EnumDraft(
    override val descriptor: ConfigDescriptor.ConfigEnum,
    node: RawConfig?,
) : ConfigFieldDraft() {
    private val original = node?.value ?: descriptor.defaultValue ?: ""
    /** The wire enum value, never the translated EnumI18n label. */
    var value by mutableStateOf(original)
    override val dirty get() = value != original

    /** Display label for [entry], translated when EnumI18n covers this index. */
    fun label(entry: String): String {
        val index = descriptor.entries.indexOf(entry)
        return descriptor.entriesI18n?.getOrNull(index)?.takeUnless { it.isBlank() } ?: entry
    }

    val currentLabel: String get() = label(value)

    override fun validate(): String? =
        if (dirty && value !in descriptor.entries) "$title is not one of its enum values" else null

    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        parent.getOrCreate(name).value = value
    }
}

/** A `$`-joined custom group whose descriptor fields recurse one cfg level. */
internal class CustomDraft(
    override val descriptor: ConfigDescriptor.ConfigCustom,
    node: RawConfig?,
    val definition: ConfigDescriptor.ConfigCustomTypeDef,
    customTypes: List<ConfigDescriptor.ConfigCustomTypeDef>,
) : ConfigFieldDraft() {
    val fields: List<ConfigFieldDraft> =
        definition.values.map { of(it, node, customTypes) }

    override val dirty get() = fields.any { it.dirty }
    override fun validate(): String? = fields.firstNotNullOfOrNull { it.validate() }

    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        val target = parent.getOrCreate(name)
        fields.forEach { it.applyTo(target, force) }
    }
}

/** An External node is not a writable value; Apply leaves its cfg subtree untouched. */
internal class ExternalDraft(
    override val descriptor: ConfigDescriptor.ConfigExternal,
) : ConfigFieldDraft() {
    val uri: String? get() = descriptor.uri?.takeUnless { it.isBlank() }
    override val dirty get() = false
    override fun validate(): String? = null
    override fun applyTo(parent: RawConfig, force: Boolean) = Unit
}

/**
 * Value editor for a native type without specialized semantics (Optional,
 * Color, Version, I18NString, unknown names, or a custom type missing its
 * definition). Edits node values recursively while keeping the whole raw
 * subtree, including unknown children.
 */
internal class RawDraft(
    override val descriptor: ConfigDescriptor<*, *>,
    node: RawConfig?,
    default: RawConfig?,
) : ConfigFieldDraft() {
    val tree = RawTreeDraft(node ?: default ?: RawConfig(descriptor.name, ""))
    override val dirty get() = tree.dirty
    override fun validate(): String? = tree.validate()

    override fun applyTo(parent: RawConfig, force: Boolean) {
        val draft = tree
        if (!dirty && !force) return
        val target = parent.getOrCreate(name)
        target.value = draft.value
        target.subItems = draft.serializedChildren()
    }
}

/** Recursive value editor bound to one raw cfg node. */
internal class RawTreeDraft(private val node: RawConfig) {
    var name by mutableStateOf(node.name)
    var value by mutableStateOf(node.value)
    val children = mutableStateListOf<RawTreeDraft>().apply {
        node.subItems?.forEach { add(RawTreeDraft(it)) }
    }
    private val originalChildren = children.toList()

    val dirty: Boolean get() = name != node.name || value != node.value ||
        children.size != originalChildren.size ||
        children.indices.any { children[it] !== originalChildren[it] || children[it].dirty }

    fun addChild(): RawTreeDraft {
        var name = "Value"
        var suffix = 1
        while (children.any { it.name == name }) name = "Value${suffix++}"
        return RawTreeDraft(RawConfig(name, "")).also(children::add)
    }

    fun validate(): String? {
        for (index in children.indices) {
            val child = children[index]
            if (child.name.isBlank()) return "Native child names cannot be empty"
            for (previous in 0 until index) {
                if (children[previous].name == child.name) return "Duplicate native child: ${child.name}"
            }
            child.validate()?.let { return it }
        }
        return null
    }

    fun serialize(name: String): RawConfig =
        RawConfig(name, node.comment, value, serializedChildren())

    fun serializedChildren(): Array<RawConfig>? =
        if (children.isEmpty() && node.subItems == null) null
        else Array(children.size) { children[it].serialize(children[it].name) }
}

internal class ListDraft(
    override val descriptor: ConfigDescriptor.ConfigList,
    node: RawConfig?,
    private val customTypes: List<ConfigDescriptor.ConfigCustomTypeDef>,
) : ConfigFieldDraft() {
    val elements = mutableStateListOf<ListElementDraft>().apply {
        val initial = node ?: descriptor.raw?.findByName("DefaultValue")
        initial?.subItems
            ?.filter { it.name.toIntOrNull() != null }
            ?.sortedBy { it.name.toInt() }
            ?.forEach { add(elementOf(descriptor.ty.subtype, it, descriptor.listConstrain, customTypes)) }
        if (initial == null) descriptor.defaultValue?.forEachIndexed { index, value ->
            val source = when (value) {
                is ConfigListValue.BoolValue -> RawConfig(index.toString(), value.value)
                is ConfigListValue.IntValue -> RawConfig(index.toString(), value.value.toString())
                is ConfigListValue.KeyValue -> RawConfig(index.toString(), value.value)
                is ConfigListValue.StringValue -> RawConfig(index.toString(), value.value)
                is ConfigListValue.RawValue -> value.value
            }
            add(elementOf(descriptor.ty.subtype, source, descriptor.listConstrain, customTypes))
        }
    }
    private val original = elements.toList()

    /** Numeric children serialised in display order; unknown siblings are untouched. */
    private fun serializeElements(): List<RawConfig> =
        elements.mapIndexed { index, element -> element.serialize(index) }

    override val dirty: Boolean
        get() = elements.size != original.size ||
            elements.indices.any { elements[it] !== original[it] || elements[it].dirty }

    fun move(index: Int, delta: Int) {
        val target = index + delta
        if (index !in elements.indices || target !in elements.indices) return
        elements.add(target, elements.removeAt(index))
    }

    fun remove(index: Int) {
        if (index in elements.indices) elements.removeAt(index)
    }

    fun add() {
        elements.add(elementOf(descriptor.ty.subtype, null, descriptor.listConstrain, customTypes))
    }

    override fun validate(): String? {
        elements.forEachIndexed { index, element ->
            element.validate()?.let { return "$title #${index + 1}: $it" }
        }
        return null
    }

    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        replaceElements(parent.getOrCreate(name))
    }

    fun replaceElements(target: RawConfig) {
        // Ordered numeric children are replaced wholesale; non-numeric
        // unknown children stay in place after the rewritten list.
        val preserved = target.subItems?.filter { it.name.toIntOrNull() == null }.orEmpty()
        target.subItems = (serializeElements() + preserved).toTypedArray()
    }

    companion object {
        fun elementOf(
            subtype: ConfigType<*>,
            node: RawConfig?,
            constrain: RawConfig?,
            customTypes: List<ConfigDescriptor.ConfigCustomTypeDef>,
        ): ListElementDraft = when (subtype) {
            ConfigType.TyBool -> ListElementDraft.BoolElement(node)
            ConfigType.TyInt -> ListElementDraft.IntElement(
                node,
                constrain?.findByName("IntMin")?.value?.toIntOrNull(),
                constrain?.findByName("IntMax")?.value?.toIntOrNull(),
            )
            ConfigType.TyKey -> ListElementDraft.KeyElement(
                node,
                constrain?.findByName("AllowModifierOnly")?.value.equals("True", ignoreCase = true),
                constrain?.findByName("AllowModifierLess")?.value.equals("True", ignoreCase = true),
            )
            ConfigType.TyEnum, ConfigType.TyString -> ListElementDraft.TextElement(node)
            is ConfigType.TyCustom -> {
                val def = customTypes.firstOrNull { it.name == subtype.typeName }
                if (def != null) {
                    ListElementDraft.CustomElement(node, def, customTypes)
                } else {
                    ListElementDraft.RawElement(node)
                }
            }
            is ConfigType.TyList -> ListElementDraft.NestedListElement(subtype, node, constrain, customTypes)
            // Unsupported native element types retain an editable raw subtree.
            else -> ListElementDraft.RawElement(node)
        }
    }
}

internal class EnumListDraft(
    override val descriptor: ConfigDescriptor.ConfigEnumList,
    node: RawConfig?,
) : ConfigFieldDraft() {
    class Entry(val value: String, val source: RawConfig?)
    val elements = mutableStateListOf<Entry>().apply {
        val initial = node ?: descriptor.raw?.findByName("DefaultValue")
        initial?.subItems
            ?.filter { it.name.toIntOrNull() != null }
            ?.sortedBy { it.name.toInt() }
            ?.forEach { add(Entry(it.value, it)) }
        if (initial == null) descriptor.defaultValue?.forEach { add(Entry(it, null)) }
    }
    private val original = elements.toList()
    override val dirty get() = elements.size != original.size || elements.indices.any { elements[it] !== original[it] }

    fun label(entry: String): String {
        val index = descriptor.entries.indexOf(entry)
        return descriptor.entriesI18n?.getOrNull(index)?.takeUnless { it.isBlank() } ?: entry
    }

    fun add(entry: String) {
        if (entry in descriptor.entries && elements.none { it.value == entry }) elements.add(Entry(entry, null))
    }

    fun move(index: Int, delta: Int) {
        val target = index + delta
        if (index !in elements.indices || target !in elements.indices) return
        elements.add(target, elements.removeAt(index))
    }

    fun remove(index: Int) {
        if (index in elements.indices) elements.removeAt(index)
    }

    override fun validate(): String? =
        elements.firstOrNull { it !in original && it.value !in descriptor.entries }
            ?.let { "$title contains a value outside its enum entries: ${it.value}" }

    override fun applyTo(parent: RawConfig, force: Boolean) {
        if (!dirty && !force) return
        replaceElements(parent.getOrCreate(name))
    }

    fun replaceElements(target: RawConfig) {
        val preserved = target.subItems?.filter { it.name.toIntOrNull() == null }.orEmpty()
        // Enum lists store wire values as ordered numeric children.
        target.subItems = (
            elements.mapIndexed { index, entry -> copyListNode(entry.source, index, entry.value) } + preserved
            ).toTypedArray()
    }
}

private fun copyListNode(source: RawConfig?, index: Int, value: String): RawConfig = RawConfig(
    index.toString(), source?.comment.orEmpty(), value,
    source?.subItems?.let { items -> Array(items.size) { items[it].deepCopy() } },
)

internal sealed class ListElementDraft {
    abstract val dirty: Boolean
    abstract fun validate(): String?
    abstract fun serialize(index: Int): RawConfig

    class TextElement(private val node: RawConfig?) : ListElementDraft() {
        private val original = node?.value.orEmpty()
        var text by mutableStateOf(original)
        override val dirty get() = text != original
        override fun validate(): String? = null
        override fun serialize(index: Int) = copyListNode(node, index, text)
    }

    class BoolElement(private val node: RawConfig?) : ListElementDraft() {
        private val original = node?.value.equals("True", ignoreCase = true)
        var value by mutableStateOf(original)
        override val dirty get() = value != original
        override fun validate(): String? = null
        override fun serialize(index: Int) = copyListNode(node, index, if (value) "True" else "False")
    }

    class IntElement(private val node: RawConfig?, private val min: Int?, private val max: Int?) : ListElementDraft() {
        private val original = node?.value.orEmpty()
        var text by mutableStateOf(original)
        override val dirty get() = text != original
        override fun validate(): String? {
            val value = text.trim().toIntOrNull() ?: return "must be an integer"
            min?.let { if (value < it) return "must be at least $it" }
            max?.let { if (value > it) return "must be at most $it" }
            return null
        }
        override fun serialize(index: Int) = copyListNode(node, index, text.trim())
    }

    class KeyElement(
        private val node: RawConfig?,
        private val allowModifierOnly: Boolean,
        private val allowModifierLess: Boolean,
    ) : ListElementDraft() {
        private val original = node?.value.orEmpty()
        var text by mutableStateOf(original)
        override val dirty get() = text != original
        override fun validate(): String? =
            keyConstraintError(text.trim(), allowModifierOnly, allowModifierLess)
        override fun serialize(index: Int) = copyListNode(node, index, text.trim())
    }

    class CustomElement(
        private val node: RawConfig?,
        definition: ConfigDescriptor.ConfigCustomTypeDef,
        customTypes: List<ConfigDescriptor.ConfigCustomTypeDef>,
    ) : ListElementDraft() {
        val fields = definition.values.map { ConfigFieldDraft.of(it, node, customTypes) }
        override val dirty get() = fields.any { it.dirty }
        override fun validate(): String? = fields.firstNotNullOfOrNull { it.validate() }
        override fun serialize(index: Int): RawConfig {
            val result = copyListNode(node, index, node?.value.orEmpty())
            fields.forEach { it.applyTo(result, force = node == null) }
            return result
        }
    }

    class NestedListElement(
        type: ConfigType.TyList,
        private val node: RawConfig?,
        constrain: RawConfig?,
        customTypes: List<ConfigDescriptor.ConfigCustomTypeDef>,
    ) : ListElementDraft() {
        private val descriptor = ConfigDescriptor.parse(RawConfig("Items", arrayOf(
            RawConfig("Type", ConfigType.pretty(type)), *(constrain?.subItems ?: emptyArray()),
        ))).getOrThrow()
        val field: ConfigFieldDraft = when (val descriptor = descriptor) {
            is ConfigDescriptor.ConfigList -> ListDraft(descriptor, node, customTypes)
            is ConfigDescriptor.ConfigEnumList -> EnumListDraft(descriptor, node)
            else -> error("Nested list descriptor is not a list")
        }
        override val dirty get() = field.dirty
        override fun validate(): String? = field.validate()
        override fun serialize(index: Int): RawConfig {
            val result = copyListNode(node, index, node?.value.orEmpty())
            when (val field = field) {
                is ListDraft -> field.replaceElements(result)
                is EnumListDraft -> field.replaceElements(result)
                else -> error("Nested list draft is not a list")
            }
            return result
        }
    }

    class RawElement(node: RawConfig?) : ListElementDraft() {
        val tree = RawTreeDraft(node ?: RawConfig("", "", "", null))
        override val dirty get() = tree.dirty
        override fun validate(): String? = tree.validate()
        override fun serialize(index: Int): RawConfig = tree.serialize(index.toString())
    }
}

/** Modifier tokens the native key parser strips anywhere before the key name. */
private val KeyModifierTokens = listOf(
    "Control+", "Alt+", "Shift+", "Super+", "Hyper+",
    "CTRL_", "ALT_", "SHIFT_", "SUPER_", "HYPER_",
)

private val ModifierKeyNames = setOf(
    "Control_L", "Control_R", "Alt_L", "Alt_R", "Shift_L", "Shift_R",
    "Super_L", "Super_R", "Hyper_L", "Hyper_R", "Meta_L", "Meta_R",
)

/**
 * Mirrors the native modifier checks: without AllowModifierLess the value
 * needs at least one modifier; without AllowModifierOnly the remaining key
 * name may not itself be a modifier keysym. Key-name validity stays with the
 * native validation so unknown keysyms are never silently rewritten here.
 */
internal fun keyConstraintError(
    text: String,
    allowModifierOnly: Boolean,
    allowModifierLess: Boolean,
): String? {
    if (text.isEmpty()) return null
    var remainder = 0
    for (token in KeyModifierTokens) {
        val found = text.indexOf(token)
        if (found >= 0 && found + token.length > remainder) remainder = found + token.length
    }
    val keyName = text.substring(remainder)
    if (keyName.isEmpty()) return "must end with a key name"
    if (remainder == 0 && !allowModifierLess) return "requires a modifier"
    if (keyName in ModifierKeyNames && !allowModifierOnly) return "cannot be a modifier-only key"
    return null
}

/** Exact External URIs routed to a real writable form; every other URI stays inert. */
internal fun externalConfigTarget(uri: String): InputConfigAddress? = when (uri) {
    "fcitx://config/addon/chttrans" ->
        InputConfigAddress(InputConfigScope.Addon, name = "chttrans")
    "fcitx://config/addon/punctuation/punctuationmap/zh_CN" ->
        InputConfigAddress(InputConfigScope.Subconfig, name = "punctuation", path = "punctuationmap/zh_CN")
    else -> null
}

/** Refuses to apply an enabled-method list that would leave the group empty. */
internal fun validatedEnabledMethods(ids: List<String>): List<String>? =
    ids.distinct().takeIf { it.isNotEmpty() }

internal fun <T> List<T>.moved(index: Int, delta: Int): List<T> {
    val target = index + delta
    if (index !in indices || target !in indices) return this
    return toMutableList().apply { add(target, removeAt(index)) }
}

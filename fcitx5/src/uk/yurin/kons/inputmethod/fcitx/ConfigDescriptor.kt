/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 *
 * Kons modification (2026-11-14): directly adapted utils/config/ConfigDescriptor.kt
 * without Parcelable or Arrow. Retained source desc trees and constraints,
 * preserved unsupported native types/default trees, reported malformed scalar
 * defaults through Result, and removed the Android table-manager hint.
 */
package uk.yurin.kons.inputmethod.fcitx

import kotlinx.serialization.Serializable
import uk.yurin.kons.inputmethod.fcitx.ConfigDescriptor.ConfigList.ConfigListValue

@Serializable
sealed class ConfigDescriptor<T, U> {
    abstract val name: String
    // `type` is reserved in JSON serialization, so we use `ty` instead
    abstract val ty: ConfigType<T>
    abstract val description: String?
    abstract val defaultValue: U?
    abstract val tooltip: String?

    /** Original desc subtree, not cfg values. Treat it as read-only or use [RawConfig.deepCopy]. */
    abstract val raw: RawConfig?

    @Serializable
    data class ConfigTopLevelDef(
        val name: String,
        val values: List<ConfigDescriptor<*, *>>,
        val customTypes: List<ConfigCustomTypeDef>,
        val raw: RawConfig? = null
    )

    @Serializable
    data class ConfigCustomTypeDef(
        val name: String,
        val values: List<ConfigDescriptor<*, *>>,
        val raw: RawConfig? = null
    )

    @Serializable
    data class ConfigInt(
        override val name: String,
        override val description: String? = null,
        override val defaultValue: Int? = null,
        override val tooltip: String? = null,
        val intMax: Int?,
        val intMin: Int?,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyInt, Int>() {
        override val ty: ConfigType<ConfigType.TyInt>
            get() = ConfigType.TyInt
    }

    @Serializable
    data class ConfigString(
        override val name: String,
        override val description: String? = null,
        override val defaultValue: String? = null,
        override val tooltip: String? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyString, String>() {
        override val ty: ConfigType<ConfigType.TyString>
            get() = ConfigType.TyString
    }

    @Serializable
    data class ConfigBool(
        override val name: String,
        override val description: String? = null,
        override val defaultValue: Boolean? = null,
        override val tooltip: String? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyBool, Boolean>() {
        override val ty: ConfigType<ConfigType.TyBool>
            get() = ConfigType.TyBool
    }

    @Serializable
    data class ConfigKey(
        override val name: String,
        override val description: String? = null,
        override val defaultValue: String? = null,
        override val tooltip: String? = null,
        val allowModifierOnly: Boolean? = null,
        val allowModifierLess: Boolean? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyKey, String>() {
        override val ty: ConfigType<ConfigType.TyKey>
            get() = ConfigType.TyKey
    }

    @Serializable
    data class ConfigEnum(
        override val name: String,
        override val description: String? = null,
        override val defaultValue: String? = null,
        override val tooltip: String? = null,
        val entries: List<String>,
        val entriesI18n: List<String>?,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyEnum, String>() {
        override val ty: ConfigType<ConfigType.TyEnum>
            get() = ConfigType.TyEnum
    }

    @Serializable
    data class ConfigCustom(
        override val name: String,
        override val ty: ConfigType.TyCustom,
        override val description: String? = null,
        override val tooltip: String? = null,
        // Filled for top-level custom fields in parseTopLevel; all definitions
        // remain available in ConfigTopLevelDef.customTypes for nested fields.
        var customTypeDef: ConfigCustomTypeDef? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyCustom, Nothing>() {
        override val defaultValue: Nothing?
            get() = null
    }

    @Serializable
    data class ConfigList(
        override val name: String,
        override val ty: ConfigType.TyList,
        override val description: String? = null,
        override val tooltip: String? = null,
        override val defaultValue: List<ConfigListValue>? = null,
        /** Native recursive constraints; retain their complete subtree. */
        val listConstrain: RawConfig? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyList, List<ConfigListValue>>() {
        @Serializable
        sealed interface ConfigListValue {
            @Serializable
            data class BoolValue(val value: Boolean) : ConfigListValue
            @Serializable
            data class IntValue(val value: Int) : ConfigListValue
            @Serializable
            data class KeyValue(val value: String) : ConfigListValue
            @Serializable
            data class StringValue(val value: String) : ConfigListValue
            /** Native custom/nested defaults must not be flattened to strings. */
            @Serializable
            data class RawValue(val value: RawConfig) : ConfigListValue
        }
    }

    /** Specialized [ConfigList] for enum; values are native entries, not translated labels. */
    @Serializable
    data class ConfigEnumList(
        override val name: String,
        override val description: String? = null,
        override val defaultValue: List<String>? = null,
        override val tooltip: String? = null,
        val entries: List<String>,
        val entriesI18n: List<String>?,
        val listConstrain: RawConfig? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyList, List<String>>() {
        override val ty: ConfigType<ConfigType.TyList>
            get() = ConfigType.TyList(ConfigType.TyEnum)
    }

    @Serializable
    data class ConfigExternal(
        override val name: String,
        override val description: String? = null,
        override val tooltip: String? = null,
        val uri: String? = null,
        val knownType: ETy? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyExternal, Nothing>() {
        enum class ETy {
            PinyinDict,
            Punctuation,
            QuickPhrase,
            Chttrans,
            TableGlobal,
            PinyinCustomPhrase,
            RimeUserDataDir
        }

        override val ty: ConfigType<ConfigType.TyExternal>
            get() = ConfigType.TyExternal
        override val defaultValue: Nothing?
            get() = null
    }

    /** A real native descriptor without specialized Kotlin value semantics. */
    @Serializable
    data class ConfigRaw(
        override val name: String,
        override val ty: ConfigType.TyRaw,
        override val description: String? = null,
        override val defaultValue: RawConfig? = null,
        override val tooltip: String? = null,
        override val raw: RawConfig? = null
    ) : ConfigDescriptor<ConfigType.TyRaw, RawConfig>()

    companion object : ConfigParser<RawConfig, ConfigDescriptor<*, *>> {
        private val RawConfig.type: Result<ConfigType<*>>?
            get() {
                val type = findByName("Type")?.value
                if (type == "String" && findByName("IsEnum")?.value == "True") {
                    return Result.success(ConfigType.TyEnum)
                }
                return type?.let { ConfigType.parse(it) }
            }
        private val RawConfig.description
            get() = findByName("Description")?.value
        private val RawConfig.defaultValue
            get() = findByName("DefaultValue")?.value
        private val RawConfig.enum
            get() = findByName("Enum")?.subItems?.map { it.value }
        private val RawConfig.enumI18n
            get() = findByName("EnumI18n")?.subItems?.map { it.value }
        private val RawConfig.intMin
            get() = findByName("IntMin")?.let { integer(this, "IntMin", it.value) }
        private val RawConfig.intMax
            get() = findByName("IntMax")?.let { integer(this, "IntMax", it.value) }
        private val RawConfig.tooltip
            get() = findByName("Tooltip")?.value

        sealed class ParseException(message: String) : Exception(message) {
            data class NoTypeExist(val config: RawConfig) :
                ParseException("Missing Type in descriptor ${config.name}")
            data class NoEnumFound(val config: RawConfig) :
                ParseException("Missing Enum in descriptor ${config.name}")
            data class BadFormDesc(val config: RawConfig) :
                ParseException("Missing top-level configuration descriptor")
            data class BadValue(val config: RawConfig, val field: String, val value: String) :
                ParseException("Invalid $field in descriptor ${config.name}: $value")
        }

        override fun parse(raw: RawConfig): Result<ConfigDescriptor<*, *>> = runCatching {
            val type = raw.type ?: throw ParseException.NoTypeExist(raw)
            val ty = type.getOrElse { error ->
                if (error !is ConfigType.Companion.UnknownConfigTypeException) throw error
                ConfigType.TyRaw(raw["Type"].value)
            }
            when (ty) {
                ConfigType.TyBool -> ConfigBool(
                    raw.name,
                    raw.description,
                    raw.defaultValue?.let { boolean(raw, "DefaultValue", it) },
                    raw.tooltip,
                    raw
                )
                is ConfigType.TyCustom -> ConfigCustom(
                    raw.name,
                    ty,
                    raw.description,
                    raw.tooltip,
                    raw = raw
                )
                ConfigType.TyEnum -> ConfigEnum(
                    raw.name,
                    raw.description,
                    raw.defaultValue,
                    raw.tooltip,
                    raw.enum ?: throw ParseException.NoEnumFound(raw),
                    raw.enumI18n,
                    raw
                )
                ConfigType.TyInt -> ConfigInt(
                    raw.name,
                    raw.description,
                    raw.defaultValue?.let { integer(raw, "DefaultValue", it) },
                    raw.tooltip,
                    raw.intMax,
                    raw.intMin,
                    raw
                )
                ConfigType.TyKey -> ConfigKey(
                    raw.name,
                    raw.description,
                    raw.defaultValue,
                    raw.tooltip,
                    raw.findByName("AllowModifierOnly")?.let { boolean(raw, "AllowModifierOnly", it.value) },
                    raw.findByName("AllowModifierLess")?.let { boolean(raw, "AllowModifierLess", it.value) },
                    raw
                )
                is ConfigType.TyList -> if (ty.subtype == ConfigType.TyEnum) {
                    ConfigEnumList(
                        raw.name,
                        raw.description,
                        raw.findByName("DefaultValue")?.subItems?.map { it.value },
                        raw.tooltip,
                        raw.enum ?: throw ParseException.NoEnumFound(raw),
                        raw.enumI18n,
                        raw.findByName("ListConstrain"),
                        raw
                    )
                } else {
                    ConfigList(
                        raw.name,
                        ty,
                        raw.description,
                        raw.tooltip,
                        raw.findByName("DefaultValue")?.subItems?.map { ele ->
                            when (ty.subtype) {
                                ConfigType.TyBool -> ConfigListValue.BoolValue(
                                    boolean(raw, "DefaultValue/${ele.name}", ele.value)
                                )
                                ConfigType.TyInt -> ConfigListValue.IntValue(
                                    integer(raw, "DefaultValue/${ele.name}", ele.value)
                                )
                                ConfigType.TyKey -> ConfigListValue.KeyValue(ele.value)
                                ConfigType.TyString -> ConfigListValue.StringValue(ele.value)
                                else -> ConfigListValue.RawValue(ele)
                            }
                        },
                        raw.findByName("ListConstrain"),
                        raw
                    )
                }
                ConfigType.TyString -> ConfigString(
                    raw.name,
                    raw.description,
                    raw.defaultValue,
                    raw.tooltip,
                    raw
                )
                ConfigType.TyExternal -> ConfigExternal(
                    raw.name,
                    raw.description,
                    raw.tooltip,
                    raw.findByName("External")?.value,
                    when (raw.name) {
                        "DictManager" -> ConfigExternal.ETy.PinyinDict
                        "Punctuation" -> ConfigExternal.ETy.Punctuation
                        "QuickPhrase", "Editor" -> ConfigExternal.ETy.QuickPhrase
                        "Chttrans" -> ConfigExternal.ETy.Chttrans
                        "TableGlobal" -> ConfigExternal.ETy.TableGlobal
                        "CustomPhrase" -> ConfigExternal.ETy.PinyinCustomPhrase
                        "UserDataDir" -> ConfigExternal.ETy.RimeUserDataDir
                        else -> null
                    },
                    raw
                )
                is ConfigType.TyRaw -> ConfigRaw(
                    raw.name,
                    ty,
                    raw.description,
                    raw.findByName("DefaultValue"),
                    raw.tooltip,
                    raw
                )
            }
        }

        fun parseTopLevel(raw: RawConfig): Result<ConfigTopLevelDef> = runCatching {
            val topLevel = raw.subItems?.firstOrNull() ?: throw ParseException.BadFormDesc(raw)
            val customTypeDef = raw.subItems?.drop(1)?.mapNotNull { definition ->
                definition.subItems?.map { parse(it).getOrThrow() }
                    ?.let { parsed -> ConfigCustomTypeDef(definition.name, parsed, definition) }
            } ?: emptyList()
            val topDesc = topLevel.subItems?.map {
                val parsed = parse(it).getOrThrow()
                if (parsed is ConfigCustom) {
                    parsed.customTypeDef = customTypeDef.find { cTy ->
                        cTy.name == parsed.ty.typeName
                    }
                }
                parsed
            } ?: emptyList()
            ConfigTopLevelDef(topLevel.name, topDesc, customTypeDef, raw)
        }

        private fun integer(raw: RawConfig, field: String, value: String): Int =
            value.toIntOrNull() ?: throw ParseException.BadValue(raw, field, value)

        private fun boolean(raw: RawConfig, field: String, value: String): Boolean = when {
            value.equals("True", ignoreCase = true) -> true
            value.equals("False", ignoreCase = true) -> false
            else -> throw ParseException.BadValue(raw, field, value)
        }
    }
}

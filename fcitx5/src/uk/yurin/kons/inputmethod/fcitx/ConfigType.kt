/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 *
 * Kons modification (2026-11-14): ported utils/config/ConfigType.kt without
 * Parcelable or Arrow. Added a raw type representation for descriptors whose
 * native types have no specialized model; strict type parsing still fails for
 * unknown names rather than guessing their value semantics.
 */
package uk.yurin.kons.inputmethod.fcitx

import kotlinx.serialization.Serializable

@Serializable
sealed class ConfigType<T> {
    @Serializable
    data object TyInt : ConfigType<TyInt>()

    @Serializable
    data object TyString : ConfigType<TyString>()

    @Serializable
    data object TyBool : ConfigType<TyBool>()

    @Serializable
    data object TyKey : ConfigType<TyKey>()

    @Serializable
    data object TyEnum : ConfigType<TyEnum>()

    @Serializable
    data object TyExternal : ConfigType<TyExternal>()

    @Serializable
    data class TyCustom(val typeName: String) : ConfigType<TyCustom>()

    @Serializable
    data class TyList(val subtype: ConfigType<*>) : ConfigType<TyList>()

    /** Preserves a native type name without treating its value as another type. */
    @Serializable
    data class TyRaw(val typeName: String) : ConfigType<TyRaw>()

    companion object : ConfigParser<String, ConfigType<*>> {
        data class UnknownConfigTypeException(val type: String) :
            Exception("Unknown Fcitx configuration type: $type")

        override fun parse(raw: String): Result<ConfigType<*>> = when (raw) {
            "Integer" -> Result.success(TyInt)
            "String" -> Result.success(TyString)
            "Boolean" -> Result.success(TyBool)
            "Key" -> Result.success(TyKey)
            "Enum" -> Result.success(TyEnum)
            "External" -> Result.success(TyExternal)
            else -> when {
                raw.startsWith("List|") -> parse(raw.drop(5)).map(::TyList)
                raw.contains("$") -> Result.success(TyCustom(raw))
                else -> Result.failure(UnknownConfigTypeException(raw))
            }
        }

        fun pretty(raw: ConfigType<*>): String = when (raw) {
            TyBool -> "Boolean"
            is TyCustom -> raw.typeName
            TyEnum -> "Enum"
            TyInt -> "Integer"
            TyKey -> "Key"
            is TyList -> "List|${pretty(raw.subtype)}"
            TyString -> "String"
            TyExternal -> "External"
            is TyRaw -> raw.typeName
        }
    }
}

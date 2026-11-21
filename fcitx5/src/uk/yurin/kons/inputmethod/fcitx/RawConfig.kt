/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 *
 * Source: fcitx5-android/fcitx5-android@eb5b50216e70484a009933d9519db76005f1faf3
 * app/src/main/java/org/fcitx/fcitx5/android/core/Types.kt
 * Kons modification (2026-11-14): remove Parcelable, preserve the ordered tree,
 * add deep copying, and retain this native representation inside the Fcitx adapter.
 */
package uk.yurin.kons.inputmethod.fcitx

import kotlinx.serialization.Serializable

/**
 * A complete native cfg or desc tree. Child order, comments, unknown nodes and
 * the distinction between null and empty children are retained. Descriptors
 * describe values; they are not a replacement tree to serialize when saving.
 */
@Serializable
data class RawConfig(
    val name: String,
    val comment: String,
    var value: String,
    var subItems: Array<RawConfig>? = arrayOf()
) {
    constructor(name: String, value: String) : this(name, "", value, null)
    constructor(name: String, v: Boolean) : this(name, "", if (v) "True" else "False", null)
    constructor(subItems: Array<RawConfig>) : this("", "", "", subItems)
    constructor(name: String, subItems: Array<RawConfig>) : this(name, "", "", subItems)
    constructor() : this("", "", "", arrayOf())

    operator fun get(name: String) = findByName(name)!!

    fun findByName(name: String): RawConfig? {
        return subItems?.find { it.name == name }
    }

    fun getOrCreate(name: String): RawConfig {
        val items = subItems
        return if (items == null) {
            RawConfig(name, "", "", null).also {
                subItems = arrayOf(it)
            }
        } else {
            items.find { it.name == name }
                ?: RawConfig(name, "", "", null).also {
                    subItems = items + it
                }
        }
    }

    /** Copies every child so editing a draft cannot mutate its source tree. */
    fun deepCopy(): RawConfig = copy(
        subItems = subItems?.let { items -> Array(items.size) { items[it].deepCopy() } }
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as RawConfig

        if (name != other.name) return false
        if (comment != other.comment) return false
        if (value != other.value) return false
        if (subItems != null) {
            if (other.subItems == null) return false
            if (!subItems.contentEquals(other.subItems)) return false
        } else if (other.subItems != null) return false

        return true
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + comment.hashCode()
        result = 31 * result + value.hashCode()
        result = 31 * result + (subItems?.contentHashCode() ?: 0)
        return result
    }
}


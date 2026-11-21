/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 *
 * Kons modification (2026-11-14): ported utils/config/ConfigParser.kt;
 * replaced Arrow Either with Kotlin Result.
 */
package uk.yurin.kons.inputmethod.fcitx

interface ConfigParser<I, O> {
    fun parse(raw: I): Result<O>
}

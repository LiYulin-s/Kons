package org.jetbrains.skia

import java.util.Locale

internal fun <R> commonSynchronized(lock: Any, block: () -> R): R = synchronized(lock, block)

internal fun defaultLanguageTag(): String = Locale.getDefault().toLanguageTag()

typealias Pattern = java.util.regex.Pattern

typealias Matcher = java.util.regex.Matcher

internal fun compilePattern(regex: String): Pattern = Pattern.compile(regex)

annotation class ExternalSymbolName(val name: String)

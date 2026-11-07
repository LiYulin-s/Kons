package org.jetbrains.skiko

internal inline fun <R> maybeSynchronized(lock: Any, block: () -> R): R =
    synchronized(lock, block)

fun currentNanoTime(): Long = System.nanoTime()

@file:JvmName("MainUIDispatcher_awtKt")

package org.jetbrains.skiko

import kotlinx.coroutines.CoroutineDispatcher
import uk.yurin.wlroots.WlrootsBackend

/** JVM ABI required by Compose; delays and dispatch run on the Wayland event loop. */
val MainUIDispatcher: CoroutineDispatcher
    get() = WlrootsBackend.currentDispatcher

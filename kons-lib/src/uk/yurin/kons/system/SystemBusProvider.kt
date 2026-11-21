// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.yurin.kons.dbus.DesktopBus

/**
 * Owns one shared connection to the Linux system D-Bus for system control hosts.
 * Connection failures degrade gracefully so headless/isolated test runs never fail startup.
 */
internal class SystemBusProvider(
    private val busFactory: () -> DesktopBus = { DesktopBus.connectSystem() },
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private var attempted = false
    @Volatile
    private var cachedBus: DesktopBus? = null
    @Volatile
    var lastError: String? = null
        private set

    suspend fun getOrConnect(): DesktopBus? = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext null
        synchronized(lock) {
            if (attempted) return@withContext cachedBus
            attempted = true
            try {
                val created = busFactory()
                if (closed.get()) {
                    runCatching { created.close() }
                    return@withContext null
                }
                cachedBus = created
                lastError = null
                return@withContext created
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                lastError = error.message ?: "System D-Bus unavailable"
                return@withContext null
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val current = synchronized(lock) {
            val prev = cachedBus
            cachedBus = null
            prev
        }
        runCatching { current?.close() }
    }
}

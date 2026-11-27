// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharedFlow
import uk.yurin.kons.scope.AudioControls
import uk.yurin.kons.scope.BluetoothControls
import uk.yurin.kons.scope.NetworkControls
import uk.yurin.kons.scope.PowerControls
import uk.yurin.kons.scope.SystemControls

/**
 * Session owner for all host system control backends (`NetworkManager`, `BlueZ`,
 * `PipeWire/WirePlumber`, `UPower/PowerProfiles/logind`).
 */
class SystemControlsHost internal constructor(
    parentScope: CoroutineScope,
    private val busProvider: SystemBusProvider,
) : SystemControls, AutoCloseable {
    constructor(parentScope: CoroutineScope) : this(parentScope, SystemBusProvider())
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val hostScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + job)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private val networkHost = NetworkManagerHost(hostScope, busProvider)
    private val bluetoothHost = BluetoothHost(hostScope, busProvider)
    private val audioHost = PipeWireAudioHost(hostScope)
    private val powerHost = PowerHost(hostScope, busProvider)

    override val network: NetworkControls get() = networkHost
    override val bluetooth: BluetoothControls get() = bluetoothHost
    override val audio: AudioControls get() = audioHost
    override val power: PowerControls get() = powerHost
    val sessionEvents: SharedFlow<SessionPowerEvent> get() = powerHost.sessionEvents

    fun setLockedHint(locked: Boolean) = powerHost.setLockedHint(locked)

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        networkHost.start()
        bluetoothHost.start()
        audioHost.start()
        powerHost.start()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        networkHost.close()
        bluetoothHost.close()
        audioHost.close()
        powerHost.close()
        busProvider.close()
        job.cancel()
    }

    suspend fun awaitClosed() {
        networkHost.awaitClosed()
        bluetoothHost.awaitClosed()
        audioHost.awaitClosed()
        powerHost.awaitClosed()
        job.join()
    }
}

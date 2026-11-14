package uk.yurin.kons.portal.control

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.support.PortalBusClient
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.support.PrivatePortalClients

class ShellPortalControlTest {
    @Test
    fun concurrentExternalEnsureCallsShareTheRealBackendStartupAndCannotRestartAfterClose() = controlTest { bus, scope ->
        val entered = CompletableFuture<Unit>()
        val release = CompletableFuture<Unit>()
        val opens = AtomicInteger()
        val backend = PortalBackendService(scope, PortalDialogHost(scope), connectionFactory = {
            opens.incrementAndGet()
            entered.complete(Unit)
            release.get(30, TimeUnit.SECONDS)
            bus.connect()
        })
        val control = ShellPortalControlService(scope, backend::start, bus::connect)
        try {
            control.start().getOrThrow()
            val clients = PrivatePortalClients.start(bus)
            fun ensure(client: PortalBusClient) = client.command("call") {
                put("destination", ShellPortalControlService.ServiceName)
                put("path", ShellPortalControlService.ObjectPath)
                put("interface", ShellPortalControlService.Interface)
                put("member", "EnsurePortal")
            }
            val first = ensure(clients.frontend)
            val second = ensure(clients.stranger)
            withContext(Dispatchers.IO) { entered.get(30, TimeUnit.SECONDS) }
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)
            assertEquals(1, opens.get())
            release.complete(Unit)
            assertEquals("", first.await().signature)
            assertEquals("", second.await().signature)
            assertEquals(PortalBackendState.Running, backend.state.value)
            assertEquals(1, opens.get())
            assertTrue(activateRunningKonsPortal(bus::connect).isSuccess)
            assertEquals(1, opens.get(), "Activation must not start another backend or compositor")

            withContext(scope.coroutineContext) { control.close() }
            control.awaitClosed()
            val failed = activateRunningKonsPortal(bus::connect)
            assertTrue(failed.isFailure, "A missing shell control must not succeed merely because a backend name exists")
            assertEquals(PortalBackendState.Running, backend.state.value)
            assertTrue(control.start().isFailure)
        } finally {
            release.complete(Unit)
            withContext(scope.coroutineContext + NonCancellable) { control.close(); backend.close() }
            withContext(NonCancellable) { control.awaitClosed(); backend.awaitClosed() }
        }
    }

    @Test
    fun existingControlOwnerIsNeverReplacedAndMissingShellActivationFails() = controlTest { bus, scope ->
        assertTrue(activateRunningKonsPortal(bus::connect).exceptionOrNull() is DbusFailure)
        val backend = PortalBackendService(scope, PortalDialogHost(scope), connectionFactory = bus::connect)
        val first = ShellPortalControlService(scope, backend::start, bus::connect)
        val second = ShellPortalControlService(scope, backend::start, bus::connect)
        try {
            first.start().getOrThrow()
            val observer = bus.connect()
            val owner = withContext(Dispatchers.IO) { observer.getNameOwner(ShellPortalControlService.ServiceName) }
            val conflict = second.start().exceptionOrNull()
            assertEquals("org.freedesktop.DBus.Error.NameExists", (conflict as DbusFailure).name)
            assertEquals(owner, withContext(Dispatchers.IO) { observer.getNameOwner(ShellPortalControlService.ServiceName) })
            assertTrue(activateRunningKonsPortal(bus::connect).isSuccess)
            assertEquals(PortalBackendState.Running, backend.state.value)
            withContext(scope.coroutineContext) { backend.close() }
            backend.awaitClosed()
            assertTrue(activateRunningKonsPortal(bus::connect).isFailure, "Closed backend must not be silently reconstructed")
        } finally {
            withContext(scope.coroutineContext + NonCancellable) { second.close(); first.close(); backend.close() }
            withContext(NonCancellable) { second.awaitClosed(); first.awaitClosed(); backend.awaitClosed() }
        }
    }

    @Test
    fun closeDuringConnectionAcquisitionReleasesTheLateConnectionWithoutPublishingControl() = controlTest { bus, scope ->
        val entered = CompletableFuture<Unit>()
        val release = CompletableFuture<Unit>()
        val backend = PortalBackendService(scope, PortalDialogHost(scope), connectionFactory = bus::connect)
        val control = ShellPortalControlService(scope, backend::start) {
            entered.complete(Unit)
            release.get(30, TimeUnit.SECONDS)
            bus.connect()
        }
        try {
            val starting = scope.async { control.start() }
            withContext(Dispatchers.IO) { entered.get(30, TimeUnit.SECONDS) }
            withContext(scope.coroutineContext) { control.close() }
            assertTrue(starting.await().isFailure)
            release.complete(Unit)
            control.awaitClosed()
            val observer = bus.connect()
            assertNull(withContext(Dispatchers.IO) { observer.getNameOwner(ShellPortalControlService.ServiceName) })
            assertEquals(PortalBackendState.Idle, backend.state.value)
            assertTrue(control.start().isFailure)
        } finally {
            release.complete(Unit)
            withContext(scope.coroutineContext + NonCancellable) { control.close(); backend.close() }
            withContext(NonCancellable) { control.awaitClosed(); backend.awaitClosed() }
        }
    }
}

private fun controlTest(block: suspend (PrivatePortalBus, CoroutineScope) -> Unit) = runBlocking {
    withTimeout(60_000) {
        val bus = PrivatePortalBus.start()
        val dispatcher = Executors.newSingleThreadExecutor { task -> Thread(task, "portal-control-owner") }.asCoroutineDispatcher()
        val job = SupervisorJob()
        val scope = CoroutineScope(dispatcher + job)
        try {
            block(bus, scope)
        } finally {
            withContext(NonCancellable) {
                job.cancelAndJoin()
                dispatcher.close()
                withContext(Dispatchers.IO) { bus.close() }
            }
        }
    }
}

package uk.yurin.kons.portal.settings

import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.support.PortalBusClient
import uk.yurin.kons.portal.support.PortalSettingsSignal
import uk.yurin.kons.portal.support.PortalWireMessage
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.support.PrivatePortalClients

class SettingsPortalTest {
    @Test
    fun realWireFiltersNamespacesAndReportsOnlySupportedAppearanceSettings() = settingsWireTest {
        val expected = mapOf(
            "color-scheme" to JsonPrimitive(1), "contrast" to JsonPrimitive(0), "reduced-motion" to JsonPrimitive(0),
            "accent-color" to JsonArray(listOf(JsonPrimitive(0.25), JsonPrimitive(0.5), JsonPrimitive(0.75))),
        )
        for (filters in listOf(emptyList(), listOf(""), listOf("*"), listOf(AppearanceNamespace), listOf("org.freedesktop.*"), listOf("wrong", "org.*"))) {
            val result = call("ReadAll", "as", JsonArray(listOf(JsonArray(filters.map(::JsonPrimitive)))))
            assertEquals("a{sa{sv}}", result.signature)
            assertEquals<Map<String, JsonElement>>(mapOf(AppearanceNamespace to kotlinx.serialization.json.JsonObject(expected)), result.values.single().jsonObject)
        }
        for (filter in listOf("org.freedesktop.appear*", "org.*.appearance", "org.freedesktop.appearance.*", "wrong")) {
            val result = call("ReadAll", "as", JsonArray(listOf(JsonArray(listOf(JsonPrimitive(filter))))))
            assertTrue(result.values.single().jsonObject.isEmpty(), "Unsupported namespace pattern must not broaden access: $filter")
        }
        for ((key, value) in expected) {
            val result = read(key)
            assertEquals("v", result.signature)
            assertEquals(value, result.values.single())
        }
        for ((namespace, key) in listOf("wrong" to "color-scheme", AppearanceNamespace to "reduce-transparency", AppearanceNamespace to "unknown")) {
            val error = assertFailsWith<DbusFailure> { read(key, namespace) }
            assertEquals("org.freedesktop.portal.Error.NotFound", error.name)
        }
        assertEquals("org.freedesktop.DBus.Error.AccessDenied", assertFailsWith<DbusFailure> {
            call("Read", "ss", JsonArray(listOf(JsonPrimitive(AppearanceNamespace), JsonPrimitive("color-scheme"))), clients.stranger)
        }.name)
    }

    @Test
    fun continuousExternalConnectionSeesTypedChangesWithoutDuplicateOrUnrelatedSignals() = settingsWireTest {
        clients.watchSettings()
        val initial = checkNotNull(appearance.value)
        update(initial.copy(darkTheme = false))
        assertChange("color-scheme", "u", JsonPrimitive(2))
        assertEquals(JsonPrimitive(2), read("color-scheme").values.single())

        // Equal snapshots must not emit; the subsequent real change is the observation barrier.
        update(initial.copy(darkTheme = false))
        update(PortalAppearance(false, 1.0, 0.0, 0.125))
        assertChange("accent-color", "(ddd)", JsonArray(listOf(JsonPrimitive(1.0), JsonPrimitive(0.0), JsonPrimitive(0.125))))
        assertEquals(JsonArray(listOf(JsonPrimitive(1.0), JsonPrimitive(0.0), JsonPrimitive(0.125))), read("accent-color").values.single())

        update(PortalAppearance(false, 1.0, 0.0, 0.125))
        update(PortalAppearance(true, 1.0, 0.0, 0.125))
        assertChange("color-scheme", "u", JsonPrimitive(1))
        assertEquals(JsonPrimitive(0), read("contrast").values.single())
        assertEquals(JsonPrimitive(0), read("reduced-motion").values.single())
    }

    @Test
    fun settingsBecomeAvailableOnlyAfterTheShellPublishesItsEffectiveTheme() = settingsWireTest(initial = null) {
        clients.watchSettings()
        assertTrue(call("ReadAll", "as", JsonArray(listOf(JsonArray(emptyList())))).values.single().jsonObject.isEmpty())
        assertEquals("org.freedesktop.portal.Error.NotFound", assertFailsWith<DbusFailure> { read("color-scheme") }.name)
        update(PortalAppearance(false, 0.0, 1.0, 0.0))
        assertChange("color-scheme", "u", JsonPrimitive(2))
        assertChange("accent-color", "(ddd)", JsonArray(listOf(JsonPrimitive(0.0), JsonPrimitive(1.0), JsonPrimitive(0.0))))
        assertChange("contrast", "u", JsonPrimitive(0))
        assertChange("reduced-motion", "u", JsonPrimitive(0))
        assertEquals(JsonPrimitive(2), read("color-scheme").values.single())
    }
}

private class SettingsWireFixture(
    val clients: PrivatePortalClients,
    val appearance: MutableStateFlow<PortalAppearance?>,
    private val owner: CoroutineScope,
) {
    suspend fun update(value: PortalAppearance) = withContext(owner.coroutineContext) { appearance.value = value }

    suspend fun call(member: String, signature: String, arguments: JsonArray, client: PortalBusClient = clients.frontend): PortalWireMessage =
        client.command("call") {
            put("path", PortalBackendService.OBJECT_PATH)
            put("interface", "org.freedesktop.impl.portal.Settings")
            put("member", member)
            put("signature", signature)
            put("args", arguments)
        }.await()

    suspend fun read(key: String, namespace: String = AppearanceNamespace) = call(
        "Read", "ss", JsonArray(listOf(JsonPrimitive(namespace), JsonPrimitive(key))),
    )

    suspend fun assertChange(key: String, type: String, value: JsonElement) {
        val signal = clients.settingChanges.receive()
        assertEquals(PortalSettingsSignal("ssv", AppearanceNamespace, key, type, value), signal)
    }
}

private fun settingsWireTest(
    initial: PortalAppearance? = PortalAppearance(true, 0.25, 0.5, 0.75),
    block: suspend SettingsWireFixture.() -> Unit,
) = runBlocking {
    withTimeout(30_000) {
        val bus = PrivatePortalBus.start()
        val dispatcher = Executors.newSingleThreadExecutor { task -> Thread(task, "settings-portal-owner") }.asCoroutineDispatcher()
        val job = SupervisorJob()
        val scope = CoroutineScope(dispatcher + job)
        var backend: PortalBackendService? = null
        try {
            val clients = PrivatePortalClients.start(bus)
            assertEquals(1u, clients.frontend.requestName("org.freedesktop.portal.Desktop"))
            val appearance = MutableStateFlow(initial)
            withContext(dispatcher) {
                backend = PortalBackendService(scope, PortalDialogHost(scope), appearance = appearance, connectionFactory = bus::connect)
                checkNotNull(backend).start().getOrThrow()
            }
            SettingsWireFixture(clients, appearance, scope).block()
        } finally {
            withContext(NonCancellable) {
                try {
                    withContext(dispatcher) { backend?.close() }
                    backend?.awaitClosed()
                } finally {
                    job.cancelAndJoin()
                    dispatcher.close()
                    withContext(Dispatchers.IO) { bus.close() }
                }
            }
        }
    }
}

private const val AppearanceNamespace = "org.freedesktop.appearance"

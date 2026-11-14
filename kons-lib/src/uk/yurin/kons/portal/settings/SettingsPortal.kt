package uk.yurin.kons.portal.settings

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DbusSignalSpec
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.portal.backend.PortalBackendService

/** Effective, unanimated theme seed in sRGB. Published by the shell after composition commits. */
data class PortalAppearance(val darkTheme: Boolean, val red: Double, val green: Double, val blue: Double) {
    init {
        require(red.isFinite() && red in 0.0..1.0)
        require(green.isFinite() && green in 0.0..1.0)
        require(blue.isFinite() && blue in 0.0..1.0)
    }
}

internal class SettingsPortal(
    private val service: PortalBackendService,
    private val appearance: StateFlow<PortalAppearance?>,
) {
    fun definition() = DbusInterface(
        Interface,
        methods = listOf(
            service.frontendMethod("ReadAll", "as", "a{sa{sv}}", listOf("namespaces"), listOf("value")) { call ->
                val current = appearance.value
                val filters = call.strings(0)
                val values = if (current != null && (filters.isEmpty() || filters.any(::matchesNamespace))) {
                    mapOf(Namespace to values(current))
                } else emptyMap()
                DbusReply("a{sa{sv}}", listOf(values))
            },
            service.frontendMethod("Read", "ss", "v", listOf("namespace", "key"), listOf("value")) { call ->
                val current = appearance.value
                val value = if (call.string(0) == Namespace && current != null) value(current, call.string(1)) else null
                if (value == null) throw DbusFailure("org.freedesktop.portal.Error.NotFound", "Unknown appearance setting")
                DbusReply("v", listOf(value))
            },
        ),
        properties = mapOf("version" to Variant(UInt32(1))),
        signals = listOf(DbusSignalSpec("SettingChanged", "ssv", listOf("namespace", "key", "value"))),
    )

    /** Runs in the backend's owned call scope; shutdown cancels it before draining the transport. */
    suspend fun observe(bus: DesktopBus) {
        var previous = appearance.value
        appearance.collect { current ->
            if (current != null && current != previous) {
                if (previous == null || previous!!.darkTheme != current.darkTheme) changed(bus, "color-scheme", colorScheme(current))
                if (previous == null || previous!!.red != current.red || previous!!.green != current.green || previous!!.blue != current.blue) {
                    changed(bus, "accent-color", accent(current))
                }
                if (previous == null) {
                    changed(bus, "contrast", NoPreference)
                    changed(bus, "reduced-motion", NoPreference)
                }
            }
            previous = current
        }
    }

    private suspend fun changed(bus: DesktopBus, key: String, value: Variant<*>) {
        bus.emit(PortalBackendService.OBJECT_PATH, Interface, "SettingChanged", "ssv", listOf(Namespace, key, value))
    }

    private fun values(current: PortalAppearance): Map<String, Variant<*>> = linkedMapOf(
        "color-scheme" to colorScheme(current), "accent-color" to accent(current),
        "contrast" to NoPreference, "reduced-motion" to NoPreference,
    )

    private fun value(current: PortalAppearance, key: String): Variant<*>? = when (key) {
        "color-scheme" -> colorScheme(current)
        "accent-color" -> accent(current)
        "contrast", "reduced-motion" -> NoPreference
        else -> null
    }

    private fun colorScheme(current: PortalAppearance) = Variant(UInt32(if (current.darkTheme) 1 else 2))
    private fun accent(current: PortalAppearance) = Variant(PortalAccentWire(current.red, current.green, current.blue), "(ddd)")

    private fun matchesNamespace(pattern: String): Boolean = when {
        pattern.isEmpty() || pattern == "*" || pattern == Namespace -> true
        pattern.endsWith(".*") && pattern.indexOf('*') == pattern.lastIndex -> Namespace.startsWith(pattern.dropLast(1))
        else -> false
    }

    private companion object {
        const val Interface = "org.freedesktop.impl.portal.Settings"
        const val Namespace = "org.freedesktop.appearance"
        val NoPreference = Variant(UInt32(0))
    }
}

internal class PortalAccentWire(
    @field:Position(0) val red: Double,
    @field:Position(1) val green: Double,
    @field:Position(2) val blue: Double,
) : Struct()

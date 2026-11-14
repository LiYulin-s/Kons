package uk.yurin.kons.portal.wallpaper

import kotlinx.coroutines.CancellationException
import org.freedesktop.dbus.types.UInt32
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.wire.PortalResponse
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.option

/** Optional until the shell supplies real image/storage/commit capabilities. Wallpaper returns u, not ua{sv}. */
internal class WallpaperPortal(
    private val backend: PortalBackendService,
    private val dialogs: PortalDialogHost,
    private val capabilities: WallpaperPortalCapabilities,
) {
    fun definition() = DbusInterface(
        "org.freedesktop.impl.portal.Wallpaper",
        methods = listOf(backend.frontendMethod(
            "SetWallpaperURI", "osssa{sv}", "u",
            listOf("handle", "app_id", "parent_window", "uri", "options"), listOf("response"),
        ) { call -> DbusReply("u", listOf(UInt32(setWallpaper(call).toLong()))) }),
    )

    private suspend fun setWallpaper(call: DbusCall): UInt {
        val identity = PortalIdentity(call.objectPath(0), call.string(1), call.string(2))
        val uri = call.string(3)
        val options = call.options(4)
        options.option<Boolean>("show-preview") // It is only a hint, never a way to bypass consent.
        val requested = options.option<String>("set-on") ?: "background"
        val target = PortalWallpaperTarget.entries.firstOrNull { it.wireName == requested }
            ?: invalidPortalArgument("Unsupported wallpaper target")
        return backend.withRequest(identity, call.sender) {
            val response = try {
                val image = capabilities.prepare(uri)
                when (val decision = dialogs.request(PortalPrompt.Wallpaper(identity, image, target))) {
                    PortalDecision.Cancelled -> if (target == PortalWallpaperTarget.Background) 1u else 2u
                    is PortalDecision.Failed -> 2u
                    PortalDecision.Wallpaper -> {
                        if (target != PortalWallpaperTarget.Background) 2u
                        else if (capabilities.apply(image).isSuccess) 0u else 2u
                    }
                    else -> invalidPortalArgument("Incorrect decision for a wallpaper request")
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                2u
            }
            PortalResponse(response)
        }.response
    }
}

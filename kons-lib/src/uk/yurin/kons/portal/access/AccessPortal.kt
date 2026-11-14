package uk.yurin.kons.portal.access

import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.wire.PortalResponse
import uk.yurin.kons.portal.wire.encodeSelection
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.option
import uk.yurin.kons.portal.wire.portalChoices

internal class AccessPortal(
    private val backend: PortalBackendService,
    private val dialogs: PortalDialogHost,
) {
    fun definition() = DbusInterface(
        "org.freedesktop.impl.portal.Access",
        methods = listOf(backend.frontendMethod(
            "AccessDialog", "osssssa{sv}", "ua{sv}",
            listOf("handle", "app_id", "parent_window", "title", "subtitle", "body", "options"),
            listOf("response", "results"),
        ) { call ->
            accessDialog(call.sender, call.objectPath(0), call.string(1), call.string(2), call.string(3), call.string(4), call.string(5), call.options(6)).toReply()
        }),
    )

    private suspend fun accessDialog(
        owner: String,
        handle: String, appId: String, parent: String, title: String, subtitle: String, body: String,
        options: Map<String, Variant<*>>,
    ): PortalResponse {
        val prompt = PortalPrompt.Access(
            identity = PortalIdentity(handle, appId, parent), title = title, subtitle = subtitle, body = body,
            icon = options.option<String>("icon"), grantLabel = options.option<String>("grant_label") ?: "Allow",
            denyLabel = options.option<String>("deny_label") ?: "Deny", choices = options.portalChoices(),
            modal = options.option<Boolean>("modal") ?: true,
        )
        return backend.withRequest(prompt.identity, owner) {
            when (val decision = dialogs.request(prompt)) {
                PortalDecision.Cancelled -> PortalResponse(1u)
                is PortalDecision.Failed -> PortalResponse(2u)
                is PortalDecision.Access -> PortalResponse(
                    0u, mapOf("choices" to Variant(prompt.choices.encodeSelection(decision.choices), "a(ss)")),
                )
                else -> invalidPortalArgument("Incorrect decision for an access request")
            }
        }
    }
}

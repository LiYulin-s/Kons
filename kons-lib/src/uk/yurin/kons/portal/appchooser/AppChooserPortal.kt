package uk.yurin.kons.portal.appchooser

import kotlinx.coroutines.CoroutineScope
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.PortalRequest
import uk.yurin.kons.portal.request.PortalRequestState
import uk.yurin.kons.portal.wire.PortalResponse
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.option

internal class AppChooserPortal(
    private val backend: PortalBackendService,
    private val dialogs: PortalDialogHost,
    private val scope: CoroutineScope,
    private val lookup: suspend (List<String>) -> Map<String, PortalApplicationChoice>,
) {
    private class Active(val request: PortalRequest, val model: PortalAppChooserModel)
    private val active = HashMap<String, Active>()

    fun definition() = DbusInterface(
        "org.freedesktop.impl.portal.AppChooser",
        methods = listOf(
            backend.frontendMethod(
                "ChooseApplication", "ossasa{sv}", "ua{sv}",
                listOf("handle", "app_id", "parent_window", "choices", "options"),
                listOf("response", "results"),
            ) { choose(it).toReply() },
            backend.frontendMethod("UpdateChoices", "oas", "", listOf("handle", "choices")) { call ->
                val handle = call.objectPath(0)
                val request = active[handle] ?: invalidPortalArgument("Unknown application chooser request")
                if (request.request.owner != call.sender || request.request.state != PortalRequestState.Pending) {
                    invalidPortalArgument("Application chooser request is no longer pending for this owner")
                }
                request.model.updateChoices(call.strings(1))
                DbusReply()
            },
        ),
    )

    private suspend fun choose(call: DbusCall): PortalResponse {
        val identity = PortalIdentity(call.objectPath(0), call.string(1), call.string(2))
        val choices = call.strings(3)
        val options = call.options(4)
        val parameters = AppChooserParameters(
            modal = options.option<Boolean>("modal") ?: true,
            lastChoice = options.option<String>("last_choice"),
            contentType = options.option<String>("content_type"),
            uri = options.option<String>("uri"),
            filename = options.option<String>("filename"),
            activationToken = options.option<String>("activation_token"),
        )
        return backend.withRequest(identity, call.sender) { request ->
            val model = PortalAppChooserModel(scope, choices, parameters.lastChoice, lookup)
            val entry = Active(request, model)
            active[identity.handle] = entry
            request.own(AutoCloseable {
                active.remove(identity.handle, entry)
                model.close()
            })
            when (val decision = dialogs.request(PortalPrompt.AppChooser(identity, parameters, model))) {
                PortalDecision.Cancelled -> PortalResponse(1u)
                is PortalDecision.Failed -> PortalResponse(2u)
                is PortalDecision.AppChooser -> {
                    val selected = model.selectedChoice()
                    if (selected?.id != decision.choiceId || decision.activationToken.isBlank()) PortalResponse(2u)
                    else PortalResponse(0u, mapOf(
                        "choice" to Variant(selected.id),
                        // All selections involve a real user action. The shell supplies a fresh
                        // native token; the incoming activation_token is never trusted or imported.
                        "activation_token" to Variant(decision.activationToken),
                    ))
                }
                else -> invalidPortalArgument("Incorrect decision for an application chooser request")
            }
        }
    }
}

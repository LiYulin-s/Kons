package uk.yurin.kons.portal.screenshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.PortalRequestState
import uk.yurin.kons.portal.wire.PortalResponse
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.option

internal class ScreenshotPortal(
    private val service: PortalBackendService,
    private val dialogs: PortalDialogHost,
    private val controller: ScreenshotController,
) {
    fun definition() = DbusInterface(
        "org.freedesktop.impl.portal.Screenshot",
        methods = listOf(
            service.frontendMethod(
                "Screenshot", "ossa{sv}", "ua{sv}",
                listOf("handle", "app_id", "parent_window", "options"), listOf("response", "results"),
            ) { call ->
                val parameters = decodeScreenshotOptions(call.options(3))
                screenshot(PortalIdentity(call.objectPath(0), call.string(1), call.string(2)), call.sender, parameters).toReply()
            },
            service.frontendMethod(
                "PickColor", "ossa{sv}", "ua{sv}",
                listOf("handle", "app_id", "parent_window", "options"), listOf("response", "results"),
            ) { call ->
                // XML declares no PickColor options; preserve extension keys without inventing any.
                call.options(3)
                pickColor(PortalIdentity(call.objectPath(0), call.string(1), call.string(2)), call.sender).toReply()
            },
        ),
        properties = mapOf("version" to Variant(UInt32(3)), "AvailableTargets" to Variant(UInt32(15))),
    )

    private suspend fun screenshot(identity: PortalIdentity, owner: String, parameters: ScreenshotParameters): PortalResponse {
        var file: PortalScreenshotFile? = null
        try {
            return service.withRequest(identity, owner) { request ->
                coroutineScope {
                    try {
                        controller.withScreenshotModel(this, parameters, { request.cancel() }) { model ->
                            dialogs.withPresentationBarrier(PortalPrompt.Screenshot(identity, model)) { decision ->
                                when (decision) {
                                    PortalDecision.Cancelled -> PortalResponse(1u)
                                    is PortalDecision.Failed -> PortalResponse(2u)
                                    is PortalDecision.Screenshot -> {
                                        model.validate(decision.selection)
                                        currentCoroutineContext().ensureActive()
                                        // The prompt and all later queued UI stay out of the subsequent
                                        // normal recording; this never reenters Compose synchronously.
                                        val png = controller.screenshotPng(this, decision.selection)
                                        currentCoroutineContext().ensureActive()
                                        val created = controller.files.create(png)
                                        file = created
                                        request.own(AutoCloseable {
                                            if (request.state == PortalRequestState.Completed) created.retain()
                                            created.close()
                                        })
                                        currentCoroutineContext().ensureActive()
                                        PortalResponse(0u, mapOf("uri" to Variant(created.path.toUri().toASCIIString())))
                                    }
                                    else -> invalidPortalArgument("Incorrect decision for a screenshot request")
                                }
                            }
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        PortalResponse(2u)
                    }
                }
            }
        } finally {
            // A cancelled file creation still delivers its lease; await per-file cleanup before
            // replying, rather than relying on GC, a later request, or shell-session shutdown.
            file?.discardAndAwait()
        }
    }

    private suspend fun pickColor(identity: PortalIdentity, owner: String): PortalResponse = service.withRequest(identity, owner) {
        coroutineScope {
            var frozen: PortalFrozenFrame? = null
            try {
                val authorization = dialogs.withPresentationBarrier(PortalPrompt.PickColor(identity)) { decision ->
                    if (decision == PortalDecision.PickColorApproved) frozen = controller.freezeDesktop(this)
                    decision
                }
                when (authorization) {
                    PortalDecision.Cancelled -> return@coroutineScope PortalResponse(1u)
                    is PortalDecision.Failed -> return@coroutineScope PortalResponse(2u)
                    PortalDecision.PickColorApproved -> Unit
                    else -> invalidPortalArgument("Incorrect decision for color authorization")
                }
                // Release the empty presentation slot before queuing the second, frozen picker.
                controller.withFrozenDesktop(checkNotNull(frozen)) { frame ->
                    when (val decision = dialogs.request(PortalPrompt.PickColor(identity, frame))) {
                        PortalDecision.Cancelled -> PortalResponse(1u)
                        is PortalDecision.Failed -> PortalResponse(2u)
                        is PortalDecision.PickColor -> colorResponse(frame.sample(decision.point))
                        else -> invalidPortalArgument("Incorrect decision for a color picker")
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                PortalResponse(2u)
            } finally {
                frozen?.let(controller::releaseFrozen)
            }
        }
    }
}

internal fun decodeScreenshotOptions(options: Map<String, Variant<*>>): ScreenshotParameters {
    val target = options["target"]?.let { variant ->
        if (variant.sig != "u" || variant.value !is UInt32) invalidPortalArgument("Invalid type for target")
        val value = (variant.value as UInt32).toLong().toUInt()
        ScreenshotTarget.entries.singleOrNull { it.wireValue == value }
            ?: invalidPortalArgument("Screenshot target must be one supported single-target value")
    }
    return ScreenshotParameters(
        target = target,
        interactive = options.option<Boolean>("interactive") ?: false,
        modalHint = options.option<Boolean>("modal") ?: true,
        // frontendMethod authenticates the unique frontend owner before decoding this hint.
        // Checking a permission store is not itself this request's explicit user confirmation.
        permissionStoreChecked = options.option<Boolean>("permission_store_checked") ?: false,
    )
}

internal fun colorResponse(color: PortalColor): PortalResponse = PortalResponse(0u, mapOf(
    "color" to Variant(PortalColorWire(color.red, color.green, color.blue), "(ddd)"),
))

internal class PortalColorWire(
    @field:Position(0) val red: Double,
    @field:Position(1) val green: Double,
    @field:Position(2) val blue: Double,
) : Struct()

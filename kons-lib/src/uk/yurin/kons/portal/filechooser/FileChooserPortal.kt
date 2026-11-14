package uk.yurin.kons.portal.filechooser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DbusCall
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
import uk.yurin.kons.portal.wire.wireArray
import uk.yurin.kons.portal.wire.wireString
import uk.yurin.kons.portal.wire.wireStruct

internal class FileChooserPortal(
    private val backend: PortalBackendService,
    private val dialogs: PortalDialogHost,
) {
    fun definition() = DbusInterface(
        "org.freedesktop.impl.portal.FileChooser",
        methods = FileChooserMode.entries.map { mode ->
            backend.frontendMethod(
                mode.name, "osssa{sv}", "ua{sv}",
                listOf("handle", "app_id", "parent_window", "title", "options"),
                listOf("response", "results"),
            ) { call -> choose(mode, call).toReply() }
        },
    )

    private suspend fun choose(mode: FileChooserMode, call: DbusCall): PortalResponse {
        val identity = PortalIdentity(call.objectPath(0), call.string(1), call.string(2))
        val parameters = decodeParameters(mode, call.string(3), call.options(4))
        return backend.withRequest(identity, call.sender) {
            when (val decision = dialogs.request(PortalPrompt.FileChooser(identity, parameters))) {
                PortalDecision.Cancelled -> PortalResponse(1u)
                is PortalDecision.Failed -> PortalResponse(2u)
                is PortalDecision.FileChooser -> {
                    val selected = decision.selection
                    val paths = validateFileSelection(parameters, selected).getOrNull()
                    if (paths == null) PortalResponse(2u) else {
                        val uris = withContext(Dispatchers.IO) { paths.map { it.toUri().toASCIIString() } }
                        val results = linkedMapOf<String, Variant<*>>(
                            "uris" to Variant(uris, "as"),
                            "choices" to Variant(parameters.choices.encodeSelection(selected.choices), "a(ss)"),
                        )
                        if (mode != FileChooserMode.SaveFiles) {
                            selected.filter?.let { results["current_filter"] = Variant(it.toWire(), "(sa(us))") }
                        }
                        if (mode == FileChooserMode.OpenFile) results["writable"] = Variant(selected.writable)
                        PortalResponse(0u, results)
                    }
                }
                else -> invalidPortalArgument("Incorrect decision for a file chooser request")
            }
        }
    }

    private fun decodeParameters(mode: FileChooserMode, title: String, options: Map<String, Variant<*>>): FileChooserParameters {
        try {
            val parameters = FileChooserParameters(
                mode = mode,
                title = title,
                modal = options.option<Boolean>("modal") ?: true,
                acceptLabel = options.option<String>("accept_label"),
                multiple = mode == FileChooserMode.OpenFile && (options.option<Boolean>("multiple") ?: false),
                directory = mode == FileChooserMode.OpenFile && (options.option<Boolean>("directory") ?: false),
                filters = if (mode == FileChooserMode.SaveFiles) emptyList() else options["filters"]?.let { value ->
                    if (value.sig != "a(sa(us))") invalidPortalArgument("Invalid type for filters")
                    wireArray(value.value).map(::decodeFilter)
                }.orEmpty(),
                currentFilter = if (mode == FileChooserMode.SaveFiles) null else options["current_filter"]?.let { value ->
                    if (value.sig != "(sa(us))") invalidPortalArgument("Invalid type for current_filter")
                    decodeFilter(value.value)
                },
                choices = options.portalChoices(),
                currentFolder = options["current_folder"]?.let { value ->
                    if (value.sig != "ay") invalidPortalArgument("Invalid type for current_folder")
                    unixPortalPath(wireBytes(value.value))
                },
                currentFile = if (mode == FileChooserMode.SaveFile) options["current_file"]?.let { value ->
                    if (value.sig != "ay") invalidPortalArgument("Invalid type for current_file")
                    unixPortalPath(wireBytes(value.value))
                } else null,
                currentName = if (mode == FileChooserMode.SaveFile) options.option<String>("current_name") else null,
                files = if (mode == FileChooserMode.SaveFiles) {
                    val value = options["files"] ?: invalidPortalArgument("SaveFiles requires file names")
                    if (value.sig != "aay") invalidPortalArgument("Invalid type for files")
                    wireArray(value.value).map { unixPortalFileName(wireBytes(it)) }
                } else emptyList(),
            )
            validateFileChooserParameters(parameters)
            return parameters
        } catch (error: IllegalArgumentException) {
            invalidPortalArgument(error.message ?: "Invalid file chooser parameters")
        }
    }

    private fun decodeFilter(value: Any?): PortalFileFilter {
        val fields = wireStruct(value, 2)
        return PortalFileFilter(wireString(fields[0]), wireArray(fields[1]).map { rule ->
            val ruleFields = wireStruct(rule, 2)
            val kind = ruleFields[0] as? UInt32 ?: invalidPortalArgument("Invalid filter rule kind")
            val type = when (kind.toLong()) {
                0L -> PortalFileFilterType.Glob
                1L -> PortalFileFilterType.Mime
                else -> invalidPortalArgument("Unsupported filter rule kind")
            }
            PortalFileFilterRule(type, wireString(ruleFields[1]))
        })
    }
}

internal fun wireBytes(value: Any?): ByteArray {
    if (value is ByteArray) return value
    val bytes = wireArray(value)
    return ByteArray(bytes.size) { index -> bytes[index] as? Byte ?: invalidPortalArgument("Expected a byte array") }
}

internal class PortalFileFilterRuleWire(
    @field:Position(0) val kind: UInt32,
    @field:Position(1) val pattern: String,
) : Struct()

@JvmSuppressWildcards
internal class PortalFileFilterWire(
    @field:Position(0) val name: String,
    @field:Position(1) val rules: List<PortalFileFilterRuleWire>,
) : Struct()

private fun PortalFileFilter.toWire() = PortalFileFilterWire(name, rules.map {
    PortalFileFilterRuleWire(UInt32(if (it.type == PortalFileFilterType.Glob) 0L else 1L), it.pattern)
})

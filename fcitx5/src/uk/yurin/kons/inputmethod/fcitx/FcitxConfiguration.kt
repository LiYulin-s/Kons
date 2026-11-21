// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import uk.yurin.kons.inputmethod.GlobalInputMethodOperation
import uk.yurin.kons.inputmethod.InputMethodValue

/** Native Fcitx configuration addresses, not part of the editor/applet contract. */
@Serializable
enum class InputConfigScope {
    @SerialName("global") Global,
    @SerialName("addon") Addon,
    @SerialName("input-method") InputMethod,
    @SerialName("subconfig") Subconfig,
}

@Serializable
data class InputConfigAddress(val scope: InputConfigScope, val name: String = "", val path: String = "")

@Serializable
data class InputAddonInfo(val id: String, val name: String, val category: String, val configurable: Boolean, val available: Boolean)

/** Uses the coordinator's existing ordered transport without leaking native cfg into its API. */
@Serializable
sealed interface FcitxConfigOperation : GlobalInputMethodOperation {
    @Serializable @SerialName("list-addons")
    data object ListAddons : FcitxConfigOperation

    @Serializable @SerialName("get-config")
    data class GetConfig(val scope: InputConfigScope, val name: String = "", val path: String = "") : FcitxConfigOperation

    @Serializable @SerialName("set-config")
    data class SetConfig(val scope: InputConfigScope, val name: String = "", val path: String = "", val cfg: RawConfig) : FcitxConfigOperation
}

sealed interface FcitxConfigValue : InputMethodValue {
    @Serializable data class Addons(val items: List<InputAddonInfo>) : FcitxConfigValue
    @Serializable data class Configuration(val cfg: RawConfig, val desc: RawConfig) : FcitxConfigValue
}

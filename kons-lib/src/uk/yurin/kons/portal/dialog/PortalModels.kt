package uk.yurin.kons.portal.dialog

import uk.yurin.kons.keybind.KeyChord
import androidx.compose.ui.unit.IntOffset
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.portal.appchooser.AppChooserParameters
import uk.yurin.kons.portal.appchooser.PortalAppChooserModel
import uk.yurin.kons.portal.filechooser.FileChooserParameters
import uk.yurin.kons.portal.filechooser.FileChooserSelection
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutsModel
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.screencast.ScreenCastSelectionModel
import uk.yurin.kons.portal.screenshot.PortalFrozenFrame
import uk.yurin.kons.portal.screenshot.PortalScreenshotModel
import uk.yurin.kons.portal.wallpaper.PortalWallpaperImage
import uk.yurin.kons.portal.wallpaper.PortalWallpaperTarget

data class PortalChoiceOption(
    val id: String,
    val label: String,
)

/** An empty options list represents the portal's boolean choice form. */
data class PortalChoice(
    val id: String,
    val label: String,
    val options: List<PortalChoiceOption>,
    val selected: String,
)

/** Each instance is one presentation; equal parameters must not conflate a replacement consent. */
sealed class PortalPrompt {
    abstract val identity: PortalIdentity
    abstract val modal: Boolean

    final override fun equals(other: Any?): Boolean = this === other
    final override fun hashCode(): Int = System.identityHashCode(this)

    data class Access(
        override val identity: PortalIdentity,
        val title: String,
        val subtitle: String,
        val body: String,
        val icon: String? = null,
        val grantLabel: String = "Allow",
        val denyLabel: String = "Deny",
        val choices: List<PortalChoice> = emptyList(),
        override val modal: Boolean = true,
    ) : PortalPrompt()

    data class FileChooser(
        override val identity: PortalIdentity,
        val parameters: FileChooserParameters,
    ) : PortalPrompt() {
        override val modal: Boolean get() = parameters.modal
    }

    data class AppChooser(
        override val identity: PortalIdentity,
        val parameters: AppChooserParameters,
        val model: PortalAppChooserModel,
    ) : PortalPrompt() {
        override val modal: Boolean get() = parameters.modal
    }

    data class Wallpaper(
        override val identity: PortalIdentity,
        val image: PortalWallpaperImage,
        val target: PortalWallpaperTarget,
    ) : PortalPrompt() {
        override val modal: Boolean = true
    }

    data class GlobalShortcuts(
        override val identity: PortalIdentity,
        val model: GlobalShortcutsModel,
        val configuring: Boolean = false,
    ) : PortalPrompt() {
        override val modal: Boolean = true
    }

    data class Screenshot(
        override val identity: PortalIdentity,
        val model: PortalScreenshotModel,
    ) : PortalPrompt() {
        override val modal: Boolean = true
    }

    data class PickColor(
        override val identity: PortalIdentity,
        val frame: PortalFrozenFrame? = null,
    ) : PortalPrompt() {
        override val modal: Boolean = true
    }

    data class ScreenCast(
        override val identity: PortalIdentity,
        val model: ScreenCastSelectionModel,
    ) : PortalPrompt() {
        override val modal: Boolean = true
    }
}

sealed interface PortalDecision {
    data object Cancelled : PortalDecision

    data class Failed(val reason: String) : PortalDecision

    data class Access(val choices: Map<String, String>) : PortalDecision

    data class FileChooser(val selection: FileChooserSelection) : PortalDecision

    data class AppChooser(val choiceId: String, val activationToken: String) : PortalDecision

    data object Wallpaper : PortalDecision

    data class GlobalShortcuts(val chords: Map<String, List<KeyChord>>) : PortalDecision

    data class Screenshot(val selection: CaptureSelection) : PortalDecision

    data object PickColorApproved : PortalDecision

    data class PickColor(val point: IntOffset) : PortalDecision

    data class ScreenCast(val sources: List<CaptureSource>) : PortalDecision
}

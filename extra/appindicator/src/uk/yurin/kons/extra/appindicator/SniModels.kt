package uk.yurin.kons.extra.appindicator

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Immutable
@Serializable
data class AppIndicatorPreferences(
    val showPassiveItems: Boolean = false,
    val hideLabelWhenIconsShown: Boolean = true,
    val maxTopbarIcons: Int = 5,
) {
    fun normalized(): AppIndicatorPreferences = copy(
        maxTopbarIcons = maxTopbarIcons.coerceIn(1, 10),
    )
}

enum class TrayStatus {
    Passive,
    Active,
    NeedsAttention;

    companion object {
        fun parse(raw: String?): TrayStatus = when (raw?.trim()?.lowercase()) {
            "passive" -> Passive
            "needsattention", "needs_attention" -> NeedsAttention
            else -> Active
        }
    }
}

@Immutable
data class TrayPixmap(
    val width: Int,
    val height: Int,
    val argb32: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is TrayPixmap && width == other.width && height == other.height && argb32.contentEquals(other.argb32))

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + argb32.contentHashCode()
        return result
    }
}

@Immutable
data class TrayTooltip(
    val title: String,
    val description: String = "",
)

@Immutable
data class TrayMenuNode(
    val id: Int,
    val label: String,
    val enabled: Boolean = true,
    val visible: Boolean = true,
    val isSeparator: Boolean = false,
    val toggleType: String = "",
    val toggleState: Int = -1,
    val iconName: String? = null,
    val children: List<TrayMenuNode> = emptyList(),
)

@Immutable
data class TrayItem(
    val key: String,
    val service: String,
    val objectPath: String,
    val id: String = "",
    val title: String = "",
    val status: TrayStatus = TrayStatus.Active,
    val category: String = "ApplicationStatus",
    val iconName: String? = null,
    val iconThemePath: String? = null,
    val attentionIconName: String? = null,
    val pixmaps: List<TrayPixmap> = emptyList(),
    val attentionPixmaps: List<TrayPixmap> = emptyList(),
    val tooltip: TrayTooltip? = null,
    val itemIsMenu: Boolean = false,
    val menuPath: String? = null,
) {
    val displayTitle: String
        get() = title.ifBlank { tooltip?.title.orEmpty() }.ifBlank { id }.ifBlank { service }

    val effectiveIconName: String?
        get() = if (status == TrayStatus.NeedsAttention && !attentionIconName.isNullOrBlank()) {
            attentionIconName
        } else {
            iconName?.takeIf { it.isNotBlank() }
        }

    val effectivePixmaps: List<TrayPixmap>
        get() = if (status == TrayStatus.NeedsAttention && attentionPixmaps.isNotEmpty()) {
            attentionPixmaps
        } else {
            pixmaps
        }
}

@Immutable
data class AppIndicatorState(
    val connected: Boolean = false,
    val ownsWatcher: Boolean = false,
    val items: List<TrayItem> = emptyList(),
    val error: String? = null,
)

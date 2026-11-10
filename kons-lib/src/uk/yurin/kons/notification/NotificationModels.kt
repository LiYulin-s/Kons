package uk.yurin.kons.notification

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

enum class NotificationUrgency {
    Low,
    Normal,
    Critical,
}

enum class NotificationCloseReason(val code: UInt) {
    Expired(1u),
    Dismissed(2u),
    ClosedByCall(3u),
    Undefined(4u),
}

@Immutable
data class NotificationAction(
    val key: String,
    val label: String,
)

@Serializable
internal data class NotificationServerInformation(
    val name: String = "Kons",
    val vendor: String = "yurin",
    val version: String = "1.0",
    val specVersion: String = "1.2",
)

@Immutable
data class NotificationItem(
    val id: UInt,
    val appName: String,
    val appIcon: String,
    val summary: String,
    val body: String,
    val actions: List<NotificationAction>,
    val urgency: NotificationUrgency = NotificationUrgency.Normal,
    val category: String? = null,
    val desktopEntry: String? = null,
    val transient: Boolean = false,
    val resident: Boolean = false,
    val expireTimeoutMs: Int = -1,
    val timestampMillis: Long = 0L,
    val read: Boolean = false,
) {
    val defaultAction: NotificationAction?
        get() = actions.firstOrNull { it.key == "default" }

    val buttonActions: List<NotificationAction>
        get() = actions.filter { it.key != "default" && it.label.isNotBlank() }
}

internal const val MaxNotificationHistory = 100
internal const val MaxVisibleNotificationPopups = 3
internal const val DefaultNotificationTimeoutMs = 5_000L
internal const val ZeroTimeoutFallbackMs = 10_000L

/**
 * Strips basic freedesktop notification HTML markup (`<b>`, `<i>`, `<u>`, `<a ...>`, `<br>`) and
 * unescapes XML entities into clean readable text.
 */
internal fun stripNotificationMarkup(raw: String): String {
    if (raw.isEmpty()) return ""
    return raw
        .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
        .trim()
}

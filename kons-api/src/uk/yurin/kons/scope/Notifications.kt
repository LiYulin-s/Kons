package uk.yurin.kons.scope

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable

enum class NotificationLevel { Low, Normal, Critical }

@Immutable
data class ShellNotificationAction(val key: String, val label: String)

@Immutable
data class ShellNotification(
    val id: UInt,
    val appName: String,
    val appIcon: String,
    val summary: String,
    val body: String,
    val actions: List<ShellNotificationAction>,
    val urgency: NotificationLevel = NotificationLevel.Normal,
    val timestampMillis: Long = 0L,
    val read: Boolean = false,
)

@Stable
interface Notifications {
    val items: List<ShellNotification>
    val unreadCount: Int
    val doNotDisturb: Boolean
    fun setDoNotDisturb(enabled: Boolean)
    fun dismiss(id: UInt)
    fun clear()
    fun post(
        summary: String,
        body: String = "",
        appName: String = "Kons",
        appIcon: String = "",
        urgency: NotificationLevel = NotificationLevel.Normal,
        actions: List<ShellNotificationAction> = emptyList(),
        expireTimeoutMs: Int = -1,
    ): UInt
}

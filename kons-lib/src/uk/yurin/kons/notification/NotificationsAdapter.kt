package uk.yurin.kons.notification

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.scope.NotificationLevel
import uk.yurin.kons.scope.Notifications
import uk.yurin.kons.scope.ShellNotification
import uk.yurin.kons.scope.ShellNotificationAction

@Stable
class NotificationsAdapter(private val host: NotificationHost) : Notifications {
    override val items: List<ShellNotification> by derivedStateOf {
        host.notifications.map { item ->
            ShellNotification(
                id = item.id,
                appName = item.appName,
                appIcon = item.appIcon,
                summary = item.summary,
                body = item.body,
                actions = item.actions.map { ShellNotificationAction(it.key, it.label) },
                urgency = when (item.urgency) {
                    NotificationUrgency.Low -> NotificationLevel.Low
                    NotificationUrgency.Normal -> NotificationLevel.Normal
                    NotificationUrgency.Critical -> NotificationLevel.Critical
                },
                timestampMillis = item.timestampMillis,
                read = item.read,
            )
        }
    }

    override val unreadCount: Int
        get() = host.unreadCount

    override val doNotDisturb: Boolean
        get() = host.doNotDisturb

    override fun setDoNotDisturb(enabled: Boolean) {
        host.setDoNotDisturb(enabled)
    }

    override fun dismiss(id: UInt) {
        host.dismissNotification(id)
    }

    override fun clear() {
        host.clearAll()
    }

    override fun post(
        summary: String,
        body: String,
        appName: String,
        appIcon: String,
        urgency: NotificationLevel,
        actions: List<ShellNotificationAction>,
        expireTimeoutMs: Int,
    ): UInt {
        val rawActions = buildList(actions.size * 2) {
            actions.forEach { action ->
                add(action.key)
                add(action.label)
            }
        }
        val urgencyByte: Byte = when (urgency) {
            NotificationLevel.Low -> 0
            NotificationLevel.Normal -> 1
            NotificationLevel.Critical -> 2
        }
        return host.notify(
            appName = appName,
            replacesId = 0u,
            appIcon = appIcon,
            summary = summary,
            body = body,
            actions = rawActions,
            hints = mapOf("urgency" to Variant(urgencyByte)),
            expireTimeout = expireTimeoutMs,
        )
    }
}

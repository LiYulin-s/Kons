package uk.yurin.kons.notification

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.monkopedia.sdbus.Variant
import com.monkopedia.sdbus.containsValueOfType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Live state owner for freedesktop notifications.
 *
 * Manages notification ID allocation, replacement, hint parsing, popup expiration timers, Do Not
 * Disturb filtering, and D-Bus signal callbacks (`NotificationClosed`, `ActionInvoked`).
 */
@Stable
class NotificationHost(
    private val scope: CoroutineScope,
    private val defaultTimeoutMs: Long = DefaultNotificationTimeoutMs,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var nextId: UInt = 1u
    private val expirationJobs = HashMap<UInt, Job>()

    var notifications: List<NotificationItem> by mutableStateOf(emptyList())
        private set

    var activePopups: List<NotificationItem> by mutableStateOf(emptyList())
        private set

    private var _doNotDisturb: Boolean by mutableStateOf(false)
    val doNotDisturb: Boolean
        get() = _doNotDisturb

    val unreadCount: Int by derivedStateOf { notifications.count { !it.read } }

    var onSignalClosed: (id: UInt, reason: UInt) -> Unit = { _, _ -> }
    var onSignalAction: (id: UInt, actionKey: String) -> Unit = { _, _ -> }

    fun setDoNotDisturb(enabled: Boolean) {
        synchronized(lock) {
            _doNotDisturb = enabled
            if (enabled) {
                val criticalOnly = activePopups.filter { it.urgency == NotificationUrgency.Critical }
                val removedIds = activePopups.map { it.id }.toSet() - criticalOnly.map { it.id }.toSet()
                removedIds.forEach { expirationJobs.remove(it)?.cancel() }
                activePopups = criticalOnly
            }
        }
    }

    fun notify(
        appName: String,
        replacesId: UInt,
        appIcon: String,
        summary: String,
        body: String,
        actions: List<String>,
        hints: Map<String, Variant> = emptyMap(),
        expireTimeout: Int = -1,
    ): UInt {
        val parsedActions = buildList {
            var index = 0
            while (index + 1 < actions.size) {
                val key = actions[index]
                val label = actions[index + 1]
                if (key.isNotBlank()) {
                    add(NotificationAction(key, label))
                }
                index += 2
            }
        }
        val urgency = parseUrgency(hints["urgency"])
        val category = parseStringHint(hints["category"])
        val desktopEntry = parseStringHint(hints["desktop-entry"]) ?: parseStringHint(hints["desktop_entry"])
        val transient = parseBooleanHint(hints["transient"]) ?: false
        val resident = parseBooleanHint(hints["resident"]) ?: false

        val id: UInt
        val item: NotificationItem
        val showPopup: Boolean
        synchronized(lock) {
            id = if (replacesId != 0u) {
                if (replacesId >= nextId) nextId = replacesId + 1u
                replacesId
            } else {
                val allocated = nextId
                nextId += 1u
                allocated
            }
            expirationJobs.remove(id)?.cancel()
            item = NotificationItem(
                id = id,
                appName = appName.ifBlank { desktopEntry ?: "System" },
                appIcon = appIcon,
                summary = stripNotificationMarkup(summary),
                body = stripNotificationMarkup(body),
                actions = parsedActions,
                urgency = urgency,
                category = category,
                desktopEntry = desktopEntry,
                transient = transient,
                resident = resident,
                expireTimeoutMs = expireTimeout,
                timestampMillis = clock(),
                read = false,
            )
            val existingIndex = notifications.indexOfFirst { it.id == id }
            notifications = if (existingIndex >= 0) {
                notifications.toMutableList().apply { set(existingIndex, item) }
            } else {
                (listOf(item) + notifications).take(MaxNotificationHistory)
            }
            showPopup = !doNotDisturb || urgency == NotificationUrgency.Critical
            if (showPopup) {
                val popupFiltered = activePopups.filterNot { it.id == id }
                activePopups = (listOf(item) + popupFiltered).take(MaxVisibleNotificationPopups)
            }
            val effectiveTimeoutMs = resolveTimeoutMs(expireTimeout, urgency)
            if (showPopup && effectiveTimeoutMs > 0L) {
                expirationJobs[id] = scope.launch {
                    delay(effectiveTimeoutMs)
                    onPopupExpired(id)
                }
            }
        }
        return id
    }

    private fun resolveTimeoutMs(expireTimeout: Int, urgency: NotificationUrgency): Long = when {
        urgency == NotificationUrgency.Critical && expireTimeout <= 0 -> 0L
        expireTimeout == 0 -> ZeroTimeoutFallbackMs
        expireTimeout < 0 -> defaultTimeoutMs
        else -> expireTimeout.toLong()
    }

    private fun onPopupExpired(id: UInt) {
        var closedSignal: Pair<UInt, UInt>? = null
        synchronized(lock) {
            expirationJobs.remove(id)
            val current = notifications.firstOrNull { it.id == id }
            activePopups = activePopups.filterNot { it.id == id }
            if (current != null && current.transient) {
                notifications = notifications.filterNot { it.id == id }
                closedSignal = id to NotificationCloseReason.Expired.code
            }
        }
        closedSignal?.let { (closedId, code) ->
            runCatching { onSignalClosed(closedId, code) }
        }
    }

    /** Dismisses only the floating toast while keeping non-transient items in the notification center. */
    fun dismissPopup(id: UInt) {
        var closedSignal: Pair<UInt, UInt>? = null
        synchronized(lock) {
            expirationJobs.remove(id)?.cancel()
            activePopups = activePopups.filterNot { it.id == id }
            val current = notifications.firstOrNull { it.id == id }
            if (current != null && current.transient) {
                notifications = notifications.filterNot { it.id == id }
                closedSignal = id to NotificationCloseReason.Dismissed.code
            }
        }
        closedSignal?.let { (closedId, code) ->
            runCatching { onSignalClosed(closedId, code) }
        }
    }

    /** Removes a notification from both popups and history and emits `NotificationClosed`. */
    fun dismissNotification(
        id: UInt,
        reason: NotificationCloseReason = NotificationCloseReason.Dismissed,
    ): Boolean {
        val removed: Boolean
        synchronized(lock) {
            expirationJobs.remove(id)?.cancel()
            val wasInHistory = notifications.any { it.id == id }
            val wasInPopups = activePopups.any { it.id == id }
            removed = wasInHistory || wasInPopups
            if (removed) {
                notifications = notifications.filterNot { it.id == id }
                activePopups = activePopups.filterNot { it.id == id }
            }
        }
        if (removed) {
            runCatching { onSignalClosed(id, reason.code) }
        }
        return removed
    }

    /** Called by `org.freedesktop.Notifications.CloseNotification`. */
    fun closeFromDbus(id: UInt) {
        dismissNotification(id, NotificationCloseReason.ClosedByCall)
    }

    /** Emits `ActionInvoked(id, actionKey)` and dismisses non-resident notifications. */
    fun invokeAction(id: UInt, actionKey: String) {
        var item: NotificationItem? = null
        synchronized(lock) {
            item = notifications.firstOrNull { it.id == id } ?: activePopups.firstOrNull { it.id == id }
            if (item != null) {
                expirationJobs.remove(id)?.cancel()
                activePopups = activePopups.filterNot { it.id == id }
                notifications = notifications.map {
                    if (it.id == id) it.copy(read = true) else it
                }
            }
        }
        val target = item ?: return
        runCatching { onSignalAction(id, actionKey) }
        if (!target.resident) {
            dismissNotification(id, NotificationCloseReason.Dismissed)
        }
    }

    fun clearAll() {
        val ids: List<UInt>
        synchronized(lock) {
            ids = notifications.map { it.id }
            expirationJobs.values.forEach { it.cancel() }
            expirationJobs.clear()
            notifications = emptyList()
            activePopups = emptyList()
        }
        ids.forEach { id ->
            runCatching { onSignalClosed(id, NotificationCloseReason.Dismissed.code) }
        }
    }

    fun markAllRead() {
        synchronized(lock) {
            if (notifications.any { !it.read }) {
                notifications = notifications.map { if (it.read) it else it.copy(read = true) }
            }
        }
    }

    private fun parseUrgency(variant: Variant?): NotificationUrgency {
        if (variant == null || variant.isEmpty) return NotificationUrgency.Normal
        val level: Int? = runCatching {
            when {
                variant.containsValueOfType<UByte>() -> variant.get<UByte>().toInt()
                variant.containsValueOfType<Byte>() -> variant.get<Byte>().toInt()
                variant.containsValueOfType<Int>() -> variant.get<Int>()
                variant.containsValueOfType<UInt>() -> variant.get<UInt>().toInt()
                variant.containsValueOfType<Short>() -> variant.get<Short>().toInt()
                else -> null
            }
        }.getOrNull()
        return when (level) {
            0 -> NotificationUrgency.Low
            2 -> NotificationUrgency.Critical
            else -> NotificationUrgency.Normal
        }
    }

    private fun parseStringHint(variant: Variant?): String? {
        if (variant == null || variant.isEmpty) return null
        return runCatching {
            if (variant.containsValueOfType<String>()) variant.get<String>().takeIf { it.isNotBlank() } else null
        }.getOrNull()
    }

    private fun parseBooleanHint(variant: Variant?): Boolean? {
        if (variant == null || variant.isEmpty) return null
        return runCatching {
            when {
                variant.containsValueOfType<Boolean>() -> variant.get<Boolean>()
                variant.containsValueOfType<UByte>() -> variant.get<UByte>() != 0.toUByte()
                variant.containsValueOfType<Byte>() -> variant.get<Byte>() != 0.toByte()
                else -> null
            }
        }.getOrNull()
    }
}

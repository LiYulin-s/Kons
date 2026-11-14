package uk.yurin.kons.notification

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

/** Shared notification history, popup policy and revision-aware user interactions. */
@Stable
class NotificationHost(
    private val scope: CoroutineScope,
    private val defaultTimeoutMs: Long = DefaultNotificationTimeoutMs,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var nextId: UInt = 1u
    private var nextGeneration = 1L
    private val expirationJobs = HashMap<UInt, Job>()
    private class Subscription(val listener: (NotificationEvent) -> Unit)
    @Volatile
    private var listeners: List<Subscription> = emptyList()

    var notifications: List<NotificationItem> by mutableStateOf(emptyList())
        private set

    var activePopups: List<NotificationItem> by mutableStateOf(emptyList())
        private set

    private var _doNotDisturb: Boolean by mutableStateOf(false)
    val doNotDisturb: Boolean
        get() = _doNotDisturb

    val unreadCount: Int by derivedStateOf { notifications.count { !it.read } }

    /** Registration changes the immutable listener snapshot, never notification delivery. */
    fun subscribe(listener: (NotificationEvent) -> Unit): AutoCloseable {
        val subscription = Subscription(listener)
        synchronized(lock) { listeners = listeners + subscription }
        return AutoCloseable { synchronized(lock) { listeners = listeners - subscription } }
    }

    private fun publish(event: NotificationEvent) {
        for (subscription in listeners) runCatching { subscription.listener(event) }
    }

    fun setDoNotDisturb(enabled: Boolean) {
        val discarded = synchronized(lock) {
            _doNotDisturb = enabled
            if (enabled) {
                val hidden = activePopups.filter { it.urgency != NotificationUrgency.Critical }
                hidden.forEach { expirationJobs.remove(it.id)?.cancel() }
                activePopups = activePopups.filter { it.urgency == NotificationUrgency.Critical }
                hidden.filter { item -> notifications.none { it.generation == item.generation } }
            } else emptyList()
        }
        discarded.forEach { publish(NotificationEvent.Discarded(it, NotificationDiscardCause.Evicted)) }
    }

    fun notify(
        appName: String,
        replacesId: UInt,
        appIcon: String,
        summary: String,
        body: String,
        actions: List<String>,
        hints: Map<String, Variant<*>> = emptyMap(),
        expireTimeout: Int = -1,
        showPopup: Boolean = true,
        iconImage: ImageBitmap? = null,
        origin: NotificationOrigin = NotificationOrigin.Desktop,
    ): UInt {
        val parsedActions = buildList {
            var index = 0
            while (index + 1 < actions.size) {
                val key = actions[index]
                if (key.isNotBlank()) add(NotificationAction(key, actions[index + 1]))
                index += 2
            }
        }
        val urgency = parseUrgency(hints["urgency"])
        val category = parseStringHint(hints["category"])
        val desktopEntry = parseStringHint(hints["desktop-entry"]) ?: parseStringHint(hints["desktop_entry"])
        val transient = parseBooleanHint(hints["transient"]) ?: false
        val resident = parseBooleanHint(hints["resident"]) ?: false
        val discarded = ArrayList<NotificationEvent.Discarded>()
        val id = synchronized(lock) {
            val before = allItems()
            val previous = before.firstOrNull { it.id == replacesId }
            val id = if (replacesId != 0u && (previous == null || previous.origin == origin)) {
                if (replacesId >= nextId) nextId = replacesId + 1u
                replacesId
            } else {
                allocateId()
            }
            expirationJobs.remove(id)?.cancel()
            val item = NotificationItem(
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
                iconImage = iconImage,
                origin = origin,
                generation = nextGeneration++,
            )
            val existingIndex = notifications.indexOfFirst { it.id == id }
            notifications = if (existingIndex >= 0) {
                notifications.toMutableList().apply { set(existingIndex, item) }
            } else {
                (listOf(item) + notifications).take(MaxNotificationHistory)
            }
            activePopups = activePopups.filterNot { it.id == id }
            val displayPopup = showPopup && (!doNotDisturb || urgency == NotificationUrgency.Critical)
            if (displayPopup) activePopups = (listOf(item) + activePopups).take(MaxVisibleNotificationPopups)
            val after = allItems()
            for (old in before) {
                if (old.id == id) {
                    discarded += NotificationEvent.Discarded(old, NotificationDiscardCause.Replaced)
                } else if (after.none { it.generation == old.generation }) {
                    expirationJobs.remove(old.id)?.cancel()
                    discarded += NotificationEvent.Discarded(old, NotificationDiscardCause.Evicted)
                }
            }
            val effectiveTimeoutMs = resolveTimeoutMs(expireTimeout, urgency)
            if (displayPopup && effectiveTimeoutMs > 0L) {
                expirationJobs[id] = scope.launch {
                    delay(effectiveTimeoutMs)
                    onPopupExpired(id, item.generation)
                }
            }
            id
        }
        discarded.forEach(::publish)
        return id
    }

    private fun allItems(): List<NotificationItem> {
        var combined: MutableList<NotificationItem>? = null
        for (popup in activePopups) {
            if (notifications.none { it.generation == popup.generation }) {
                val items = combined ?: notifications.toMutableList().also { combined = it }
                items += popup
            }
        }
        return combined ?: notifications
    }

    private fun find(id: UInt): NotificationItem? =
        notifications.firstOrNull { it.id == id } ?: activePopups.firstOrNull { it.id == id }

    private fun allocateId(): UInt {
        while (nextId == 0u || find(nextId) != null) nextId += 1u
        return nextId.also { nextId += 1u }
    }

    private fun resolveTimeoutMs(expireTimeout: Int, urgency: NotificationUrgency): Long = when {
        urgency == NotificationUrgency.Critical && expireTimeout <= 0 -> 0L
        expireTimeout == 0 -> ZeroTimeoutFallbackMs
        expireTimeout < 0 -> defaultTimeoutMs
        else -> expireTimeout.toLong()
    }

    private fun onPopupExpired(id: UInt, generation: Long) {
        val event: NotificationEvent? = synchronized(lock) {
            val current = find(id)?.takeIf { it.generation == generation } ?: return@synchronized null
            expirationJobs.remove(id)
            activePopups = activePopups.filterNot { it.id == id }
            when {
                current.transient -> {
                    notifications = notifications.filterNot { it.id == id }
                    NotificationEvent.Closed(current, NotificationCloseReason.Expired)
                }
                notifications.none { it.generation == generation } ->
                    NotificationEvent.Discarded(current, NotificationDiscardCause.Evicted)
                else -> null
            }
        }
        event?.let(::publish)
    }

    /** Dismisses only the toast, retaining non-transient notification history. */
    fun dismissPopup(id: UInt) = dismissPopupRevision(id, null)

    fun dismissPopup(item: NotificationItem) = dismissPopupRevision(item.id, item.generation)

    private fun dismissPopupRevision(id: UInt, generation: Long?) {
        val event: NotificationEvent? = synchronized(lock) {
            val current = find(id)?.takeIf { generation == null || it.generation == generation }
                ?: return@synchronized null
            expirationJobs.remove(id)?.cancel()
            activePopups = activePopups.filterNot { it.id == id }
            when {
                current.transient -> {
                    notifications = notifications.filterNot { it.id == id }
                    NotificationEvent.Closed(current, NotificationCloseReason.Dismissed)
                }
                notifications.none { it.generation == current.generation } ->
                    NotificationEvent.Discarded(current, NotificationDiscardCause.Evicted)
                else -> null
            }
        }
        event?.let(::publish)
    }

    fun dismissNotification(
        id: UInt,
        reason: NotificationCloseReason = NotificationCloseReason.Dismissed,
    ): Boolean = dismissRevision(id, null, reason)

    fun dismissNotification(
        item: NotificationItem,
        reason: NotificationCloseReason = NotificationCloseReason.Dismissed,
    ): Boolean = dismissRevision(item.id, item.generation, reason)

    private fun dismissRevision(id: UInt, generation: Long?, reason: NotificationCloseReason): Boolean {
        val removed = synchronized(lock) {
            val current = find(id)?.takeIf { generation == null || it.generation == generation }
                ?: return@synchronized null
            expirationJobs.remove(id)?.cancel()
            notifications = notifications.filterNot { it.id == id }
            activePopups = activePopups.filterNot { it.id == id }
            current
        } ?: return false
        publish(NotificationEvent.Closed(removed, reason))
        return true
    }

    /** Legacy clients cannot close notifications owned by the portal. */
    fun closeFromDbus(id: UInt) {
        val generation = synchronized(lock) { find(id)?.takeIf { it.origin == NotificationOrigin.Desktop }?.generation }
            ?: return
        dismissRevision(id, generation, NotificationCloseReason.ClosedByCall)
    }

    /** Legacy/SDK numeric-ID interactions do not confer access to a portal revision. */
    fun invokeAction(id: UInt, actionKey: String) {
        val item = synchronized(lock) { find(id)?.takeIf { it.origin == NotificationOrigin.Desktop } } ?: return
        invokeAction(item, actionKey)
    }

    /** UI captures the actual revision, including for the reused `default` action key. */
    fun invokeAction(item: NotificationItem, actionKey: String) {
        var popupOnly = false
        val target = synchronized(lock) {
            val current = find(item.id)?.takeIf { it.generation == item.generation && it.origin == item.origin }
                ?: return@synchronized null
            if (current.actions.none { it.key == actionKey }) return@synchronized null
            expirationJobs.remove(item.id)?.cancel()
            activePopups = activePopups.filterNot { it.id == item.id }
            popupOnly = notifications.none { it.generation == current.generation }
            notifications = notifications.map { if (it.id == item.id) it.copy(read = true) else it }
            current
        } ?: return
        publish(NotificationEvent.ActionInvoked(target, actionKey))
        if (!target.resident) {
            if (popupOnly) publish(NotificationEvent.Closed(target, NotificationCloseReason.Dismissed))
            else dismissRevision(target.id, target.generation, NotificationCloseReason.Dismissed)
        } else if (popupOnly) {
            publish(NotificationEvent.Discarded(target, NotificationDiscardCause.Evicted))
        }
    }

    fun clearAll() {
        val removed = synchronized(lock) {
            val items = allItems()
            expirationJobs.values.forEach { it.cancel() }
            expirationJobs.clear()
            notifications = emptyList()
            activePopups = emptyList()
            items
        }
        removed.forEach { publish(NotificationEvent.Closed(it, NotificationCloseReason.Dismissed)) }
    }

    fun markAllRead() {
        synchronized(lock) {
            if (notifications.any { !it.read }) notifications = notifications.map { if (it.read) it else it.copy(read = true) }
        }
    }

    private fun parseUrgency(variant: Variant<*>?): NotificationUrgency {
        val level = when (variant?.sig) {
            "y" -> (variant.value as? Byte)?.toInt()?.and(0xff)?.toLong()
            "n" -> (variant.value as? Short)?.toLong()
            "i" -> (variant.value as? Int)?.toLong()
            "u" -> (variant.value as? UInt32)?.toLong()
            else -> null
        }
        return when (level) {
            0L -> NotificationUrgency.Low
            2L -> NotificationUrgency.Critical
            else -> NotificationUrgency.Normal
        }
    }

    private fun parseStringHint(variant: Variant<*>?): String? =
        if (variant?.sig == "s") (variant.value as? String)?.takeIf { it.isNotBlank() } else null

    private fun parseBooleanHint(variant: Variant<*>?): Boolean? = when (variant?.sig) {
        "b" -> variant.value as? Boolean
        "y" -> (variant.value as? Byte)?.let { it != 0.toByte() }
        else -> null
    }
}

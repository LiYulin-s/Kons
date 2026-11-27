package uk.yurin.kons.extra.appindicator

/**
 * Pure state machine for `org.kde.StatusNotifierWatcher` item & host tracking.
 */
class StatusNotifierRegistry {
    private val itemsByKey = LinkedHashMap<String, RegisteredEntry>()
    private val hosts = LinkedHashSet<String>()

    data class RegisteredEntry(
        val key: String,
        val service: String,
        val objectPath: String,
        val ownerBusName: String,
    )

    val registeredItemKeys: List<String>
        get() = itemsByKey.keys.toList()

    val isHostRegistered: Boolean
        get() = hosts.isNotEmpty()

    /**
     * Normalizes a `RegisterStatusNotifierItem(serviceOrPath)` argument per the SNI spec:
     * - If [serviceOrPath] starts with `/`, the item lives on [sender] at that object path.
     * - If [serviceOrPath] contains `/` (e.g. `org.example.App/StatusNotifierItem`), split service and path.
     * - Otherwise [serviceOrPath] is a D-Bus service name and the object path defaults to `/StatusNotifierItem`.
     */
    fun registerItem(
        serviceOrPath: String,
        sender: String,
        resolvedOwner: String? = null,
    ): RegisteredEntry? {
        val trimmed = serviceOrPath.trim()
        if (trimmed.isEmpty()) return null
        val (service, path) = parseServiceAndPath(trimmed, sender) ?: return null
        val key = "$service$path"
        val owner = resolvedOwner?.takeIf { it.isNotBlank() } ?: if (service.startsWith(":")) service else sender
        val entry = RegisteredEntry(key = key, service = service, objectPath = path, ownerBusName = owner)
        val previous = itemsByKey.put(key, entry)
        return if (previous == null) entry else null
    }

    fun registerHost(service: String): Boolean {
        val trimmed = service.trim()
        if (trimmed.isEmpty()) return false
        return hosts.add(trimmed)
    }

    fun unregisterKey(key: String): RegisteredEntry? = itemsByKey.remove(key)

    /** Removes all items and hosts owned by a D-Bus name that vanished (`newOwner == ""`). */
    fun onNameOwnerVanished(name: String, oldOwner: String): List<RegisteredEntry> {
        hosts.remove(name)
        hosts.remove(oldOwner)
        val removed = ArrayList<RegisteredEntry>()
        val iterator = itemsByKey.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.service == name || entry.ownerBusName == name || (oldOwner.isNotEmpty() && entry.ownerBusName == oldOwner)) {
                removed += entry
                iterator.remove()
            }
        }
        return removed
    }

    companion object {
        fun parseServiceAndPath(serviceOrPath: String, sender: String = ""): Pair<String, String>? {
            val trimmed = serviceOrPath.trim()
            if (trimmed.isEmpty()) return null
            return when {
                trimmed.startsWith("/") -> {
                    val bus = sender.trim()
                    if (bus.isEmpty()) null else bus to trimmed
                }
                '/' in trimmed -> {
                    val slash = trimmed.indexOf('/')
                    val service = trimmed.substring(0, slash).trim()
                    val path = trimmed.substring(slash).trim()
                    if (service.isEmpty() || !path.startsWith("/")) null else service to path
                }
                else -> trimmed to "/StatusNotifierItem"
            }
        }
    }
}

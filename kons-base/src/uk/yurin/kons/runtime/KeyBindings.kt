package uk.yurin.kons.runtime

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/**
 * Immutable snapshot attached as a physical [KeyEvent]'s native event, never a native struct pointer.
 *
 * @property deviceId Runtime-local keyboard identity, sequential and never reused after detachment.
 * @property evdevCode Raw evdev code, without XKB's keycode offset.
 * @property timestampMillis Monotonic milliseconds since this compositor runtime started.
 */
data class KeyBindingEvent(
    val deviceId: Long,
    val evdevCode: Int,
    val timestampMillis: ULong,
)

/** A consumed press owns its physical key until release, independent of later modifiers or grabs. */
interface KeyBindingHandler {
    fun onPress(event: KeyEvent, physical: KeyBindingEvent): Boolean
    fun onRelease(event: KeyEvent, physical: KeyBindingEvent)
}

/**
 * Compositor-level bindings, consulted before Compose and native clients. New presses respect native
 * keyboard grabs; repeats and releases of an already consumed press stay with its original handler.
 * Unregistering, removing a keyboard or closing ends ownership once and swallows the physical tail.
 * All methods, including registration close actions, belong to the compositor owner thread.
 */
@OptIn(InternalComposeUiApi::class)
class KeyBindings internal constructor(
    private val assertThread: () -> Unit,
    timestampMillis: () -> ULong,
    private val keysymResolver: (String) -> Key?,
) : AutoCloseable {
    /** A detached instance has no keyboard and therefore cannot resolve keysym suggestions. */
    constructor() : this(ownerThreadCheck(), monotonicMillisClock(), { null })

    private val clock = timestampMillis
    private var newest: Registration? = null
    private val heldByDevice = HashMap<Long, DeviceKeys>()
    private var firstHeld: HeldKey? = null
    private var lastHeld: HeldKey? = null
    private var closed = false

    /** Registers [handler], newest first. Closing the registration releases its owned keys once. */
    fun register(handler: KeyBindingHandler): AutoCloseable {
        assertThread()
        check(!closed) { "KeyBindings is closed" }
        val registration = Registration(handler, newest)
        newest?.newer = registration
        newest = registration
        return registration
    }

    /** Resolves only keys present at level zero of the available keyboard's current keymap/layout. */
    fun resolveKeysym(name: String): Key? {
        assertThread()
        return if (closed) null else keysymResolver(name)
    }

    /** The same monotonic, runtime-relative clock used by physical and forced-release snapshots. */
    fun timestampMillis(): ULong {
        assertThread()
        return clock()
    }

    /** Must run before checking the native grab: an owned repeat or release cannot change routes. */
    internal fun dispatchHeld(event: KeyEvent, physical: KeyBindingEvent): Boolean {
        assertThread()
        if (event.type != KeyEventType.KeyDown && event.type != KeyEventType.KeyUp) return false
        val deviceHeld = heldByDevice[physical.deviceId]?.held ?: return false
        val held = deviceHeld[physical.evdevCode] ?: return false
        if (event.type == KeyEventType.KeyUp) {
            deviceHeld.remove(physical.evdevCode)
            unlink(held)
            val owner = held.owner
            held.owner = null
            owner?.handler?.onRelease(event, physical)
        }
        return true
    }

    /** Only a new physical press that is not owned by a native grab may enter this path. */
    internal fun dispatchPress(event: KeyEvent, physical: KeyBindingEvent): Boolean {
        assertThread()
        if (closed || event.type != KeyEventType.KeyDown || newest == null) return false
        val device = heldByDevice.getOrPut(physical.deviceId) { DeviceKeys() }
        if (device.held.containsKey(physical.evdevCode)) return true
        if (device.removed) return false
        var registration = newest
        while (registration != null) {
            // Keep the traversal stable if the callback removes itself or another registration.
            val older = registration.older
            if (registration.registered && registration.handler.onPress(event, physical)) {
                val held = HeldKey(registration, event, physical, lastHeld)
                device.held[physical.evdevCode] = held
                if (lastHeld == null) firstHeld = held else lastHeld!!.next = held
                lastHeld = held
                // Lifecycle changes are allowed from inside the press callback too.
                if (closed || device.removed || !registration.registered) releaseHeld(held)
                return true
            }
            registration = older
        }
        return false
    }

    /** Ends this device's handlers; their markers still absorb any already queued physical tail. */
    internal fun removeDevice(deviceId: Long) {
        assertThread()
        heldByDevice[deviceId]?.removed = true
        endHeldKeys(deviceId = deviceId)
    }

    override fun close() {
        assertThread()
        if (closed) return
        closed = true
        var registration = newest
        newest = null
        while (registration != null) {
            registration.registered = false
            registration = registration.older
        }
        endHeldKeys()
    }

    private fun unlink(held: HeldKey) {
        if (held.previous == null) firstHeld = held.next else held.previous!!.next = held.next
        if (held.next == null) lastHeld = held.previous else held.next!!.previous = held.previous
    }

    private fun endHeldKeys(registration: Registration? = null, deviceId: Long? = null) {
        var failure: Throwable? = null
        var held = firstHeld
        while (held != null) {
            val next = held.next
            if (held.owner != null && (registration == null || held.owner === registration) &&
                (deviceId == null || held.physical.deviceId == deviceId)
            ) {
                try {
                    releaseHeld(held)
                } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
                }
            }
            held = next
        }
        failure?.let { throw it }
    }

    private fun releaseHeld(held: HeldKey) {
        val owner = held.owner ?: return
        held.owner = null
        val physical = held.physical.copy(timestampMillis = clock())
        val event = KeyEvent(
            key = held.press.key,
            type = KeyEventType.KeyUp,
            isCtrlPressed = held.press.isCtrlPressed,
            isMetaPressed = held.press.isMetaPressed,
            isAltPressed = held.press.isAltPressed,
            isShiftPressed = held.press.isShiftPressed,
            nativeEvent = physical,
        )
        owner.handler.onRelease(event, physical)
    }

    private inner class Registration(
        val handler: KeyBindingHandler,
        var older: Registration?,
    ) : AutoCloseable {
        var newer: Registration? = null
        var registered = true

        override fun close() {
            assertThread()
            if (!registered) return
            registered = false
            if (newer == null) newest = older else newer!!.older = older
            older?.newer = newer
            endHeldKeys(registration = this)
        }
    }

    private class DeviceKeys {
        val held = HashMap<Int, HeldKey>()
        var removed = false
    }

    private class HeldKey(
        var owner: Registration?,
        val press: KeyEvent,
        val physical: KeyBindingEvent,
        var previous: HeldKey?,
    ) {
        var next: HeldKey? = null
    }
}

private fun ownerThreadCheck(): () -> Unit {
    val owner = Thread.currentThread()
    return { check(Thread.currentThread() === owner) { "KeyBindings accessed outside its owner thread" } }
}

private fun monotonicMillisClock(): () -> ULong {
    val start = System.nanoTime()
    return { ((System.nanoTime() - start) / 1_000_000).toULong() }
}

/** Bindings of the running compositor; detached instances keep previews and tests inert. */
val LocalKeyBindings = staticCompositionLocalOf { KeyBindings() }

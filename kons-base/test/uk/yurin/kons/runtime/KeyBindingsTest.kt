package uk.yurin.kons.runtime

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(InternalComposeUiApi::class)
class KeyBindingsTest {
    private class Seen(val event: KeyEvent, val physical: KeyBindingEvent)

    private class RecordingHandler(
        val accepts: (KeyEvent, KeyBindingEvent) -> Boolean = { _, _ -> true },
    ) : KeyBindingHandler {
        val presses = ArrayList<Seen>()
        val releases = ArrayList<Seen>()

        override fun onPress(event: KeyEvent, physical: KeyBindingEvent): Boolean {
            presses += Seen(event, physical)
            return accepts(event, physical)
        }

        override fun onRelease(event: KeyEvent, physical: KeyBindingEvent) {
            releases += Seen(event, physical)
        }
    }

    private class Clock(var now: ULong = 10uL) {
        fun bindings(resolver: (String) -> Key? = { null }) = KeyBindings(
            assertThread = {},
            timestampMillis = { now },
            keysymResolver = resolver,
        )
    }

    private fun event(
        physical: KeyBindingEvent,
        type: KeyEventType = KeyEventType.KeyDown,
        key: Key = Key.F12,
        meta: Boolean = false,
    ) = KeyEvent(key, type, isMetaPressed = meta, nativeEvent = physical)

    /** Mirrors the adapter's two phases, including observing a grab only after held ownership. */
    private fun route(
        bindings: KeyBindings,
        physical: KeyBindingEvent,
        type: KeyEventType = KeyEventType.KeyDown,
        key: Key = Key.F12,
        meta: Boolean = false,
        newPress: Boolean = true,
        grabbed: () -> Boolean = { false },
    ): Boolean {
        val event = event(physical, type, key, meta)
        if (bindings.dispatchHeld(event, physical)) return true
        return !grabbed() && newPress && bindings.dispatchPress(event, physical)
    }

    @Test
    fun originalHandlerReceivesReleaseEvenAfterNewerRegistration() {
        val bindings = Clock().bindings()
        val original = RecordingHandler()
        bindings.register(original)
        val press = KeyBindingEvent(1L, 88, 10uL)
        assertTrue(route(bindings, press, meta = true))
        assertSame(press, original.presses.single().physical)

        val newer = RecordingHandler()
        bindings.register(newer)
        val release = press.copy(timestampMillis = 20uL)
        assertTrue(route(bindings, release, KeyEventType.KeyUp))
        assertSame(release, original.releases.single().physical)
        assertEquals(KeyEventType.KeyUp, original.releases.single().event.type)
        assertTrue(newer.presses.isEmpty())
        assertTrue(newer.releases.isEmpty())
        assertFalse(route(bindings, release, KeyEventType.KeyUp))
    }

    @Test
    fun newestHandlerWinsAndRejectedPressesHaveNoReleaseOwner() {
        val bindings = Clock().bindings()
        val older = RecordingHandler()
        bindings.register(older)
        val newer = RecordingHandler { _, physical -> physical.evdevCode == 88 }
        bindings.register(newer)

        val newestKey = KeyBindingEvent(1L, 88, 10uL)
        assertTrue(route(bindings, newestKey))
        assertTrue(route(bindings, newestKey, KeyEventType.KeyUp))
        assertTrue(older.presses.isEmpty())
        assertEquals(1, newer.releases.size)

        val olderKey = KeyBindingEvent(1L, 87, 11uL)
        assertTrue(route(bindings, olderKey))
        assertTrue(route(bindings, olderKey, KeyEventType.KeyUp))
        assertEquals(1, older.releases.size)
        assertEquals(1, newer.releases.size)

        val rejected = RecordingHandler { _, _ -> false }
        val detached = Clock().bindings()
        detached.register(rejected)
        assertFalse(route(detached, newestKey))
        assertFalse(route(detached, newestKey, KeyEventType.KeyUp))
        assertTrue(rejected.releases.isEmpty())
    }

    @Test
    fun consumedRepeatsAndReleasePrecedeEvenObservingANativeGrab() {
        val bindings = Clock().bindings()
        val handler = RecordingHandler()
        bindings.register(handler)
        val physical = KeyBindingEvent(2L, 88, 10uL)
        assertTrue(route(bindings, physical))
        repeat(3) { index ->
            assertTrue(route(
                bindings,
                physical.copy(timestampMillis = (20 + index).toULong()),
                newPress = false,
                grabbed = { error("owned repeats must not observe a new native grab") },
            ))
        }
        assertEquals(1, handler.presses.size)
        assertTrue(route(
            bindings,
            physical.copy(timestampMillis = 30uL),
            KeyEventType.KeyUp,
            grabbed = { error("owned releases must not observe a new native grab") },
        ))
        assertEquals(1, handler.releases.size)
    }

    @Test
    fun newPressHonorsNativeGrabAndUnownedRepeatDoesNotStartABinding() {
        val bindings = Clock().bindings()
        val handler = RecordingHandler()
        bindings.register(handler)
        val physical = KeyBindingEvent(3L, 88, 10uL)
        assertFalse(route(bindings, physical, grabbed = { true }))
        // The grab ended, but this is still the tail of the grab's original press.
        assertFalse(route(bindings, physical.copy(timestampMillis = 20uL), newPress = false))
        assertFalse(route(bindings, physical.copy(timestampMillis = 30uL), KeyEventType.KeyUp))
        assertTrue(handler.presses.isEmpty())
        assertTrue(handler.releases.isEmpty())
        assertTrue(route(bindings, physical.copy(timestampMillis = 40uL)))
        assertEquals(1, handler.presses.size)
    }

    @Test
    fun releasingModifierBeforeTriggerStillReleasesOriginalActivation() {
        val bindings = Clock().bindings()
        val handler = RecordingHandler { event, _ -> event.key == Key.F12 && event.isMetaPressed }
        bindings.register(handler)
        val modifier = KeyBindingEvent(4L, 125, 10uL)
        val trigger = KeyBindingEvent(4L, 88, 11uL)
        assertFalse(route(bindings, modifier, key = Key.MetaLeft, meta = true))
        assertTrue(route(bindings, trigger, meta = true))
        assertFalse(route(bindings, modifier.copy(timestampMillis = 20uL), KeyEventType.KeyUp, Key.MetaLeft))
        assertTrue(route(bindings, trigger.copy(timestampMillis = 21uL), KeyEventType.KeyUp))
        assertEquals(1, handler.releases.size)
        assertEquals(88, handler.releases.single().physical.evdevCode)
        assertFalse(handler.releases.single().event.isMetaPressed)
    }

    @Test
    fun unregisterEndsOnceAtCurrentTimeAndSwallowsRepeatAndPhysicalRelease() {
        val clock = Clock()
        val bindings = clock.bindings()
        val original = RecordingHandler()
        val registration = bindings.register(original)
        val physical = KeyBindingEvent(5L, 88, 10uL)
        assertTrue(route(bindings, physical, meta = true))
        clock.now = 42uL
        registration.close()
        registration.close()
        val ended = original.releases.single()
        assertEquals(physical.copy(timestampMillis = 42uL), ended.physical)
        assertEquals(Key.F12, ended.event.key)
        assertEquals(KeyEventType.KeyUp, ended.event.type)
        assertTrue(ended.event.isMetaPressed)
        assertEquals(10uL, physical.timestampMillis)

        val replacement = RecordingHandler()
        bindings.register(replacement)
        assertTrue(route(bindings, physical.copy(timestampMillis = 43uL), newPress = false, grabbed = { true }))
        assertTrue(route(bindings, physical.copy(timestampMillis = 44uL), KeyEventType.KeyUp, grabbed = { true }))
        assertEquals(1, original.releases.size)
        assertTrue(replacement.presses.isEmpty())
        assertTrue(replacement.releases.isEmpty())
        assertTrue(route(bindings, physical.copy(timestampMillis = 45uL)))
        assertEquals(1, replacement.presses.size)
    }

    @Test
    fun identicalCodesOnTwoDevicesHaveIndependentOwnersAndDeviceRemoval() {
        val clock = Clock()
        val bindings = clock.bindings()
        val handler = RecordingHandler()
        bindings.register(handler)
        val first = KeyBindingEvent(6L, 88, 10uL)
        val second = KeyBindingEvent(7L, 88, 11uL)
        assertTrue(route(bindings, first))
        assertTrue(route(bindings, second))
        clock.now = 50uL
        bindings.removeDevice(first.deviceId)
        bindings.removeDevice(first.deviceId)
        assertEquals(listOf(first.copy(timestampMillis = 50uL)), handler.releases.map { it.physical })
        assertTrue(route(bindings, first.copy(timestampMillis = 51uL), KeyEventType.KeyUp))
        assertFalse(route(bindings, first.copy(timestampMillis = 52uL)))
        assertTrue(route(bindings, second.copy(timestampMillis = 53uL), newPress = false))
        val secondRelease = second.copy(timestampMillis = 54uL)
        assertTrue(route(bindings, secondRelease, KeyEventType.KeyUp))
        assertEquals(listOf(first.copy(timestampMillis = 50uL), secondRelease), handler.releases.map { it.physical })
        // A reattached keyboard has a fresh ID, even if its native address/code is reused.
        assertTrue(route(bindings, KeyBindingEvent(8L, 88, 55uL)))
    }

    @Test
    fun closeEndsEveryOwnedKeyOnceAndAbsorbsAllPhysicalTails() {
        val clock = Clock()
        val bindings = clock.bindings { Key.F12 }
        val handler = RecordingHandler()
        val registration = bindings.register(handler)
        val keys = listOf(KeyBindingEvent(9L, 88, 10uL), KeyBindingEvent(10L, 87, 11uL))
        keys.forEach { assertTrue(route(bindings, it)) }
        clock.now = 60uL
        bindings.close()
        bindings.close()
        registration.close()
        assertEquals(keys.map { it.copy(timestampMillis = 60uL) }, handler.releases.map { it.physical })
        for (key in keys) {
            assertTrue(route(bindings, key.copy(timestampMillis = 61uL), newPress = false, grabbed = { true }))
            assertTrue(route(bindings, key.copy(timestampMillis = 62uL), KeyEventType.KeyUp, grabbed = { true }))
        }
        assertEquals(2, handler.releases.size)
        assertFalse(route(bindings, KeyBindingEvent(11L, 88, 63uL)))
        assertNull(bindings.resolveKeysym("F12"))
        assertFailsWith<IllegalStateException> { bindings.register(handler) }
    }

    @Test
    fun acceptingCallbackCanUnregisterCloseOrRemoveItsDeviceWithoutLeakingActivation() {
        val terminations: List<(KeyBindings, AutoCloseable, Long) -> Unit> = listOf(
            { _, registration, _ -> registration.close() },
            { bindings, _, _ -> bindings.close() },
            { bindings, _, device -> bindings.removeDevice(device) },
        )
        for (terminate in terminations) {
            val clock = Clock(70uL)
            val bindings = clock.bindings()
            lateinit var registration: AutoCloseable
            val handler = RecordingHandler { _, physical ->
                terminate(bindings, registration, physical.deviceId)
                true
            }
            registration = bindings.register(handler)
            val physical = KeyBindingEvent(12L, 88, 10uL)
            assertTrue(route(bindings, physical))
            assertEquals(listOf(physical.copy(timestampMillis = 70uL)), handler.releases.map { it.physical })
            assertTrue(route(bindings, physical.copy(timestampMillis = 71uL), KeyEventType.KeyUp))
            assertEquals(1, handler.releases.size)
        }
    }

    @Test
    fun unregisterDuringTraversalDoesNotCallRemovedHandlersOrCorruptPriority() {
        val bindings = Clock().bindings()
        val oldest = RecordingHandler()
        bindings.register(oldest)
        val middle = RecordingHandler()
        val middleRegistration = bindings.register(middle)
        val newest = RecordingHandler { _, _ -> middleRegistration.close(); false }
        val newestRegistration = bindings.register(newest)
        assertTrue(route(bindings, KeyBindingEvent(13L, 88, 10uL)))
        assertTrue(middle.presses.isEmpty())
        assertEquals(1, oldest.presses.size)
        newestRegistration.close()
        assertTrue(route(bindings, KeyBindingEvent(13L, 87, 11uL)))
        assertEquals(1, newest.presses.size)
        assertEquals(2, oldest.presses.size)
    }

    @Test
    fun failedReleaseStillEndsOtherKeysAndCannotReleaseAnyOfThemTwice() {
        val bindings = Clock().bindings()
        val released = ArrayList<Int>()
        val registration = bindings.register(object : KeyBindingHandler {
            override fun onPress(event: KeyEvent, physical: KeyBindingEvent) = true
            override fun onRelease(event: KeyEvent, physical: KeyBindingEvent) {
                released += physical.evdevCode
                throw IllegalStateException("release ${physical.evdevCode}")
            }
        })
        val keys = listOf(KeyBindingEvent(14L, 88, 10uL), KeyBindingEvent(14L, 87, 11uL))
        keys.forEach { assertTrue(route(bindings, it)) }
        val error = assertFailsWith<IllegalStateException> { registration.close() }
        assertEquals(listOf(88, 87), released)
        assertEquals(1, error.suppressed.size)
        registration.close()
        bindings.close()
        keys.forEach { assertTrue(route(bindings, it, KeyEventType.KeyUp)) }
        assertEquals(listOf(88, 87), released)
    }

    @Test
    fun resolverAndTimestampDelegateWithoutInventingADetachedKeyboard() {
        assertNull(KeyBindings().resolveKeysym("a"))
        val names = ArrayList<String>()
        val clock = Clock(123uL)
        val bindings = clock.bindings { name ->
            names += name
            if (name == "F12") Key.F12 else null
        }
        assertEquals(Key.F12, bindings.resolveKeysym("F12"))
        assertNull(bindings.resolveKeysym("absent"))
        assertEquals(listOf("F12", "absent"), names)
        assertEquals(123uL, bindings.timestampMillis())
        clock.now = 456uL
        assertEquals(456uL, bindings.timestampMillis())
        bindings.close()
        assertNull(bindings.resolveKeysym("F12"))
        assertEquals(listOf("F12", "absent"), names)
    }

    @Test
    fun publicMethodsAndRegistrationCloseAreOwnerThreadOnly() {
        val bindings = KeyBindings()
        val handler = RecordingHandler()
        val registration = bindings.register(handler)
        val operations: List<() -> Unit> = listOf(
            { bindings.register(handler) },
            { bindings.resolveKeysym("a") },
            { bindings.timestampMillis() },
            { registration.close() },
            { bindings.close() },
        )
        for (operation in operations) {
            var failure: Throwable? = null
            val worker = Thread { failure = runCatching(operation).exceptionOrNull() }
            worker.start()
            worker.join()
            assertIs<IllegalStateException>(failure)
        }
        registration.close()
        bindings.close()
    }
}

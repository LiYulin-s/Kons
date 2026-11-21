package uk.yurin.kons.input

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import uk.yurin.kons.runtime.PortalModalInputGate
import uk.yurin.wlroots.SeatCapabilities
import uk.yurin.wlroots.SeatState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PortalInputGateTest {
    private val idleSeat = SeatState(name = "portal-test-seat")

    @Test
    fun availabilityRequiresBothNativeAndRouterInitializationInEitherOrder() {
        val nativeFirst = PortalModalInputGate()
        assertFalse(nativeFirst.canPresent.value)
        nativeFirst.updateSeat(idleSeat)
        assertFalse(nativeFirst.canPresent.value)
        nativeFirst.router()
        assertTrue(nativeFirst.canPresent.value)

        val routerFirst = PortalModalInputGate()
        routerFirst.router()
        assertFalse(routerFirst.canPresent.value)
        routerFirst.updateSeat(idleSeat)
        assertTrue(routerFirst.canPresent.value)
    }

    @Test
    fun eachNativeGrabTouchCountAndDragIndependentlyReservesPresentation() {
        val gate = readyGate()
        val busyStates = listOf(
            idleSeat.copy(keyboardGrabbed = true),
            idleSeat.copy(pointerGrabbed = true),
            idleSeat.copy(touchGrabbed = true),
            idleSeat.copy(activeTouchCount = 1),
            idleSeat.copy(dragActive = true),
            idleSeat.copy(isAlive = false),
        )
        for (state in busyStates) {
            gate.updateSeat(state)
            assertFalse(gate.canPresent.value, state.toString())
            gate.updateSeat(idleSeat)
            assertTrue(gate.canPresent.value)
        }
    }

    @Test
    fun eachPhysicalSequenceAndRoutingCaptureIndependentlyReservesPresentation() {
        val gate = readyGate()
        val block: List<(PortalModalInputGate) -> Unit> = listOf(
            { it.router(physicalButtonsHeld = true) },
            { it.router(pointerCaptured = true) },
            { it.router(physicalTouchesHeld = true) },
            { it.router(touchCaptured = true) },
            { it.router(touchPointersActive = true) },
            { it.router(dragActive = true) },
        )
        for (reserve in block) {
            reserve(gate)
            assertFalse(gate.canPresent.value)
            gate.router()
            assertTrue(gate.canPresent.value)
        }
        gate.updateKeyboard(true)
        assertFalse(gate.canPresent.value)
        gate.updateKeyboard(false)
        assertTrue(gate.canPresent.value)
    }

    @Test
    fun nativeGrabEndingDuringKeyReleaseCannotStealItsTail() {
        val gate = readyGate()
        val physical = PhysicalInputState()
        physical.press(1L, 30)
        gate.updateKeyboard(physical.hasHeldInputs)
        gate.updateSeat(idleSeat.copy(keyboardGrabbed = true))
        // A notify_key callback can synchronously end the native grab. The
        // physical inventory is released only after key dispatch returns.
        gate.updateSeat(idleSeat)
        assertFalse(gate.canPresent.value)
        physical.release(1L, 30)
        gate.updateKeyboard(physical.hasHeldInputs)
        assertTrue(gate.canPresent.value)
    }

    @Test
    fun physicalReleaseCannotOpenModalBeforeInputMethodDeliveryCompletes() {
        val gate = readyGate()
        gate.updateKeyboard(true)
        gate.updateInputMethodPending(true)
        gate.updateKeyboard(false)
        assertFalse(gate.canPresent.value)
        gate.updateInputMethodPending(false)
        assertTrue(gate.canPresent.value)
        gate.updateInputMethodPending(true)
        gate.close()
        gate.updateInputMethodPending(false)
        assertFalse(gate.canPresent.value)
    }

    @Test
    fun pointerReleaseRemainsReservedUntilCaptureAndDragCleanupFinishes() {
        val gate = readyGate()
        gate.router(physicalButtonsHeld = true, pointerCaptured = true, dragActive = true)
        gate.updateSeat(idleSeat.copy(pointerGrabbed = true, dragActive = true))
        gate.updateSeat(idleSeat)
        assertFalse(gate.canPresent.value)
        // The physical button may already be removed for Compose's release
        // event; the in-flight pointer transition remains in this same bit.
        gate.router(physicalButtonsHeld = true)
        assertFalse(gate.canPresent.value)
        gate.router()
        assertTrue(gate.canPresent.value)
    }

    @Test
    fun losingTouchRoutingReferencesDoesNotEndThePhysicalSequence() {
        val gate = readyGate()
        val physical = PhysicalInputState()
        physical.press(7L, 0)
        gate.router(physicalTouchesHeld = physical.hasHeldInputs, touchCaptured = true, touchPointersActive = true)
        gate.updateSeat(idleSeat.copy(activeTouchCount = 1))
        // Surface/client destruction can cancel the native point and remove
        // both captures and Compose pointers before a real up/cancel arrives.
        gate.updateSeat(idleSeat)
        gate.router(physicalTouchesHeld = physical.hasHeldInputs)
        assertFalse(gate.canPresent.value)
        physical.release(7L, 0)
        gate.router(physicalTouchesHeld = physical.hasHeldInputs)
        assertTrue(gate.canPresent.value)
    }

    @Test
    fun repeatsAndUnknownReleasesDoNotCorruptPhysicalInventory() {
        val physical = PhysicalInputState()
        assertFalse(physical.hasHeldInputs)
        assertTrue(physical.press(1L, 30))
        assertFalse(physical.press(1L, 30))
        assertFalse(physical.release(2L, 30))
        assertFalse(physical.release(1L, 31))
        assertTrue(physical.hasHeldInputs)
        assertTrue(physical.contains(30))
        assertTrue(physical.release(1L, 30))
        assertFalse(physical.release(1L, 30))
        assertFalse(physical.hasHeldInputs)
        assertFalse(physical.contains(30))
    }

    @Test
    fun identicalCodesOnSeparateDevicesRequireSeparateReleases() {
        val physical = PhysicalInputState()
        physical.press(1L, 30)
        physical.press(2L, 30)
        physical.release(1L, 30)
        assertTrue(physical.hasHeldInputs)
        assertTrue(physical.contains(30))
        physical.release(2L, 30)
        assertFalse(physical.hasHeldInputs)
    }

    @Test
    fun detachRemovesOnlyItsOwnKeysButtonsOrTouchIds() {
        val gate = readyGate()
        val physical = PhysicalInputState()
        physical.press(1L, 0)
        physical.press(1L, 1)
        physical.press(2L, 0)
        gate.updateKeyboard(physical.hasHeldInputs)
        assertTrue(physical.removeDevice(1L))
        assertFalse(physical.removeDevice(1L))
        gate.updateKeyboard(physical.hasHeldInputs)
        assertFalse(gate.canPresent.value)
        assertTrue(physical.contains(0))
        assertFalse(physical.contains(1))
        assertTrue(physical.removeDevice(2L))
        gate.updateKeyboard(physical.hasHeldInputs)
        assertTrue(gate.canPresent.value)
        physical.press(3L, 4)
        physical.clear()
        assertFalse(physical.hasHeldInputs)
        assertFalse(physical.contains(4))
    }

    @Test
    fun overlappingBlockersAndUnrelatedSeatUpdatesPublishOnlyAvailabilityEdges() = runBlocking {
        val gate = PortalModalInputGate()
        val edges = ArrayList<Boolean>()
        val collector = launch(Dispatchers.Unconfined) { gate.canPresent.collect { edges.add(it) } }
        try {
            gate.updateSeat(idleSeat)
            gate.router()
            gate.updateSeat(idleSeat.copy(capabilities = SeatCapabilities(pointer = true), selectionPresent = true))
            gate.router()
            gate.updateKeyboard(false)
            gate.updateKeyboard(true)
            gate.updateKeyboard(true)
            gate.updateSeat(idleSeat.copy(pointerGrabbed = true))
            gate.router(physicalButtonsHeld = true)
            gate.updateKeyboard(false)
            gate.updateSeat(idleSeat)
            assertFalse(gate.canPresent.value)
            gate.router()
            gate.router()
            assertEquals(listOf(false, true, false, true), edges)
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun closeIsTerminalEvenWhenNativeAndRouterObserversFinishLater() {
        val gate = readyGate()
        gate.close()
        assertFalse(gate.canPresent.value)
        gate.updateKeyboard(true)
        gate.updateSeat(idleSeat.copy(keyboardGrabbed = true))
        gate.router(physicalButtonsHeld = true)
        gate.updateKeyboard(false)
        gate.updateSeat(idleSeat)
        gate.router()
        gate.close()
        assertFalse(gate.canPresent.value)

        val unopened = PortalModalInputGate()
        unopened.close()
        unopened.updateSeat(idleSeat)
        unopened.router()
        assertFalse(unopened.canPresent.value)
    }

    private fun readyGate(): PortalModalInputGate = PortalModalInputGate().also {
        it.updateSeat(idleSeat)
        it.router()
    }

    private fun PortalModalInputGate.router(
        physicalButtonsHeld: Boolean = false,
        pointerCaptured: Boolean = false,
        physicalTouchesHeld: Boolean = false,
        touchCaptured: Boolean = false,
        touchPointersActive: Boolean = false,
        dragActive: Boolean = false,
    ) = updateRouter(
        physicalButtonsHeld,
        pointerCaptured,
        physicalTouchesHeld,
        touchCaptured,
        touchPointersActive,
        dragActive,
    )
}

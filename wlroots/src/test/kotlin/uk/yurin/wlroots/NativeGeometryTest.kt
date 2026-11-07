package uk.yurin.wlroots

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeGeometryTest {

    @Test
    fun dimensionsUseExclusiveEdges() {
        val rect = NativeRect(10, 20, 30, 60)
        assertEquals(20, rect.width)
        assertEquals(40, rect.height)
    }

    @Test
    fun containsExcludesRightAndBottomEdges() {
        val rect = NativeRect(10, 20, 30, 60)
        assertTrue(rect.contains(10, 20))
        assertTrue(rect.contains(29, 59))
        assertFalse(rect.contains(30, 20))
        assertFalse(rect.contains(10, 60))
        assertFalse(rect.contains(9, 20))
    }

    @Test
    fun intersectsRejectsTouchingEdges() {
        val rect = NativeRect(0, 0, 10, 10)
        assertTrue(rect.intersects(NativeRect(5, 5, 15, 15)))
        assertTrue(rect.intersects(NativeRect(-5, -5, 5, 5)))
        assertFalse(rect.intersects(NativeRect(10, 0, 20, 10)))
        assertFalse(rect.intersects(NativeRect(0, 10, 10, 20)))
        assertFalse(rect.intersects(NativeRect(20, 20, 30, 30)))
    }

    @Test
    fun translateOffsetsAllEdges() {
        assertEquals(
            NativeRect(0, 0, 20, 40),
            NativeRect(10, 20, 30, 60).translate(-10, -20),
        )
    }

    @Test
    fun emptyExtentsAreDetected() {
        assertTrue(NativeRect(0, 0, 0, 10).isEmpty)
        assertTrue(NativeRect(0, 0, 10, 0).isEmpty)
        assertTrue(NativeRect(0, 0, -1, 10).isEmpty)
        assertFalse(NativeRect(0, 0, 1, 1).isEmpty)
        assertTrue(NativeSize.Zero.isEmpty)
        assertTrue(NativeSize(1, 0).isEmpty)
        assertFalse(NativeSize(1, 1).isEmpty)
    }
}

package cloud.rawkoon.tv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavRailTouchTest {
    @Test
    fun closedRailOnlyTakesTouchesInItsVisibleStrip() {
        assertTrue(railReceivesTouch(10f, isOpen = false, closedWidth = 120))
        assertTrue(railReceivesTouch(119f, isOpen = false, closedWidth = 120))
        assertFalse(railReceivesTouch(120f, isOpen = false, closedWidth = 120))
        assertFalse(railReceivesTouch(250f, isOpen = false, closedWidth = 120))
    }

    @Test
    fun openRailTakesTouchesAcrossItsOpenWidth() {
        assertTrue(railReceivesTouch(10f, isOpen = true, closedWidth = 120))
        assertTrue(railReceivesTouch(250f, isOpen = true, closedWidth = 120))
        assertTrue(railReceivesTouch(419f, isOpen = true, closedWidth = 120))
    }
}

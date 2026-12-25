package cloud.rawkoon.tv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavRailTouchTest {
    private fun state() = NavRailTouchState(closedWidth = 120)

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

    @Test
    fun openRailHandOffLastsExactlyOneHandledGesture() {
        val touch = state()
        touch.onFocusChanged(focusCleared = true, inTouchMode = true, railOpen = true)

        assertTrue(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
        touch.afterDispatch(RailTouchKind.DOWN, handled = true)
        assertTrue(touch.receives(250f, isOpen = false, RailTouchKind.MOVE))
        touch.afterDispatch(RailTouchKind.MOVE, handled = true)
        assertTrue(touch.receives(250f, isOpen = false, RailTouchKind.UP))
        touch.afterDispatch(RailTouchKind.UP, handled = true)

        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
    }

    @Test
    fun unhandledDownDisarmsHandOff() {
        val touch = state()
        touch.onFocusChanged(true, true, railOpen = true)

        assertTrue(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
        touch.afterDispatch(RailTouchKind.DOWN, handled = false)

        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
    }

    @Test
    fun gestureEndAndCancelDisarmHandOff() {
        val touch = state()
        touch.onFocusChanged(true, true, railOpen = true)
        touch.receives(250f, isOpen = false, RailTouchKind.DOWN)
        touch.afterDispatch(RailTouchKind.CANCEL, handled = false)
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))

        touch.onFocusChanged(true, true, railOpen = true)
        touch.onGestureEnded()
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
    }

    @Test
    fun nonTouchDispatchDisarmsHandOff() {
        val touch = state()
        touch.onFocusChanged(true, true, railOpen = true)
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.NON_TOUCH))
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))

        touch.onFocusChanged(true, true, railOpen = true)
        touch.onNonTouch()
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
    }

    @Test
    fun outsideTouchAndFocusLossDisarmHandOff() {
        val touch = state()
        touch.onFocusChanged(true, true, railOpen = true)
        touch.onTouchOutside()
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))

        touch.onFocusChanged(true, true, railOpen = true)
        touch.onWindowFocusLost()
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
    }

    @Test
    fun handOffOnlyArmsWithoutFocusInTouchModeWhileOpen() {
        val touch = state()
        touch.onFocusChanged(focusCleared = false, inTouchMode = true, railOpen = true)
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))

        touch.onFocusChanged(focusCleared = true, inTouchMode = false, railOpen = true)
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))

        touch.onFocusChanged(focusCleared = true, inTouchMode = true, railOpen = false)
        assertFalse(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))

        touch.onFocusChanged(focusCleared = true, inTouchMode = true, railOpen = true)
        assertTrue(touch.receives(250f, isOpen = false, RailTouchKind.DOWN))
    }
}

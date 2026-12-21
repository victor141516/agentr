package com.agentr.device

import com.agentr.device.ForegroundWindow.Type
import com.agentr.device.ForegroundWindow.Win
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundWindowTest {
    private fun pick(vararg w: Win) = ForegroundWindow.pick(w.toList())

    @Test fun systemNoticeOverAnAppIsNotTheForeground() {
        assertEquals(2, pick(Win(Type.SYSTEM, false, 3), Win(Type.OTHER, false, 2), Win(Type.APPLICATION, true, 0)))
    }

    @Test fun focusedSystemWindowIs() {
        // The notification shade or the lock screen over an app.
        assertEquals(0, pick(Win(Type.SYSTEM, true, 1), Win(Type.APPLICATION, false, 0)))
    }

    @Test fun withoutFocusTheTopmostAppWins() {
        assertEquals(1, pick(Win(Type.SYSTEM, false, 9), Win(Type.APPLICATION, false, 4), Win(Type.APPLICATION, false, 1)))
        // The keyboard or Agentr's bubble never count, even focused.
        assertEquals(1, pick(Win(Type.OTHER, true, 9), Win(Type.APPLICATION, false, 1)))
    }

    @Test fun nothingInFront() {
        assertNull(pick())
        assertNull(pick(Win(Type.SYSTEM, false, 1)))
    }
}

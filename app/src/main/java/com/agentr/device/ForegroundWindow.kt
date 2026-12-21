package com.agentr.device

/**
 * Which window is "the app in the foreground". Window events alone are not enough: transient system windows (the
 * clipboard notice, volume, toasts) send them too, without ever being what the user is in.
 */
object ForegroundWindow {
    enum class Type { APPLICATION, SYSTEM, OTHER }

    /** [layer]: higher is on top. */
    data class Win(val type: Type, val focused: Boolean, val layer: Int)

    /**
     * Index of the window in front: the focused one if it is an app's or the system's (the notification shade and the
     * lock screen take the focus; a notice does not), else the topmost app window. Null when there is neither.
     */
    fun pick(windows: List<Win>): Int? {
        val focused = windows.indexOfFirst { it.focused && it.type != Type.OTHER }
        if (focused >= 0) return focused
        return windows.withIndex().filter { it.value.type == Type.APPLICATION }.maxByOrNull { it.value.layer }?.index
    }
}

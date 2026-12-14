package com.agentr.tools.system

import android.content.Context
import android.os.PowerManager
import com.agentr.device.ScreenGuard
import com.agentr.tools.ToolCategory
import com.agentr.tools.bool
import com.agentr.tools.int
import com.agentr.tools.ok
import com.agentr.tools.schema
import com.agentr.tools.tool

/**
 * Keeps the screen on while the agent works on it, so the phone does not dim and lock between steps (a locked phone
 * with a PIN blocks every screen tool). One app-wide lock with a timeout, so a forgotten lock always expires.
 */
internal object ScreenWakeLock {
    private var lock: PowerManager.WakeLock? = null
    private var until = 0L

    val active: Boolean @Synchronized get() = lock?.isHeld == true

    /** Minutes left, 0 when not held. */
    val minutesLeft: Int @Synchronized get() =
        if (active) (((until - System.currentTimeMillis()) / 60_000) + 1).toInt().coerceAtLeast(0) else 0

    @Suppress("DEPRECATION") // SCREEN_BRIGHT_WAKE_LOCK is the only non-window way to keep the screen on.
    @Synchronized
    fun acquire(context: Context, minutes: Int) {
        release()
        val pm = context.getSystemService(PowerManager::class.java)
        lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "agentr:screen",
        ).apply {
            setReferenceCounted(false)
            acquire(minutes * 60_000L)
        }
        until = System.currentTimeMillis() + minutes * 60_000L
    }

    @Synchronized
    fun release() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
        until = 0
    }
}

internal val keepScreenOn = tool(
    name = "keep_screen_on",
    title = "Mantener la pantalla encendida",
    category = ToolCategory.SYSTEM,
    description = "Keep the phone's screen on (and wake it) so it does not dim and lock while you work on it, or release " +
        "that hold. Call it with on=true BEFORE a task that will read or act on the screen over several steps (opening " +
        "apps, tapping, typing, screenshots), and with on=false as soon as you finish that work. The hold expires by " +
        "itself after 'minutes'. It cannot unlock a phone that is already locked with a PIN.",
    parameters = schema {
        boolean("on", "true to keep the screen on, false to release it", required = true)
        integer("minutes", "How long at most to keep it on (default 10, max 60)")
    },
    summary = { a -> if (a.bool("on") == false) "Dejar que la pantalla se apague" else "Mantener la pantalla encendida" },
) { args ->
    if (args.bool("on") == false) {
        val was = ScreenWakeLock.active
        ScreenWakeLock.release()
        return@tool ok(if (was) "Released: the screen can turn off again." else "The screen was not being kept on.")
    }
    val minutes = (args.int("minutes") ?: 10).coerceIn(1, 60)
    ScreenWakeLock.acquire(context, minutes)
    // Wakes the phone and dismisses a non-secure lock screen, the same as before any screen tool.
    val problem = ScreenGuard.prepare(context, "read_screen")
    ok(
        "The screen will stay on for up to $minutes min (release it with on=false when done)." +
            (problem?.let { "\nNote: $it" } ?: ""),
    )
}

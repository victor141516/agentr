package com.agentr.device

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.delay

/**
 * Before a tool that reads or acts on the screen: wakes the phone if the screen is off and dismisses the lock
 * screen when it is not secure (swipe, or a trusted device such as the car's Bluetooth via Smart Lock). A
 * PIN/pattern lock cannot be bypassed: then the tool is not run and the model gets an explanation instead.
 */
object ScreenGuard {
    private val SCREEN_TOOLS = setOf(
        "read_screen", "find_elements", "take_screenshot", "ocr_screen", "tap", "long_press", "double_tap", "type_text",
        "swipe", "scroll", "press_key", "launch_app", "open_url", "start_intent", "open_settings", "share_text",
        "compose_email", "whatsapp_message", "show_alarms", "uninstall_app",
    )

    private fun awake(context: Context) = context.getSystemService(PowerManager::class.java).isInteractive
    private fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /** Null when the screen is usable (possibly after waking/unlocking it); otherwise a message for the model. */
    suspend fun prepare(context: Context, toolName: String): String? {
        if (toolName !in SCREEN_TOOLS) return null
        if (awake(context) && !locked(context)) return null
        val shell = PrivilegedShell.available(context)
            ?: return if (!awake(context)) OFF_NO_SHELL else LOCKED
        if (!awake(context)) {
            shell.exec("input keyevent KEYCODE_WAKEUP", 5_000)
            repeat(10) { if (awake(context)) return@repeat; delay(100) }
        }
        if (locked(context)) {
            // Works when the keyguard is not secure or a trust agent (Smart Lock) keeps the phone unlocked.
            shell.exec("wm dismiss-keyguard", 5_000)
            repeat(15) { if (!locked(context)) return@repeat; delay(100) }
        }
        return when {
            !awake(context) -> OFF_NO_SHELL
            locked(context) -> LOCKED
            else -> { delay(300); null }
        }
    }

    private const val LOCKED =
        "The phone's screen is locked with a PIN, pattern or fingerprint, so this screen tool was NOT run. Do not retry " +
            "screen tools now: tell the user briefly (by voice in conversation mode) that they need to unlock the phone, or " +
            "carry on with tools that do not need the screen. Tip for the user: adding the car's Bluetooth as a trusted " +
            "device in Smart Lock keeps the phone unlocked while driving."
    private const val OFF_NO_SHELL =
        "The phone's screen is off and could not be turned on (Shizuku is not available), so this screen tool was NOT run."
}

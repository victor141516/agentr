package com.agentr.device

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import com.agentr.agent.Notifications
import com.agentr.graph
import kotlinx.coroutines.delay

/**
 * Before a tool that reads or acts on the screen: wakes the phone if the screen is off and gets past the lock screen.
 * In order: dismiss it when it is not secure (swipe, or a trusted device such as the car's Bluetooth via Smart Lock);
 * type the PIN/password the user saved in Agentr (opt-in, Ajustes › Control del teléfono); otherwise notify the user
 * and wait a while for them to unlock. If it stays locked, the tool is not run and the model gets an explanation.
 * A screen unlocked with the saved PIN is locked again when the agent's run ends ([afterRun]).
 */
object ScreenGuard {
    private val SCREEN_TOOLS = setOf(
        "read_screen", "screen_act", "find_elements", "take_screenshot", "ocr_screen", "tap", "long_press", "double_tap", "type_text",
        "swipe", "scroll", "press_key", "launch_app", "open_url", "start_intent", "open_settings", "share_text",
        "compose_email", "whatsapp_message", "show_alarms", "uninstall_app",
    )

    /** How long to wait for the user to unlock after the notification. */
    private const val USER_UNLOCK_WAIT_MS = 120_000L

    /** The agent unlocked the phone with the saved PIN: lock it again when the run ends. */
    @Volatile private var unlockedWithPin = false

    private fun awake(context: Context) = context.getSystemService(PowerManager::class.java).isInteractive
    private fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun secure(context: Context) = context.getSystemService(KeyguardManager::class.java).isDeviceSecure

    private suspend fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            delay(100)
        }
        return condition()
    }

    /** Null when the screen is usable (possibly after waking/unlocking it); otherwise a message for the model. */
    suspend fun prepare(context: Context, toolName: String): String? {
        if (toolName !in SCREEN_TOOLS) return null
        if (awake(context) && !locked(context)) return null
        val shell = PrivilegedShell.available(context)
        if (shell != null) {
            if (!awake(context)) {
                shell.exec("input keyevent KEYCODE_WAKEUP", 5_000)
                waitUntil(1_000) { awake(context) }
            }
            val pin = context.graph.credentials.current.screenPin
            val coloros = context.graph.settings.current.unlockMethod == com.agentr.core.settings.UnlockMethod.COLOROS_SLIDE
            // ColorOS: dismiss-keyguard brings no PIN pad and only costs time before the screen dims; go straight to it.
            if (locked(context) && !(coloros && secure(context) && !pin.isNullOrEmpty())) {
                // Works when the keyguard is not secure or a trust agent (Smart Lock) keeps the phone unlocked;
                // on a secure keyguard it brings up the PIN pad (on stock Android; not on ColorOS).
                shell.exec("wm dismiss-keyguard", 5_000)
                waitUntil(1_500) { !locked(context) }
                trace("dismiss-keyguard: ${if (locked(context)) "sigue bloqueado" else "desbloqueado"}")
            }
            if (locked(context) && secure(context) && !pin.isNullOrEmpty()) {
                when (context.graph.settings.current.unlockMethod) {
                    com.agentr.core.settings.UnlockMethod.STANDARD -> unlockWithPin(context, shell, pin)
                    com.agentr.core.settings.UnlockMethod.COLOROS_SLIDE -> unlockColorOs(context, shell, pin)
                }
            } else if (locked(context)) {
                trace(if (pin.isNullOrEmpty()) "sin PIN guardado: aviso al usuario" else "bloqueo no seguro: aviso al usuario")
            }
        }
        if (awake(context) && locked(context)) askUser(context)
        return when {
            !awake(context) -> OFF_NO_SHELL
            locked(context) -> LOCKED
            else -> { delay(300); null }
        }
    }

    /** Types the saved PIN on the lock screen's PIN pad, the way the user would. */
    private suspend fun unlockWithPin(context: Context, shell: PrivilegedShell, pin: String) {
        repeat(2) { attempt ->
            if (attempt > 0) {
                // The PIN pad may not have been up: swipe up from the bottom to show it.
                val m = context.resources.displayMetrics
                val x = m.widthPixels / 2
                shell.exec("input swipe $x ${m.heightPixels * 85 / 100} $x ${m.heightPixels * 30 / 100} 200", 5_000)
                delay(500)
            } else delay(400)
            shell.exec("input text '${pin.replace("'", "'\\''")}' && input keyevent KEYCODE_ENTER", 5_000)
            if (waitUntil(2_500) { !locked(context) }) {
                unlockedWithPin = true
                trace("Standard: desbloqueado (intento ${attempt + 1})")
                return
            }
            trace("Standard: sigue bloqueado (intento ${attempt + 1})")
        }
    }

    /**
     * ColorOS 17 (OnePlus/OPPO): dismiss-keyguard leaves the fingerprint screen up with no PIN pad, and `input text`
     * does not reach it. Swiping up slowly brings the pad; each digit is pressed as a key, and the phone unlocks by
     * itself once the PIN is complete (Enter only if it did not).
     */
    private suspend fun unlockColorOs(context: Context, shell: PrivilegedShell, pin: String) {
        val m = context.resources.displayMetrics
        val x = m.widthPixels / 2
        // One shell call for the whole sequence (each call costs ~1 s, and the PIN screen dims fast): wake, swipe up
        // slowly to bring the pad, then each digit as a key. A password with letters is typed as text.
        val digits = pin.all { it.isDigit() }
        val typing = if (digits) pin.map { "input keyevent KEYCODE_$it" }.joinToString("; sleep 0.2; ")
        else "input text '${pin.replace("'", "'\\''")}'"
        val script = "input keyevent KEYCODE_WAKEUP; sleep 1; " +
            "input swipe $x ${m.heightPixels * 92 / 100} $x ${m.heightPixels * 32 / 100} 600; sleep 0.8; " +
            typing
        shell.exec(script, 15_000)
        trace("ColorOS: deslizado y PIN pulsado (${pin.length} teclas, una sola orden)")
        if (!waitUntil(2_000) { !locked(context) }) {
            shell.exec("input keyevent KEYCODE_ENTER", 5_000)
            waitUntil(2_000) { !locked(context) }
        }
        if (!locked(context)) unlockedWithPin = true
        trace("ColorOS: ${if (locked(context)) "sigue bloqueado" else "desbloqueado"}")
    }

    /** Each unlock step goes to the voice trace log, to see where it fails on a given phone (never the PIN itself). */
    private fun trace(step: String) = com.agentr.voice.VoiceTrace.mark("unlock", step)

    /** Notifies the user and waits a while for them to unlock the phone themselves. */
    private suspend fun askUser(context: Context) {
        Notifications.unlockNeeded(context)
        try {
            waitUntil(USER_UNLOCK_WAIT_MS) { !locked(context) }
        } finally {
            Notifications.cancelUnlockNeeded(context)
        }
    }

    /** The agent's run ended: if it unlocked the phone with the saved PIN, lock it again. */
    suspend fun afterRun(context: Context) {
        if (!unlockedWithPin) return
        unlockedWithPin = false
        if (locked(context) || !awake(context)) return
        PrivilegedShell.available(context)?.exec("input keyevent KEYCODE_SLEEP", 5_000)
    }

    /** Checks [pin] against the phone's lock credential (without unlocking anything). */
    suspend fun verifyPin(context: Context, pin: String): Result<Unit> {
        val shell = PrivilegedShell.available(context) ?: return Result.failure(IllegalStateException("Shizuku no está disponible."))
        if (!secure(context)) return Result.failure(IllegalStateException("El móvil no tiene PIN ni contraseña de bloqueo."))
        val r = shell.exec("cmd lock_settings verify --old '${pin.replace("'", "'\\''")}'", 10_000)
        val out = r.stdout + r.stderr
        return if (out.contains("verified", ignoreCase = true)) Result.success(Unit)
        else Result.failure(IllegalArgumentException("El PIN no es correcto."))
    }

    private const val LOCKED =
        "The phone's screen is locked with a PIN, pattern or fingerprint and the user did not unlock it, so this screen " +
            "tool was NOT run. Do not retry screen tools now: tell the user briefly (by voice in conversation mode) that they " +
            "need to unlock the phone, or carry on with tools that do not need the screen. Tip for the user: saving the " +
            "phone's PIN in Agentr › Ajustes › Control del teléfono lets the agent unlock it by itself."
    private const val OFF_NO_SHELL =
        "The phone's screen is off and could not be turned on (Shizuku is not available), so this screen tool was NOT run."
}

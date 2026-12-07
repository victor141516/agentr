package com.agentr.device.screen

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import com.agentr.core.settings.ControlMode
import com.agentr.device.AgentAccessibilityService
import com.agentr.device.DeviceCapabilities
import com.agentr.device.PrivilegedShell
import com.agentr.device.ShizukuState
import com.agentr.tools.ToolException

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

/** Reads and drives the UI. Every method throws [ToolException] with a model-facing message on failure. */
interface ScreenController {
    val kind: ControlKind

    suspend fun snapshot(): ScreenSnapshot

    suspend fun foregroundApp(): ForegroundApp

    /** Full-resolution software bitmap of the screen without Agentr's status overlay. Caller recycles it. */
    suspend fun screenshot(): Bitmap

    suspend fun tap(x: Int, y: Int)

    suspend fun longPress(x: Int, y: Int)

    suspend fun doubleTap(x: Int, y: Int)

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long)

    /** Returns a short description of how the element was activated. */
    suspend fun click(element: ScreenElement): String

    suspend fun longClick(element: ScreenElement): String

    /** Types into [element] (or the focused field); returns what happened, in English. */
    suspend fun typeText(text: String, element: ScreenElement?, clear: Boolean, submit: Boolean): String

    /** [direction] is where the content moves into view: DOWN reveals what is below. */
    suspend fun scroll(direction: ScrollDirection, element: ScreenElement?): String

    suspend fun pressKey(key: DeviceKey): String

    /** Waits until the UI has been quiet for a moment (bounded). */
    suspend fun awaitIdle()
}

/**
 * Keys and system actions for `press_key`. [globalAction] is used by the accessibility path when the device's
 * SDK is at least [globalActionSdk]; [shellCommand] by the shell path.
 */
enum class DeviceKey(
    val id: String,
    val spanish: String,
    val keyCode: Int,
    val globalAction: Int? = null,
    val globalActionSdk: Int = Build.VERSION_CODES.S,
    shellCommand: String? = null,
) {
    BACK("back", "Atrás", KeyEvent.KEYCODE_BACK, AccessibilityService.GLOBAL_ACTION_BACK),
    HOME("home", "Inicio", KeyEvent.KEYCODE_HOME, AccessibilityService.GLOBAL_ACTION_HOME),
    RECENTS("recents", "Recientes", KeyEvent.KEYCODE_APP_SWITCH, AccessibilityService.GLOBAL_ACTION_RECENTS),
    NOTIFICATIONS("notifications", "Notificaciones", KeyEvent.KEYCODE_NOTIFICATION, AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
        shellCommand = "cmd statusbar expand-notifications"),
    QUICK_SETTINGS("quick_settings", "Ajustes rápidos", KeyEvent.KEYCODE_UNKNOWN, AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
        shellCommand = "cmd statusbar expand-settings"),
    CLOSE_NOTIFICATIONS("close_notifications", "Cerrar notificaciones", KeyEvent.KEYCODE_UNKNOWN,
        AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE, shellCommand = "cmd statusbar collapse"),
    ALL_APPS("all_apps", "Todas las apps", KeyEvent.KEYCODE_ALL_APPS, AccessibilityService.GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS),
    POWER_DIALOG("power_dialog", "Menú de apagado", KeyEvent.KEYCODE_POWER, AccessibilityService.GLOBAL_ACTION_POWER_DIALOG,
        shellCommand = "input keyevent --longpress KEYCODE_POWER"),
    LOCK_SCREEN("lock_screen", "Bloquear pantalla", KeyEvent.KEYCODE_SLEEP, AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN),
    WAKE_UP("wake_up", "Encender pantalla", KeyEvent.KEYCODE_WAKEUP),
    TAKE_SYSTEM_SCREENSHOT("take_system_screenshot", "Captura del sistema", KeyEvent.KEYCODE_SYSRQ,
        AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT),
    ENTER("enter", "Intro", KeyEvent.KEYCODE_ENTER),
    DELETE("delete", "Borrar", KeyEvent.KEYCODE_DEL),
    FORWARD_DELETE("forward_delete", "Suprimir", KeyEvent.KEYCODE_FORWARD_DEL),
    TAB("tab", "Tabulador", KeyEvent.KEYCODE_TAB),
    ESCAPE("escape", "Escape", KeyEvent.KEYCODE_ESCAPE),
    SPACE("space", "Espacio", KeyEvent.KEYCODE_SPACE),
    MENU("menu", "Menú", KeyEvent.KEYCODE_MENU),
    SEARCH("search", "Buscar", KeyEvent.KEYCODE_SEARCH),
    CAMERA("camera", "Cámara", KeyEvent.KEYCODE_CAMERA),
    DPAD_UP("dpad_up", "Cruceta arriba", KeyEvent.KEYCODE_DPAD_UP, AccessibilityService.GLOBAL_ACTION_DPAD_UP, Build.VERSION_CODES.TIRAMISU),
    DPAD_DOWN("dpad_down", "Cruceta abajo", KeyEvent.KEYCODE_DPAD_DOWN, AccessibilityService.GLOBAL_ACTION_DPAD_DOWN, Build.VERSION_CODES.TIRAMISU),
    DPAD_LEFT("dpad_left", "Cruceta izquierda", KeyEvent.KEYCODE_DPAD_LEFT, AccessibilityService.GLOBAL_ACTION_DPAD_LEFT, Build.VERSION_CODES.TIRAMISU),
    DPAD_RIGHT("dpad_right", "Cruceta derecha", KeyEvent.KEYCODE_DPAD_RIGHT, AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT, Build.VERSION_CODES.TIRAMISU),
    DPAD_CENTER("dpad_center", "Cruceta centro", KeyEvent.KEYCODE_DPAD_CENTER, AccessibilityService.GLOBAL_ACTION_DPAD_CENTER, Build.VERSION_CODES.TIRAMISU),
    VOLUME_UP("volume_up", "Subir volumen", KeyEvent.KEYCODE_VOLUME_UP),
    VOLUME_DOWN("volume_down", "Bajar volumen", KeyEvent.KEYCODE_VOLUME_DOWN),
    VOLUME_MUTE("volume_mute", "Silenciar", KeyEvent.KEYCODE_VOLUME_MUTE),
    MEDIA_PLAY_PAUSE("media_play_pause", "Reproducir/pausar", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
    MEDIA_NEXT("media_next", "Siguiente pista", KeyEvent.KEYCODE_MEDIA_NEXT),
    MEDIA_PREVIOUS("media_previous", "Pista anterior", KeyEvent.KEYCODE_MEDIA_PREVIOUS),
    MEDIA_STOP("media_stop", "Detener reproducción", KeyEvent.KEYCODE_MEDIA_STOP);

    val shellCommand: String = shellCommand ?: "input keyevent $keyCode"

    /** Global action usable on this device, if any. */
    val availableGlobalAction: Int? get() = globalAction?.takeIf { Build.VERSION.SDK_INT >= globalActionSdk }

    /** Volume and media keys are handled in-process through AudioManager on every control path. */
    val isLocal: Boolean get() = this in localKeys

    /** Performs a [isLocal] key; returns a short confirmation. */
    fun performLocal(context: Context): String {
        val audio = context.getSystemService(AudioManager::class.java)
        when (this) {
            VOLUME_UP, VOLUME_DOWN, VOLUME_MUTE -> {
                val direction = when (this) {
                    VOLUME_UP -> AudioManager.ADJUST_RAISE
                    VOLUME_DOWN -> AudioManager.ADJUST_LOWER
                    else -> AudioManager.ADJUST_TOGGLE_MUTE
                }
                audio.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
            }
            else -> {
                val now = SystemClock.uptimeMillis()
                audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            }
        }
        return "Pressed $id."
    }

    companion object {
        private val localKeys by lazy {
            setOf(VOLUME_UP, VOLUME_DOWN, VOLUME_MUTE, MEDIA_PLAY_PAUSE, MEDIA_NEXT, MEDIA_PREVIOUS, MEDIA_STOP)
        }

        fun byId(id: String): DeviceKey? = entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }
    }
}

/** Picks the controller for the user's [ControlMode]. */
object ScreenControl {
    fun resolve(context: Context, mode: ControlMode): ScreenController {
        val service = AgentAccessibilityService.instance
        val accessibility = service?.let { AccessibilityController(context, it) }
        return when (mode) {
            ControlMode.AUTO -> accessibility ?: shellController(context)
            ControlMode.ACCESSIBILITY -> accessibility
            ControlMode.SHIZUKU -> shellController(context)
        } ?: throw ToolException(unavailableMessage(context, mode))
    }

    private fun shellController(context: Context): ShellController? =
        PrivilegedShell.available(context)?.let { ShellController(context, it) }

    fun unavailableMessage(context: Context, mode: ControlMode): String {
        val accessibility = if (DeviceCapabilities.isAccessibilityEnabled(context)) {
            "Agentr's accessibility service is enabled but not connected (the user should turn it off and on again in Settings › Accessibility › Agentr)"
        } else {
            "Agentr's accessibility service is off (Settings › Accessibility › Agentr, or Agentr › Ajustes › Permisos)"
        }
        val shizuku = when (DeviceCapabilities.shizukuState(context)) {
            ShizukuState.NOT_INSTALLED -> "Shizuku is not installed and no root access is available"
            ShizukuState.NOT_RUNNING -> "Shizuku is installed but not running (start it in the Shizuku app)"
            ShizukuState.NO_PERMISSION -> "Shizuku is running but Agentr has no permission (grant it in Agentr › Ajustes › Permisos)"
            ShizukuState.GRANTED -> "Shizuku is granted"
        }
        val needed = when (mode) {
            ControlMode.AUTO -> "Screen control needs the accessibility service or Shizuku/root. $accessibility; $shizuku."
            ControlMode.ACCESSIBILITY -> "Control mode is set to accessibility only. $accessibility. (Or the user can switch Ajustes › Control to Automático.)"
            ControlMode.SHIZUKU -> "Control mode is set to Shizuku/ADB only. $shizuku. (Or the user can switch Ajustes › Control to Automático.)"
        }
        return "$needed Ask the user to enable it. Meanwhile, direct tools that do not need screen control still work " +
            "(launch_app, start_intent, open_url, open_settings, send_sms, make_call, set_alarm…)."
    }
}

/** Real display size in the current orientation. */
object ScreenMetrics {
    fun bounds(context: Context): Rect {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return context.createDisplayContext(display).getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
    }
}

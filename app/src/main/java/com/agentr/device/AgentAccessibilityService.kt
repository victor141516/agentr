package com.agentr.device

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.agentr.device.screen.ForegroundApp
import com.agentr.device.overlay.AgentOverlay
import com.agentr.tools.ToolException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reads and drives other apps for the screen tools, tracks the foreground app and UI activity,
 * and hosts the floating agent bubble ([AgentOverlay]).
 */
class AgentAccessibilityService : AccessibilityService() {

    /** The system rejected a screenshot because the previous one was too recent. */
    class ScreenshotThrottledException : Exception("Screenshot requested too soon after the previous one")

    private val foreground = MutableStateFlow(ForegroundApp(null, null))
    private val activityCache = HashMap<ComponentName, Boolean>()

    /** Uptime of the last window/content change, for [awaitIdle]. */
    @Volatile private var lastChangeAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        lastChangeAt = SystemClock.uptimeMillis()
        rootInActiveWindow?.packageName?.let { foreground.value = ForegroundApp(it.toString(), null) }
        instance = this
        // The floating bubble prefers this service as its host (no "display over apps" permission needed).
        AgentOverlay.onHostChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()
        val own = pkg == packageName
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null) onWindowStateChanged(event, pkg, own)
        // The bubble's own redraws must not count as UI activity of the app being driven.
        if (own && AgentOverlay.isShowing) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            -> lastChangeAt = SystemClock.uptimeMillis()
        }
    }

    private fun onWindowStateChanged(event: AccessibilityEvent, pkg: String, own: Boolean) {
        val windowType = windows.firstOrNull { it.id == event.windowId }?.type
        if (windowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD || windowType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return
        // The keyboard's window is often gone from `windows` by the time the event arrives: never take it for the app.
        if (isKeyboard(pkg)) return
        val activity = event.className?.toString()?.takeIf { isActivity(pkg, it) }
        // Agentr only becomes the foreground app through one of its activities, never through the pill's window.
        if (own && activity == null) return
        // Notices and other system windows pass over the app: they must not make it forget its activity.
        if (activity == null && windowType != AccessibilityWindowInfo.TYPE_APPLICATION) return
        val current = foreground.value
        foreground.value = when {
            activity != null -> ForegroundApp(pkg, activity)
            pkg != current.packageName -> ForegroundApp(pkg, null)
            else -> current
        }
    }

    private fun isKeyboard(pkg: String): Boolean = runCatching {
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/') == pkg
    }.getOrDefault(false)

    private fun isActivity(pkg: String, cls: String): Boolean = activityCache.getOrPut(ComponentName(pkg, cls)) {
        runCatching { packageManager.getActivityInfo(ComponentName(pkg, cls), 0) }.isSuccess
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        if (instance === this) {
            instance = null
            AgentOverlay.onHostChanged()
        }
    }

    /**
     * App in the foreground: the package of the window in front ([ForegroundWindow]), with the activity the last window
     * event gave for it. Windows that hide their content have no root: then the last event decides.
     */
    fun foregroundApp(): ForegroundApp {
        val last = foreground.value
        val pkg = runCatching {
            val all = windows
            ForegroundWindow.pick(
                all.map { w ->
                    val type = when (w.type) {
                        AccessibilityWindowInfo.TYPE_APPLICATION -> ForegroundWindow.Type.APPLICATION
                        AccessibilityWindowInfo.TYPE_SYSTEM -> ForegroundWindow.Type.SYSTEM
                        else -> ForegroundWindow.Type.OTHER
                    }
                    ForegroundWindow.Win(type, w.isFocused, w.layer)
                },
            )?.let { all[it].root?.packageName?.toString() }
        }.getOrNull()
        return when {
            pkg != null && pkg != last.packageName -> ForegroundApp(pkg, null)
            last.packageName != null -> last
            else -> ForegroundApp(rootInActiveWindow?.packageName?.toString(), null)
        }
    }

    /**
     * Suspends until no window/content change happened for [quietMs] (after a short initial pause so the action's
     * own events arrive), or [timeoutMs] elapsed. Returns true if the UI became idle.
     */
    suspend fun awaitIdle(quietMs: Long = 400, timeoutMs: Long = 3000): Boolean {
        val start = SystemClock.uptimeMillis()
        delay(minOf(quietMs, INITIAL_PAUSE_MS))
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now - lastChangeAt >= quietMs) return true
            if (now - start >= timeoutMs) return false
            delay(POLL_MS)
        }
    }

    /** Full-resolution software bitmap of the default display (API 30+ accessibility screenshot). */
    suspend fun captureScreen(): Bitmap = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val bitmap = try {
                        Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.let { hardware ->
                            hardware.copy(Bitmap.Config.ARGB_8888, false).also { hardware.recycle() }
                        }
                    } finally {
                        buffer.close()
                    }
                    when {
                        !cont.isActive -> bitmap?.recycle()
                        bitmap != null -> cont.resume(bitmap)
                        else -> cont.resumeWithException(ToolException("Could not read the screenshot buffer."))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (!cont.isActive) return
                    cont.resumeWithException(
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) ScreenshotThrottledException()
                        else ToolException(screenshotError(errorCode))
                    )
                }
            })
        }
    }

    private fun screenshotError(code: Int) = when (code) {
        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW, ERROR_TAKE_SCREENSHOT_INVALID_WINDOW ->
            "The current screen is protected (secure content such as banking apps or passwords) and cannot be captured. Use read_screen."
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
            "The accessibility service lost screenshot access. Ask the user to turn Agentr's accessibility service off and on again."
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "The display cannot be captured."
        else -> "The system failed to take the screenshot (error $code). Retry, or use read_screen."
    }

    companion object {
        private const val INITIAL_PAUSE_MS = 150L
        private const val POLL_MS = 50L
        /** Time for the compositor to drop the hidden bubble before a capture. */
        private const val OVERLAY_HIDE_SETTLE_MS = 90L
        /** Time for input routing to see the bubble's new touchability. */
        private const val PASS_THROUGH_SETTLE_MS = 40L

        /** The connected service, or null when accessibility is off. */
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        /** Runs [block] (a screen capture) with the floating bubble hidden so it never appears in the image. */
        suspend fun <T> withOverlayHidden(block: suspend () -> T): T {
            val hidden = withContext(Dispatchers.Main) { AgentOverlay.beginCapture() }
            try {
                if (hidden) delay(OVERLAY_HIDE_SETTLE_MS)
                return block()
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { AgentOverlay.endCapture() }
            }
        }

        /** Runs [block] (injected taps/swipes) with the bubble untouchable so input reaches the app beneath. */
        suspend fun <T> withOverlayPassThrough(block: suspend () -> T): T {
            val changed = withContext(Dispatchers.Main) { AgentOverlay.beginPassThrough() }
            try {
                if (changed) delay(PASS_THROUGH_SETTLE_MS)
                return block()
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { AgentOverlay.endPassThrough() }
            }
        }
    }
}

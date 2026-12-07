package com.agentr.device.screen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import com.agentr.device.AgentAccessibilityService
import com.agentr.device.PrivilegedShell
import com.agentr.device.ShellResult
import com.agentr.device.ShizukuShell
import com.agentr.tools.ToolException
import com.agentr.tools.ellipsize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Drives the UI with ADB-level shell commands: `uiautomator dump`, `input`, `screencap`. */
class ShellController(
    private val context: Context,
    private val shell: PrivilegedShell,
) : ScreenController {
    override val kind = if (shell === ShizukuShell) ControlKind.SHIZUKU else ControlKind.ROOT

    private suspend fun run(command: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): ShellResult {
        val r = shell.exec(command, timeoutMs)
        if (!r.isSuccess) {
            val detail = r.stderr.ifBlank { r.stdout }.trim().ellipsize(300)
            throw ToolException("${shell.label} command failed (`${command.ellipsize(80)}`): $detail")
        }
        return r
    }

    // ---- Reading ----

    override suspend fun snapshot(): ScreenSnapshot {
        val file = "/data/local/tmp/agentr_ui_${UUID.randomUUID().toString().take(8)}.xml"
        val r = shell.exec(
            "out=\$(uiautomator dump $file 2>&1) || { echo \"\$out\" >&2; rm -f $file; exit 1; }; cat $file; status=\$?; rm -f $file; exit \$status",
            DUMP_TIMEOUT_MS,
        )
        if (!r.isSuccess) {
            throw ToolException(
                "uiautomator could not read the screen (${r.stderr.ifBlank { r.stdout }.trim().ellipsize(200)}). " +
                    "This happens on screens that never stop animating or show secure content: use take_screenshot or ocr_screen instead."
            )
        }
        val roots = try {
            UiAutomatorParser.parse(r.stdout)
        } catch (e: Exception) {
            throw ToolException("Could not parse the uiautomator dump: ${e.message}")
        }
        val app = foregroundApp()
        val own = context.packageName
        val keyboardPackage = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')
        }.getOrNull()
        var keyboard = false
        val windows = roots.mapNotNull { root ->
            val pkg = root.packageName
            when {
                pkg != null && pkg == keyboardPackage -> {
                    keyboard = true
                    null
                }
                pkg == own && app.packageName != own -> null
                else -> WindowTree(null, if (pkg == app.packageName) "app" else "system", pkg, listOf(root))
            }
        }
        val screen = ScreenMetrics.bounds(context)
        return ScreenSnapshot(
            source = kind,
            app = app,
            screenWidth = screen.width(),
            screenHeight = screen.height(),
            windows = windows,
            elements = ElementExtractor.extract(windows, screen),
            keyboardVisible = keyboard,
        )
    }

    override suspend fun foregroundApp(): ForegroundApp {
        AgentAccessibilityService.instance?.let { return it.foregroundApp() }
        val activities = shell.exec("dumpsys activity activities | grep -m 1 -E 'topResumedActivity|mResumedActivity'", DUMPSYS_TIMEOUT_MS)
        parseComponent(activities.stdout)?.let { return it }
        val window = shell.exec("dumpsys window | grep -m 1 mCurrentFocus", DUMPSYS_TIMEOUT_MS)
        return parseComponent(window.stdout) ?: ForegroundApp(null, null)
    }

    private fun parseComponent(text: String): ForegroundApp? {
        val match = componentRegex.find(text) ?: return null
        val (pkg, cls) = match.destructured
        return ForegroundApp(pkg, if (cls.startsWith('.')) pkg + cls else cls)
    }

    override suspend fun screenshot(): Bitmap {
        val png = AgentAccessibilityService.withOverlayHidden {
            try {
                shell.execBytes("screencap -p", SCREENSHOT_TIMEOUT_MS)
            } catch (e: IOException) {
                throw ToolException("Screenshot through ${shell.label} failed: ${e.message}")
            }
        }
        return withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(png, 0, png.size) }
            ?: throw ToolException("screencap returned an image that could not be decoded.")
    }

    // ---- Input ----

    override suspend fun tap(x: Int, y: Int) {
        run("input tap $x $y")
    }

    override suspend fun longPress(x: Int, y: Int) {
        run("input swipe $x $y $x $y $LONG_PRESS_MS")
    }

    /** Two `input` processes started ~100 ms apart: one process per tap is too slow for a double tap. */
    override suspend fun doubleTap(x: Int, y: Int) {
        run("input tap $x $y & sleep 0.1; input tap $x $y; wait")
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) {
        run("input swipe $x1 $y1 $x2 $y2 $durationMs", COMMAND_TIMEOUT_MS + durationMs)
    }

    override suspend fun click(element: ScreenElement): String {
        tap(element.centerX, element.centerY)
        return "tap at its center"
    }

    override suspend fun longClick(element: ScreenElement): String {
        longPress(element.centerX, element.centerY)
        return "long press at its center"
    }

    override suspend fun typeText(text: String, element: ScreenElement?, clear: Boolean, submit: Boolean): String {
        if (element != null) {
            tap(element.centerX, element.centerY)
            delay(FOCUS_SETTLE_MS)
        }
        if (clear) clearField(element)
        val method = when {
            text.isEmpty() -> "cleared the field"
            ShellInput.isTypeable(text) -> {
                run(ShellInput.textCommand(text), COMMAND_TIMEOUT_MS + text.length * 40L)
                "typed with input text"
            }
            else -> {
                withContext(Dispatchers.Main) {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Agentr", text))
                }
                run("input keyevent ${KeyEvent.KEYCODE_PASTE}")
                "pasted from the clipboard because it has non-ASCII characters"
            }
        }
        val submitted = if (submit) {
            run("input keyevent ${KeyEvent.KEYCODE_ENTER}")
            " Pressed Enter."
        } else ""
        return "Typed ${text.length} characters ($method).$submitted"
    }

    private suspend fun clearField(element: ScreenElement?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            run("input keycombination ${KeyEvent.KEYCODE_CTRL_LEFT} ${KeyEvent.KEYCODE_A} && input keyevent ${KeyEvent.KEYCODE_DEL}")
        } else {
            val count = ((element?.label?.length ?: 0) + 8).coerceIn(32, 400)
            run("input keyevent ${KeyEvent.KEYCODE_MOVE_END}" + " ${KeyEvent.KEYCODE_DEL}".repeat(count))
        }
    }

    override suspend fun scroll(direction: ScrollDirection, element: ScreenElement?): String {
        val screen = ScreenMetrics.bounds(context)
        val area = element?.takeIf { it.scrollable }?.bounds ?: screen
        val (from, to) = ScrollGesture.points(direction, area, screen)
        swipe(from.first, from.second, to.first, to.second, ScrollGesture.DURATION_MS)
        return "Scrolled ${direction.name.lowercase()} with a swipe (the list may already be at its end)."
    }

    override suspend fun pressKey(key: DeviceKey): String {
        run(key.shellCommand)
        return "Pressed ${key.id}."
    }

    override suspend fun awaitIdle() {
        AgentAccessibilityService.instance?.awaitIdle(IDLE_QUIET_MS, IDLE_TIMEOUT_MS) ?: delay(SETTLE_MS)
    }

    private companion object {
        const val COMMAND_TIMEOUT_MS = 15_000L
        const val DUMP_TIMEOUT_MS = 25_000L
        const val DUMPSYS_TIMEOUT_MS = 10_000L
        const val SCREENSHOT_TIMEOUT_MS = 20_000L
        const val LONG_PRESS_MS = 800L
        const val FOCUS_SETTLE_MS = 400L
        const val SETTLE_MS = 700L
        const val IDLE_QUIET_MS = 400L
        const val IDLE_TIMEOUT_MS = 3000L
        val componentRegex = Regex("""([A-Za-z][\w.]*)/([\w.$]+)""")
    }
}

/** `input text` helpers shared by both control paths. */
internal object ShellInput {
    /** `input text` only handles printable ASCII on one line. */
    fun isTypeable(text: String): Boolean = text.isNotEmpty() && text.all { it in ' '..'~' }

    fun textCommand(text: String): String = "input text '" + text.replace("'", "'\\''") + "'"
}

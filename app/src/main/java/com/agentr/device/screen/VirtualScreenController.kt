package com.agentr.device.screen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.agentr.device.AgentAccessibilityService
import com.agentr.device.PrivilegedShell
import com.agentr.device.ShellResult
import com.agentr.device.VirtualScreen
import com.agentr.tools.ToolException
import com.agentr.tools.ellipsize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Reads and drives the agent's virtual screen. Reading uses the accessibility service (its windows on every display)
 * so element ids work as on the main screen; input goes through the shell with `input -d <display>` (accessibility
 * gestures only reach the main screen), and text is set through the node when possible. Screenshots use
 * `screencap -d <layer>`. Nothing here wakes or touches the phone's own screen.
 */
class VirtualScreenController(
    private val context: Context,
    private val shell: PrivilegedShell,
    private val screen: VirtualScreen.Info,
) : ScreenController {
    override val kind = ControlKind.SHIZUKU
    private val d = screen.displayId

    private suspend fun run(command: String, timeoutMs: Long = 15_000): ShellResult {
        val r = shell.exec(command, timeoutMs)
        if (!r.isSuccess) {
            val detail = r.stderr.ifBlank { r.stdout }.trim().ellipsize(300)
            throw ToolException("${shell.label} command failed on the virtual screen (`${command.ellipsize(80)}`): $detail")
        }
        return r
    }

    private val bounds: Rect get() = Rect(0, 0, screen.width, screen.height)

    // ---- Reading ----

    override suspend fun snapshot(): ScreenSnapshot = withContext(Dispatchers.IO) {
        val service = AgentAccessibilityService.instance ?: throw ToolException(
            "Reading the virtual screen needs Agentr's accessibility service (Agentr › Ajustes › Permisos). " +
                "Use take_screenshot with screen='virtual' meanwhile.",
        )
        val windows = service.windowsOnAllDisplays.get(d).orEmpty().sortedByDescending { it.layer }
        var keyboard = false
        val trees = mutableListOf<WindowTree>()
        for (w in windows) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> keyboard = true
                AccessibilityWindowInfo.TYPE_APPLICATION, AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    val root = w.root ?: continue
                    val kind = if (w.type == AccessibilityWindowInfo.TYPE_SYSTEM) "system" else "app"
                    trees += WindowTree(w.title?.toString(), kind, root.packageName?.toString(), listOf(root.toRaw(0)))
                }
            }
        }
        val app = foregroundApp()
        ScreenSnapshot(
            source = ControlKind.ACCESSIBILITY,
            app = app,
            screenWidth = screen.width,
            screenHeight = screen.height,
            windows = trees,
            elements = ElementExtractor.extract(trees, bounds),
            keyboardVisible = keyboard,
        )
    }

    private fun AccessibilityNodeInfo.toRaw(depth: Int): RawNode {
        val rect = Rect().also { getBoundsInScreen(it) }
        val kids = if (depth >= 40) emptyList() else (0 until childCount).mapNotNull { getChild(it)?.toRaw(depth + 1) }
        return RawNode(
            className = className?.toString(),
            text = text?.toString()?.takeUnless { isShowingHintText },
            description = contentDescription?.toString(),
            hint = hintText?.toString(),
            viewId = viewIdResourceName,
            packageName = packageName?.toString(),
            bounds = rect,
            visible = isVisibleToUser,
            clickable = isClickable,
            longClickable = isLongClickable,
            checkable = isCheckable,
            checked = @Suppress("DEPRECATION") isChecked,
            selected = isSelected,
            focused = isFocused,
            editable = isEditable,
            scrollable = isScrollable,
            enabled = isEnabled,
            password = isPassword,
            children = kids,
            node = this,
        )
    }

    override suspend fun foregroundApp(): ForegroundApp {
        val out = shell.exec("dumpsys activity activities", 10_000).stdout
        val section = out.substringAfter("Display #$d ", "").substringBefore("Display #")
        val m = Regex("""ActivityRecord\{\S+ \S+ ([A-Za-z][\w.]*)/([\w.$]+)""").find(section) ?: return ForegroundApp(null, null)
        val (pkg, cls) = m.destructured
        return ForegroundApp(pkg, if (cls.startsWith('.')) pkg + cls else cls)
    }

    override suspend fun screenshot(): Bitmap {
        val layer = screen.layerId ?: throw ToolException("The virtual screen cannot be captured (no SurfaceFlinger id).")
        val png = try {
            shell.execBytes("screencap -d $layer -p", 20_000)
        } catch (e: IOException) {
            throw ToolException("Screenshot of the virtual screen failed: ${e.message}")
        }
        return withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(png, 0, png.size) }
            ?: throw ToolException("screencap returned an image that could not be decoded.")
    }

    // ---- Input ----

    override suspend fun tap(x: Int, y: Int) { run("input -d $d tap $x $y") }

    override suspend fun longPress(x: Int, y: Int) { run("input -d $d swipe $x $y $x $y 800") }

    override suspend fun doubleTap(x: Int, y: Int) { run("input -d $d tap $x $y & sleep 0.1; input -d $d tap $x $y; wait") }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) {
        run("input -d $d swipe $x1 $y1 $x2 $y2 $durationMs", 15_000 + durationMs)
    }

    override suspend fun click(element: ScreenElement): String {
        val node = element.node
        if (node != null && element.clickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "click action"
        tap(element.centerX, element.centerY)
        return "tap at its center"
    }

    override suspend fun longClick(element: ScreenElement): String {
        val node = element.node
        if (node != null && element.longClickable && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return "long-click action"
        longPress(element.centerX, element.centerY)
        return "long press at its center"
    }

    override suspend fun typeText(text: String, element: ScreenElement?, clear: Boolean, submit: Boolean): String {
        // Setting the text on the node does not depend on input focus (the virtual screen never takes it).
        val node = element?.node?.takeIf { element.editable }
        if (node != null) {
            val current = if (clear) "" else node.text?.toString()?.takeUnless { node.isShowingHintText }.orEmpty()
            val hint = node.hintText?.toString()
            fun write(value: String) = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            })
            if (write(current + text)) {
                if (node.hadPlaceholderAsText(current, hint)) write(text)
                val submitted = if (submit) {
                    run("input -d $d keyevent ${KeyEvent.KEYCODE_ENTER}")
                    " Pressed Enter."
                } else ""
                return "Typed ${text.length} characters (set the field text).$submitted"
            }
        }
        if (element != null) {
            tap(element.centerX, element.centerY)
            delay(400)
        }
        if (clear) run("input -d $d keycombination ${KeyEvent.KEYCODE_CTRL_LEFT} ${KeyEvent.KEYCODE_A} && input -d $d keyevent ${KeyEvent.KEYCODE_DEL}")
        val method = when {
            text.isEmpty() -> "cleared the field"
            ShellInput.isTypeable(text) -> {
                run(ShellInput.textCommand(text).replaceFirst("input text", "input -d $d text"), 15_000 + text.length * 40L)
                "typed with input text"
            }
            else -> {
                withContext(Dispatchers.Main) {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Agentr", text))
                }
                run("input -d $d keyevent ${KeyEvent.KEYCODE_PASTE}")
                "pasted from the clipboard because it has non-ASCII characters"
            }
        }
        val submitted = if (submit) {
            run("input -d $d keyevent ${KeyEvent.KEYCODE_ENTER}")
            " Pressed Enter."
        } else ""
        return "Typed ${text.length} characters ($method).$submitted"
    }

    override suspend fun scroll(direction: ScrollDirection, element: ScreenElement?): String {
        val area = element?.takeIf { it.scrollable }?.bounds ?: bounds
        val (from, to) = ScrollGesture.points(direction, area, bounds)
        swipe(from.first, from.second, to.first, to.second, ScrollGesture.DURATION_MS)
        return "Scrolled ${direction.name.lowercase()} with a swipe on the virtual screen (the list may already be at its end)."
    }

    override suspend fun pressKey(key: DeviceKey): String {
        val cmd = key.shellCommand
        if (!cmd.startsWith("input ")) {
            throw ToolException("'${key.id}' acts on the whole phone, not on the virtual screen. Use it with screen='main'.")
        }
        run(cmd.replaceFirst("input ", "input -d $d "))
        return "Pressed ${key.id} on the virtual screen."
    }

    override suspend fun awaitIdle() { delay(700) }
}

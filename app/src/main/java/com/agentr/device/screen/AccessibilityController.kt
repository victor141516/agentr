package com.agentr.device.screen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import com.agentr.device.AgentAccessibilityService
import com.agentr.device.PrivilegedShell
import com.agentr.tools.ToolException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import com.agentr.device.overlay.AgentOverlay

/** Drives the UI through [AgentAccessibilityService]: node actions first, gestures as fallback. */
class AccessibilityController(
    private val context: Context,
    private val service: AgentAccessibilityService,
) : ScreenController {
    override val kind = ControlKind.ACCESSIBILITY

    private val shell: PrivilegedShell? by lazy { PrivilegedShell.available(context) }

    // ---- Reading ----

    override suspend fun snapshot(): ScreenSnapshot = withContext(Dispatchers.IO) {
        val screen = ScreenMetrics.bounds(context)
        var keyboard = false
        val trees = mutableListOf<WindowTree>()
        val budget = NodeBudget()
        for (window in service.windows.sortedByDescending { it.layer }) {
            when (window.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> keyboard = true
                AccessibilityWindowInfo.TYPE_APPLICATION, AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    // Agentr's own floating bubble (app overlay) is not part of the screen being driven.
                    if (window.title?.toString()?.startsWith(AgentOverlay.WINDOW_TITLE_PREFIX) == true) continue
                    val root = window.root ?: continue
                    val kind = if (window.type == AccessibilityWindowInfo.TYPE_SYSTEM) "system" else if (window.isActive) "app, active" else "app"
                    trees += WindowTree(window.title?.toString(), kind, root.packageName?.toString(), listOf(root.toRaw(budget, 0)))
                }
            }
        }
        if (trees.isEmpty()) {
            service.rootInActiveWindow?.let { root ->
                trees += WindowTree(null, "app, active", root.packageName?.toString(), listOf(root.toRaw(budget, 0)))
            }
        }
        ScreenSnapshot(
            source = kind,
            app = service.foregroundApp(),
            screenWidth = screen.width(),
            screenHeight = screen.height(),
            windows = trees,
            elements = ElementExtractor.extract(trees, screen),
            keyboardVisible = keyboard,
        )
    }

    private class NodeBudget(var remaining: Int = 4000)

    private fun AccessibilityNodeInfo.toRaw(budget: NodeBudget, depth: Int): RawNode {
        budget.remaining--
        val rect = Rect().also { getBoundsInScreen(it) }
        val visible = isVisibleToUser
        val kids = if (!visible || depth >= MAX_DEPTH || budget.remaining <= 0) emptyList() else
            (0 until childCount).mapNotNull { i -> if (budget.remaining > 0) getChild(i)?.toRaw(budget, depth + 1) else null }
        return RawNode(
            className = className?.toString(),
            text = text?.toString()?.takeUnless { isShowingHintText },
            description = contentDescription?.toString(),
            hint = hintText?.toString(),
            viewId = viewIdResourceName,
            packageName = packageName?.toString(),
            bounds = rect,
            visible = visible,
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

    override suspend fun foregroundApp(): ForegroundApp = service.foregroundApp()

    override suspend fun screenshot(): Bitmap = AgentAccessibilityService.withOverlayHidden { captureWithRetry() }

    /** The system rate-limits accessibility screenshots; retry a couple of times after a short pause. */
    private suspend fun captureWithRetry(): Bitmap {
        repeat(SCREENSHOT_ATTEMPTS - 1) {
            try {
                return service.captureScreen()
            } catch (_: AgentAccessibilityService.ScreenshotThrottledException) {
                delay(SCREENSHOT_RETRY_MS)
            }
        }
        return try {
            service.captureScreen()
        } catch (_: AgentAccessibilityService.ScreenshotThrottledException) {
            throw ToolException("The system refused the screenshot (too many in a short time). Wait a second and retry.")
        }
    }

    // ---- Gestures ----

    private suspend fun dispatch(vararg strokes: GestureDescription.StrokeDescription) {
        val gesture = GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
        val completed = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                if (!service.dispatchGesture(gesture, callback, null) && cont.isActive) cont.resume(false)
            }
        }
        if (!completed) throw ToolException("The system cancelled the gesture (another touch or gesture interrupted it). Retry.")
    }

    private fun clampedPath(vararg points: Pair<Int, Int>): Path {
        val screen = ScreenMetrics.bounds(context)
        return Path().apply {
            points.forEachIndexed { i, (x, y) ->
                val px = x.coerceIn(0, screen.width() - 1).toFloat()
                val py = y.coerceIn(0, screen.height() - 1).toFloat()
                if (i == 0) moveTo(px, py) else lineTo(px, py)
            }
        }
    }

    /**
     * Android 14+ "accessibility data sensitive" windows (Google's account picker, some payment and password
     * screens) hide their tree from this service and drop the gestures it injects. When the active window shows no
     * tree, coordinate input goes through the privileged shell (`input`), which those windows accept.
     */
    private suspend fun shellInput(command: String, force: Boolean = false): Boolean {
        val sh = shell ?: return false
        // Same test as reading the screen: no visible element at all (the picker's window still reports children).
        val hidden = force || runCatching { snapshot().elements.isEmpty() }.getOrDefault(false)
        if (!hidden) return false
        val r = sh.exec(command, 5_000)
        return r.isSuccess
    }

    override suspend fun tap(x: Int, y: Int) {
        if (shellInput("input tap $x $y")) return
        dispatch(GestureDescription.StrokeDescription(clampedPath(x to y), 0, TAP_MS))
    }

    override suspend fun longPress(x: Int, y: Int) {
        if (shellInput("input swipe $x $y $x $y $LONG_PRESS_MS")) return
        dispatch(GestureDescription.StrokeDescription(clampedPath(x to y), 0, LONG_PRESS_MS))
    }

    override suspend fun doubleTap(x: Int, y: Int) {
        val path = clampedPath(x to y)
        dispatch(
            GestureDescription.StrokeDescription(path, 0, TAP_MS),
            GestureDescription.StrokeDescription(path, TAP_MS + DOUBLE_TAP_GAP_MS, TAP_MS),
        )
    }

    /** Taps through the shell when there is one (for targets that are not elements: OCR lines, picked areas). */
    suspend fun tapByShell(x: Int, y: Int): Boolean = shellInput("input tap $x $y", force = true)

    suspend fun swipeByShell(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        shellInput("input swipe $x1 $y1 $x2 $y2 $durationMs", force = true)

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) {
        if (shellInput("input swipe $x1 $y1 $x2 $y2 $durationMs")) return
        dispatch(GestureDescription.StrokeDescription(clampedPath(x1 to y1, x2 to y2), 0, durationMs))
    }

    // ---- Node actions ----

    /** The element's live node, refreshed; null when it left the tree. */
    private fun live(element: ScreenElement): AccessibilityNodeInfo? = element.node?.takeIf { it.refresh() }

    private fun ancestorWith(node: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val screen = ScreenMetrics.bounds(context)
        val maxArea = screen.width().toLong() * screen.height() * MAX_ANCESTOR_AREA
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops <= MAX_ANCESTOR_HOPS) {
            val candidate: AccessibilityNodeInfo = current
            if (predicate(candidate)) {
                val r = Rect().also(candidate::getBoundsInScreen)
                return candidate.takeIf { hops == 0 || r.width().toLong() * r.height() <= maxArea }
            }
            current = candidate.parent
            hops++
        }
        return null
    }

    override suspend fun click(element: ScreenElement): String = withContext(Dispatchers.IO) {
        val node = live(element)
        val target = node?.let { n -> ancestorWith(n) { it.isClickable && it.isEnabled } }
        when {
            target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK) ->
                if (target == node) "click action" else "click action on its clickable container"
            else -> {
                tap(element.centerX, element.centerY)
                if (node == null) "tap gesture at its last known position (the element is no longer in the tree)" else "tap gesture"
            }
        }
    }

    override suspend fun longClick(element: ScreenElement): String = withContext(Dispatchers.IO) {
        val node = live(element)
        val target = node?.let { n -> ancestorWith(n) { it.isLongClickable && it.isEnabled } }
        when {
            target != null && target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) -> "long-click action"
            else -> {
                longPress(element.centerX, element.centerY)
                "long-press gesture"
            }
        }
    }

    private fun findFocusedInput(): AccessibilityNodeInfo? =
        service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    private fun firstEditable(root: AccessibilityNodeInfo, limit: Int = 600): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < limit) {
            val n = queue.removeFirst()
            if (n.isEditable && n.isVisibleToUser) found += n
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return found
    }

    private suspend fun resolveInput(element: ScreenElement?): AccessibilityNodeInfo {
        if (element != null) {
            val node = live(element) ?: throw ToolException("Element [${element.id}] is no longer on screen. Call read_screen again.")
            if (node.isEditable) return node
            firstEditable(node).firstOrNull()?.let { return it }
            click(element)
            delay(FOCUS_SETTLE_MS)
            return findFocusedInput()
                ?: throw ToolException("Element [${element.id}] is not a text field and tapping it did not focus one. Pass the element_id of an editable element.")
        }
        findFocusedInput()?.let { return it }
        val candidates = service.rootInActiveWindow?.let { firstEditable(it) }.orEmpty()
        if (candidates.size == 1) {
            val only = candidates.single()
            only.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            only.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return only
        }
        throw ToolException(
            if (candidates.isEmpty()) "No text field is focused or visible. Open or tap the input first."
            else "No text field is focused and there are ${candidates.size} on screen. Pass element_id of the one to type into."
        )
    }

    override suspend fun typeText(text: String, element: ScreenElement?, clear: Boolean, submit: Boolean): String = withContext(Dispatchers.IO) {
        val target = resolveInput(element)
        setText(target, text, clear)?.let { method ->
            val submitted = if (submit) " " + submit(target) else ""
            return@withContext "Typed ${text.length} characters ($method).$submitted"
        }
        // It rejects text: often a search bar that only opens the real field when tapped (Gmail's results).
        val field = openRealField(target)
        val method = setText(field, text, clear) ?: insertFallback(field, text, clear)
        val submitted = if (submit) " " + submit(field) else ""
        "Typed ${text.length} characters ($method).$submitted"
    }

    /** Sets the text on the node itself; null when the field rejects it. */
    private fun setText(node: AccessibilityNodeInfo, text: String, clear: Boolean): String? {
        val current = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val hint = node.hintText?.toString()
        val start = node.textSelectionStart
        val end = node.textSelectionEnd
        var (newText, cursor) = when {
            clear || node.isPassword -> text to text.length
            start in 0..current.length && end in start..current.length ->
                current.replaceRange(start, end, text) to start + text.length
            else -> current + text to current.length + text.length
        }
        fun write(value: String) = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })
        if (!write(newText)) return null
        if (newText != text && node.hadPlaceholderAsText(current, hint)) {
            newText = text
            cursor = text.length
            if (!write(newText)) throw ToolException("The field was left with its placeholder \"$current\" in the text. Type again with clear=true.")
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        })
        return if (clear || node.isPassword) "set the field text" else "inserted the text"
    }

    /**
     * Taps [node] and returns the text field that takes the focus. Key events go to whatever has the focus, and with no
     * field focused an app may run them as shortcuts (Gmail: compose, archive, mute), so without one nothing is typed.
     */
    private suspend fun openRealField(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        repeat(FIELD_FOCUS_TRIES) {
            delay(FOCUS_SETTLE_MS)
            findFocusedInput()?.takeIf { it.refresh() && it.isFocused }?.let { return it }
        }
        throw ToolException("This field rejects text and tapping it did not focus a text field, so nothing was typed. Read the screen again and pass the field that is open now.")
    }

    /** Used when the focused field rejects ACTION_SET_TEXT: shell `input text`, else clipboard paste. */
    private suspend fun insertFallback(node: AccessibilityNodeInfo, text: String, clear: Boolean): String {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (clear) {
            val length = node.text?.length ?: 0
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, length)
            })
        }
        val shell = shell
        if (shell != null && ShellInput.isTypeable(text)) {
            if (clear) shell.exec("input keyevent ${KeyEvent.KEYCODE_DEL}")
            val r = shell.exec(ShellInput.textCommand(text))
            if (r.isSuccess) return "typed with ${shell.label} input"
        }
        withContext(Dispatchers.Main) {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Agentr", text))
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return "pasted from the clipboard"
        throw ToolException("This field rejects programmatic text input. The text is on the clipboard: long-press the field and choose Paste.")
    }

    private suspend fun submit(node: AccessibilityNodeInfo): String {
        node.refresh()
        if (node.actionList.any { it.id == AccessibilityAction.ACTION_IME_ENTER.id } &&
            node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
        ) return "Submitted with the keyboard action."
        val shell = shell
        if (shell != null && shell.exec("input keyevent ${KeyEvent.KEYCODE_ENTER}").isSuccess) return "Pressed Enter."
        return "The field has no keyboard submit action: tap the send/search button instead."
    }

    override suspend fun scroll(direction: ScrollDirection, element: ScreenElement?): String = withContext(Dispatchers.IO) {
        val target = if (element != null) {
            live(element)?.let { n -> ancestorWith(n) { it.isScrollable } }
        } else {
            largestScrollable()
        }
        if (target != null) {
            val directional = when (direction) {
                ScrollDirection.UP -> AccessibilityAction.ACTION_SCROLL_UP
                ScrollDirection.DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN
                ScrollDirection.LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT
                ScrollDirection.RIGHT -> AccessibilityAction.ACTION_SCROLL_RIGHT
            }
            val actions = target.actionList.map { it.id }.toSet()
            val name = target.className?.toString()?.substringAfterLast('.') ?: "container"
            if (directional.id in actions && target.performAction(directional.id)) return@withContext "Scrolled $name ${direction.name.lowercase()}."
            val hasDirectional = listOf(
                AccessibilityAction.ACTION_SCROLL_UP, AccessibilityAction.ACTION_SCROLL_DOWN,
                AccessibilityAction.ACTION_SCROLL_LEFT, AccessibilityAction.ACTION_SCROLL_RIGHT,
            ).any { it.id in actions }
            if (!hasDirectional) {
                val generic = if (direction == ScrollDirection.DOWN || direction == ScrollDirection.RIGHT) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (generic in actions && target.performAction(generic)) return@withContext "Scrolled $name ${direction.name.lowercase()}."
            }
        }
        val area = target?.let { Rect().also(it::getBoundsInScreen) } ?: element?.bounds ?: ScreenMetrics.bounds(context)
        val (from, to) = ScrollGesture.points(direction, area, ScreenMetrics.bounds(context))
        swipe(from.first, from.second, to.first, to.second, ScrollGesture.DURATION_MS)
        "Scrolled ${direction.name.lowercase()} with a swipe gesture (the list may already be at its end)."
    }

    private fun largestScrollable(): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 1500) {
            val n = queue.removeFirst()
            if (!n.isVisibleToUser) continue
            if (n.isScrollable) {
                val r = Rect().also(n::getBoundsInScreen)
                val area = r.width().toLong() * r.height()
                if (area > bestArea) {
                    best = n
                    bestArea = area
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return best
    }

    override suspend fun pressKey(key: DeviceKey): String = withContext(Dispatchers.IO) {
        key.availableGlobalAction?.let { action ->
            if (service.performGlobalAction(action)) return@withContext "Pressed ${key.id}."
            throw ToolException("The system rejected the ${key.id} action.")
        }
        when (key) {
            DeviceKey.ENTER -> findFocusedInput()?.let { node ->
                if (node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) return@withContext "Pressed enter (keyboard action)."
            }
            DeviceKey.DELETE -> findFocusedInput()?.let { node -> deleteBeforeCursor(node)?.let { return@withContext it } }
            else -> Unit
        }
        val shell = shell
            ?: throw ToolException("The ${key.id} key needs Shizuku or root while controlling the screen through accessibility. Use a UI element instead, or ask the user to enable Shizuku.")
        val r = shell.exec(key.shellCommand)
        if (!r.isSuccess) throw ToolException("Pressing ${key.id} failed: ${r.stderr.ifBlank { r.stdout }.trim().take(200)}")
        "Pressed ${key.id}."
    }

    private fun deleteBeforeCursor(node: AccessibilityNodeInfo): String? {
        val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        if (text.isEmpty()) return "The field is already empty."
        val hint = node.hintText?.toString()
        val end = node.textSelectionEnd.takeIf { it in 0..text.length } ?: text.length
        val start = node.textSelectionStart.takeIf { it in 0..end } ?: end
        val (newText, cursor) = when {
            start < end -> text.removeRange(start, end) to start
            end == 0 -> return "The cursor is at the start of the field."
            else -> {
                val from = text.offsetByCodePoints(end, -1)
                text.removeRange(from, end) to from
            }
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        })
        if (!ok) return null
        if (node.hadPlaceholderAsText(text, hint)) {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            })
            return "The field is already empty."
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        })
        return "Deleted one character."
    }

    override suspend fun awaitIdle() {
        service.awaitIdle(IDLE_QUIET_MS, IDLE_TIMEOUT_MS)
    }

    private companion object {
        const val MAX_DEPTH = 60
        const val TAP_MS = 60L
        const val LONG_PRESS_MS = 800L
        const val DOUBLE_TAP_GAP_MS = 90L
        const val SCREENSHOT_RETRY_MS = 400L
        const val SCREENSHOT_ATTEMPTS = 3
        const val FOCUS_SETTLE_MS = 350L
        const val FIELD_FOCUS_TRIES = 6
        const val MAX_ANCESTOR_HOPS = 6
        const val MAX_ANCESTOR_AREA = 0.6
        const val IDLE_QUIET_MS = 400L
        const val IDLE_TIMEOUT_MS = 3000L
    }
}

/** Swipe geometry for scrolling inside [area], kept away from the screen edges (system gesture zones). */
internal object ScrollGesture {
    const val DURATION_MS = 350L

    fun points(direction: ScrollDirection, area: Rect, screen: Rect): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val marginX = screen.width() / 12
        val marginY = screen.height() / 12
        val safe = Rect(
            maxOf(area.left, screen.left + marginX), maxOf(area.top, screen.top + marginY),
            minOf(area.right, screen.right - marginX), minOf(area.bottom, screen.bottom - marginY),
        ).takeIf { it.width() > 10 && it.height() > 10 } ?: Rect(area)
        val cx = safe.centerX()
        val cy = safe.centerY()
        val low = { lo: Int, size: Int -> lo + size * 3 / 4 }
        val high = { lo: Int, size: Int -> lo + size / 4 }
        return when (direction) {
            ScrollDirection.DOWN -> (cx to low(safe.top, safe.height())) to (cx to high(safe.top, safe.height()))
            ScrollDirection.UP -> (cx to high(safe.top, safe.height())) to (cx to low(safe.top, safe.height()))
            ScrollDirection.RIGHT -> (low(safe.left, safe.width()) to cy) to (high(safe.left, safe.width()) to cy)
            ScrollDirection.LEFT -> (high(safe.left, safe.width()) to cy) to (low(safe.left, safe.width()) to cy)
        }
    }
}

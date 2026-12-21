package com.agentr.device.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.agentr.tools.ToolException
import com.agentr.tools.ellipsize
import com.agentr.tools.normalizeName

/** Mechanism that reads and drives the screen. */
enum class ControlKind(val label: String) {
    ACCESSIBILITY("accessibility service"),
    SHIZUKU("Shizuku (ADB shell)"),
    ROOT("root shell"),
}

data class ForegroundApp(val packageName: String?, val activity: String?) {
    fun describe(): String = when {
        packageName == null -> "unknown"
        activity == null -> packageName
        activity.startsWith("$packageName.") -> "$packageName (activity ${activity.removePrefix(packageName)})"
        else -> "$packageName (activity $activity)"
    }
}

/** Source-independent view of one node, built from an AccessibilityNodeInfo or a uiautomator dump. */
class RawNode(
    val className: String?,
    val text: String?,
    val description: String?,
    val hint: String?,
    val viewId: String?,
    val packageName: String?,
    val bounds: Rect,
    val visible: Boolean,
    val clickable: Boolean,
    val longClickable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val focused: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    val children: List<RawNode>,
    /** Live node (accessibility path only). */
    val node: AccessibilityNodeInfo? = null,
) {
    val interactive: Boolean get() = clickable || longClickable || editable || checkable || scrollable
}

/** One window's tree; [kind] is "app", "system", "dialog"… for the window header. */
class WindowTree(val title: String?, val kind: String, val packageName: String?, val roots: List<RawNode>) {
    fun header(): String = buildString {
        append("window")
        title?.takeIf { it.isNotBlank() }?.let { append(" \"").append(it.ellipsize(40)).append('"') }
        append(" [").append(kind).append(']')
        packageName?.let { append(' ').append(it) }
    }
}

/** An element addressable by [id] within the snapshot that produced it. */
class ScreenElement(
    val id: Int,
    val className: String,
    /** Own text, or the text of non-interactive children for unlabeled buttons. */
    val label: String?,
    val description: String?,
    val hint: String?,
    val viewId: String?,
    val packageName: String?,
    /** Visible part of the element, in screen pixels. */
    val bounds: Rect,
    val clickable: Boolean,
    val longClickable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val focused: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    val window: Int,
    val node: AccessibilityNodeInfo?,
    /** Inside a WebView: its texts are written by the web page, not by the app (safe mode treats it as untrusted). */
    val inWeb: Boolean = false,
) {
    val interactive: Boolean get() = clickable || longClickable || editable || checkable || scrollable
    val centerX: Int get() = bounds.centerX()
    val centerY: Int get() = bounds.centerY()

    /** Best human-readable name, for confirmations. */
    val shortLabel: String
        get() = (label ?: description ?: hint ?: viewId ?: className).ellipsize(40)

    fun line(): String = buildString {
        append('[').append(id).append("] ").append(className)
        label?.let { append(" \"").append(it).append('"') }
        if (description != null && description != label) append(" desc=\"").append(description).append('"')
        if (hint != null && hint != label) append(" hint=\"").append(hint).append('"')
        viewId?.let { append(" #").append(it) }
        append(" (").append(centerX).append(',').append(centerY).append(' ')
            .append(bounds.width()).append('x').append(bounds.height()).append(')')
        if (clickable) append(" clickable")
        if (longClickable) append(" long-clickable")
        if (editable) append(" editable")
        if (scrollable) append(" scrollable")
        if (checkable) append(if (checked) " checked" else " unchecked")
        if (selected) append(" selected")
        if (focused) append(" focused")
        if (password) append(" password")
        if (!enabled) append(" disabled")
    }

    /** 3 = exact match, 2 = prefix, 1 = substring, 0 = no match, against text, description, hint and view id. */
    fun matchScore(normalizedQuery: String): Int = listOfNotNull(label, description, hint, viewId?.replace('_', ' '))
        .maxOfOrNull { candidate ->
            val c = normalizeName(candidate)
            when {
                c == normalizedQuery -> 3
                c.startsWith(normalizedQuery) -> 2
                c.contains(normalizedQuery) -> 1
                else -> 0
            }
        } ?: 0
}

class ScreenSnapshot(
    val source: ControlKind,
    val app: ForegroundApp,
    val screenWidth: Int,
    val screenHeight: Int,
    val windows: List<WindowTree>,
    val elements: List<ScreenElement>,
    val keyboardVisible: Boolean,
) {
    fun byId(id: Int): ScreenElement? = elements.getOrNull(id - 1)?.takeIf { it.id == id } ?: elements.firstOrNull { it.id == id }

    fun header(): String = buildString {
        append("App: ").append(app.describe()).append(" (read via ").append(source.label).append(")\n")
        append("Screen: ").append(screenWidth).append('x').append(screenHeight)
            .append(" px. Coordinates are screen pixels; (x,y WxH) = element center and size.\n")
        if (keyboardVisible) append("Keyboard: open\n")
    }

    fun render(maxElements: Int): String = buildString {
        append(header())
        if (elements.isEmpty()) {
            append("No elements in the accessibility tree (canvas, game, video, secure or loading screen). Use take_screenshot or ocr_screen.\n")
            return@buildString
        }
        append("Elements (").append(elements.size).append(", topmost window first; use [id] as element_id):\n")
        appendLines(elements.take(maxElements))
        if (elements.size > maxElements) {
            append("… ").append(elements.size - maxElements).append(" more elements not shown (raise max_elements or use find_elements).\n")
        }
    }

    private fun StringBuilder.appendLines(list: List<ScreenElement>) {
        var lastWindow = -1
        for (e in list) {
            if (windows.size > 1 && e.window != lastWindow) {
                append("— ").append(windows[e.window].header()).append('\n')
                lastWindow = e.window
            }
            append(e.line()).append('\n')
        }
    }

    fun renderMatches(matches: List<ScreenElement>): String = buildString {
        append(header())
        appendLines(matches)
    }
}

/** Turns window trees into the compact element list. */
internal object ElementExtractor {
    private const val MAX_TEXT = 100
    private const val MAX_ELEMENTS = 1500
    private const val MAX_ABSORBED_PIECES = 4
    private const val MAX_ABSORBED_LENGTH = 150
    /** Containers covering more than this share of the screen keep their texts as separate lines. */
    private const val MAX_ABSORBING_AREA = 0.4

    fun extract(windows: List<WindowTree>, screen: Rect): List<ScreenElement> {
        val out = ArrayList<ScreenElement>()
        val screenArea = screen.width().toLong() * screen.height()
        windows.forEachIndexed { index, window ->
            window.roots.forEach { visit(it, index, screen, screenArea, absorbed = false, out, inWeb = false) }
        }
        return out
    }

    private fun visit(node: RawNode, window: Int, screen: Rect, screenArea: Long, absorbed: Boolean, out: MutableList<ScreenElement>, inWeb: Boolean) {
        if (out.size >= MAX_ELEMENTS || !node.visible) return
        val web = inWeb || node.className?.contains("WebView") == true
        val clipped = Rect(node.bounds)
        if (!clipped.intersect(screen) || clipped.isEmpty) return
        val text = clean(node.text)
        val description = clean(node.description)
        var childrenAbsorbed = absorbed
        if (node.interactive) {
            var label = text
            childrenAbsorbed = false
            if (label == null && description == null && (node.clickable || node.longClickable || node.checkable) &&
                clipped.width().toLong() * clipped.height() <= screenArea * MAX_ABSORBING_AREA
            ) {
                label = collectLabel(node)
                childrenAbsorbed = label != null
            }
            out += element(out.size + 1, node, label, description, clipped, window, web)
        } else if (!absorbed && (text != null || description != null)) {
            out += element(out.size + 1, node, text, description, clipped, window, web)
        }
        node.children.forEach { visit(it, window, screen, screenArea, childrenAbsorbed, out, web) }
    }

    /** Texts of non-interactive descendants, or null when there are none or too many to make a label. */
    private fun collectLabel(node: RawNode): String? {
        val pieces = mutableListOf<String>()
        fun walk(n: RawNode): Boolean {
            for (child in n.children) {
                if (!child.visible || child.interactive) continue
                (clean(child.text) ?: clean(child.description))?.let { if (it !in pieces) pieces += it }
                if (pieces.size > MAX_ABSORBED_PIECES || !walk(child)) return false
            }
            return true
        }
        if (!walk(node) || pieces.isEmpty()) return null
        val label = pieces.joinToString(" · ")
        return label.takeIf { it.length <= MAX_ABSORBED_LENGTH }
    }

    private fun element(id: Int, n: RawNode, label: String?, description: String?, bounds: Rect, window: Int, inWeb: Boolean) = ScreenElement(
        id = id,
        className = n.className?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: "View",
        label = label,
        description = description,
        hint = clean(n.hint)?.takeIf { n.editable || label == null },
        viewId = n.viewId?.substringAfter(":id/")?.takeIf { it.isNotBlank() },
        packageName = n.packageName,
        bounds = bounds,
        clickable = n.clickable,
        longClickable = n.longClickable,
        checkable = n.checkable,
        checked = n.checked,
        selected = n.selected,
        focused = n.focused,
        editable = n.editable,
        scrollable = n.scrollable,
        enabled = n.enabled,
        password = n.password,
        window = window,
        node = n.node,
        inWeb = inWeb,
    )

    private val whitespace = Regex("\\s+")

    private fun clean(s: String?): String? =
        s?.replace(whitespace, " ")?.trim()?.takeIf { it.isNotEmpty() }?.ellipsize(MAX_TEXT)?.replace("\"", "\\\"")
}

/** Latest data shown to the model, so later calls can address `element_id` and screenshot coordinates. */
object ScreenSession {
    @Volatile var snapshot: ScreenSnapshot? = null
        private set
    @Volatile var screenshot: ScreenshotInfo? = null
        private set
    /** Whether [snapshot] was read from the agent's virtual screen (element ids only work on the screen they came from). */
    @Volatile var virtual: Boolean = false
        private set

    fun remember(snapshot: ScreenSnapshot, virtual: Boolean = false) {
        this.snapshot = snapshot
        this.virtual = virtual
    }

    fun remember(info: ScreenshotInfo) {
        screenshot = info
    }

    /** The virtual screen changed size: element ids and screenshot coordinates taken on it no longer apply. */
    fun forgetVirtual() {
        if (virtual) snapshot = null
        if (virtual) screenshot = null
    }

    fun element(id: Int): ScreenElement {
        val snap = snapshot ?: throw ToolException("No screen has been read yet. Call read_screen (or find_elements) first to get element ids.")
        return snap.byId(id)
            ?: throw ToolException("element_id $id does not exist in the latest screen read (ids 1..${snap.elements.size}). Call read_screen again.")
    }
}

/** Geometry of the last screenshot sent to the model: image pixels = screen pixels × [scale]. */
data class ScreenshotInfo(val imageWidth: Int, val imageHeight: Int, val screenWidth: Int, val screenHeight: Int) {
    val scale: Double get() = imageWidth.toDouble() / screenWidth

    fun toScreen(imageX: Double, imageY: Double): android.graphics.Point = android.graphics.Point(
        (imageX * screenWidth / imageWidth).toInt(),
        (imageY * screenHeight / imageHeight).toInt(),
    )
}

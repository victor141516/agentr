package com.agentr.device.screen

import android.graphics.Rect
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/** Parses `uiautomator dump` XML into [RawNode] trees, one per top-level `<node>` (window root). */
internal object UiAutomatorParser {
    private val boundsRegex = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")

    private class Builder(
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
        val scrollable: Boolean,
        val enabled: Boolean,
        val password: Boolean,
    ) {
        val children = mutableListOf<RawNode>()

        fun build(): RawNode {
            val editable = className != null && (className.endsWith("EditText") || className.endsWith("AutoCompleteTextView"))
            return RawNode(
                className = className,
                text = text?.takeUnless { editable && it == hint },
                description = description,
                hint = hint,
                viewId = viewId,
                packageName = packageName,
                bounds = bounds,
                visible = visible,
                clickable = clickable,
                longClickable = longClickable,
                checkable = checkable,
                checked = checked,
                selected = selected,
                focused = focused,
                editable = editable,
                scrollable = scrollable,
                enabled = enabled,
                password = password,
                children = children,
            )
        }
    }

    fun parse(xml: String): List<RawNode> {
        val start = xml.indexOf("<?xml").takeIf { it >= 0 } ?: xml.indexOf("<hierarchy")
        require(start >= 0) { "uiautomator produced no hierarchy" }
        val parser = Xml.newPullParser().apply { setInput(StringReader(xml.substring(start))) }
        val roots = mutableListOf<RawNode>()
        val stack = ArrayDeque<Builder>()
        while (true) {
            when (parser.next()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.START_TAG -> if (parser.name == "node") stack.addLast(parser.toBuilder())
                XmlPullParser.END_TAG -> if (parser.name == "node") {
                    val node = stack.removeLast().build()
                    stack.lastOrNull()?.children?.add(node) ?: roots.add(node)
                }
            }
        }
        return roots
    }

    private fun XmlPullParser.toBuilder(): Builder {
        fun attr(name: String): String? = getAttributeValue(null, name)?.takeIf { it.isNotEmpty() }
        fun flag(name: String, default: Boolean = false): Boolean = attr(name)?.toBooleanStrictOrNull() ?: default
        val bounds = attr("bounds")?.let { boundsRegex.find(it) }?.destructured?.let { (l, t, r, b) ->
            Rect(l.toInt(), t.toInt(), r.toInt(), b.toInt())
        } ?: Rect()
        return Builder(
            className = attr("class"),
            text = attr("text"),
            description = attr("content-desc"),
            hint = attr("hint"),
            viewId = attr("resource-id"),
            packageName = attr("package"),
            bounds = bounds,
            visible = flag("visible-to-user", default = true),
            clickable = flag("clickable"),
            longClickable = flag("long-clickable"),
            checkable = flag("checkable"),
            checked = flag("checked"),
            selected = flag("selected"),
            focused = flag("focused"),
            scrollable = flag("scrollable"),
            enabled = flag("enabled", default = true),
            password = flag("password"),
        )
    }
}

package com.agentr.tools.screen

import android.graphics.Point
import com.agentr.device.AgentAccessibilityService
import com.agentr.device.Ocr
import com.agentr.device.OcrLine
import com.agentr.device.screen.DeviceKey
import com.agentr.device.screen.ScreenControl
import com.agentr.device.screen.ScreenController
import com.agentr.device.screen.ScreenElement
import com.agentr.device.screen.ScreenImages
import com.agentr.device.screen.ScreenMetrics
import com.agentr.device.screen.ScreenSession
import com.agentr.device.screen.ScreenSnapshot
import com.agentr.device.screen.ScrollDirection
import com.agentr.tools.AgentTool
import com.agentr.tools.SchemaBuilder
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolException
import com.agentr.tools.ToolOutput
import com.agentr.tools.bool
import com.agentr.tools.double
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.int
import com.agentr.tools.long
import com.agentr.tools.normalizeName
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import java.util.Locale
import kotlin.math.roundToInt

fun screenTools(): List<AgentTool> = listOf(
    readScreen, findElements, takeScreenshot, ocrScreen,
    tap, longPress, doubleTap, typeText, swipe, scroll, pressKey,
    waitTool, getCurrentApp,
)

// ---- Shared helpers ----------------------------------------------------------------------------

private const val COORDINATES_NOTE =
    "Coordinates are screen pixels (as in read_screen/ocr_screen). To use a point measured on the last screenshot, " +
        "pass image_x/image_y instead; it is converted with the screenshot's scale."

/** "main" (the phone's screen, default) or "virtual" (the agent's simulated screen, see create_virtual_screen). */
internal fun isVirtual(args: JsonObject): Boolean = args.str("screen")?.trim()?.lowercase() == "virtual"

/** Controller for the screen named in the call's `screen` argument. */
internal fun ToolContext.controller(args: JsonObject): ScreenController {
    if (!isVirtual(args)) return ScreenControl.resolve(context, settings.controlMode)
    val info = com.agentr.device.VirtualScreen.require(conversationId)
    com.agentr.device.VirtualScreen.requireAwake(context)
    val shell = com.agentr.device.PrivilegedShell.available(context)
        ?: fail("The virtual screen needs Shizuku (or root), which is not available now.")
    return com.agentr.device.screen.VirtualScreenController(context, shell, info)
}

/** Waits for the UI to settle after an action and reports the foreground app. */
internal suspend fun ScreenController.finish(message: String): ToolOutput {
    awaitIdle()
    return ok("$message\nForeground app: ${foregroundApp().describe()}")
}

/** Injected input must reach the app, not Agentr's status pill. */
internal suspend fun <T> act(block: suspend () -> T): T = AgentAccessibilityService.withOverlayPassThrough(block)

/** On the virtual screen there is no overlay to step around. */
internal suspend fun <T> act(args: JsonObject, block: suspend () -> T): T = if (isVirtual(args)) block() else act(block)

private fun ToolContext.point(args: JsonObject, x: String, y: String, imageX: String, imageY: String): Point? {
    val virtual = if (isVirtual(args)) com.agentr.device.VirtualScreen.require(conversationId) else null
    val sx = args.double(x)
    val sy = args.double(y)
    val ix = args.double(imageX)
    val iy = args.double(imageY)
    val point = when {
        sx != null && sy != null -> Point(sx.roundToInt(), sy.roundToInt())
        ix != null && iy != null -> {
            val shot = ScreenSession.screenshot
                ?: fail("$imageX/$imageY refer to a screenshot, but none was taken yet. Call take_screenshot or pass screen $x/$y.")
            shot.toScreen(ix, iy)
        }
        sx != null || sy != null || ix != null || iy != null -> fail("Pass both $x and $y (screen pixels) or both $imageX and $imageY (screenshot pixels).")
        else -> return null
    }
    val screen = virtual?.let { android.graphics.Rect(0, 0, it.width, it.height) } ?: ScreenMetrics.bounds(context)
    if (point.x !in 0 until screen.width() || point.y !in 0 until screen.height()) {
        fail("Point (${point.x}, ${point.y}) is outside the ${screen.width()}x${screen.height()} screen. $COORDINATES_NOTE")
    }
    return point
}

/** An element id from the latest read, checking it was a read of the same screen. */
private fun elementOn(args: JsonObject, id: Int): ScreenElement {
    val virtual = isVirtual(args)
    if (ScreenSession.virtual != virtual) {
        fail("element_id $id comes from a read of the ${if (ScreenSession.virtual) "virtual" else "main"} screen; read the ${if (virtual) "virtual" else "main"} screen first (or pass the same screen).")
    }
    return ScreenSession.element(id)
}

private sealed interface Target {
    class Element(val element: ScreenElement) : Target
    class At(val point: Point, val label: String) : Target
}

private suspend fun ToolContext.target(args: JsonObject, controller: ScreenController): Target {
    args.int("element_id")?.let { return Target.Element(elementOn(args, it)) }
    args.str("text")?.takeIf { it.isNotBlank() }?.let { return findByText(it, controller) }
    point(args, "x", "y", "image_x", "image_y")?.let { return Target.At(it, "(${it.x}, ${it.y})") }
    fail("Pass element_id, text, x+y (screen pixels) or image_x+image_y (screenshot pixels).")
}

private fun textScore(candidate: String, normalizedQuery: String): Int {
    val c = normalizeName(candidate)
    return when {
        c == normalizedQuery -> 3
        c.startsWith(normalizedQuery) -> 2
        c.contains(normalizedQuery) -> 1
        else -> 0
    }
}

/** Element whose text/description matches [query] in a fresh tree read; falls back to OCR for canvas-like screens. */
private suspend fun findByText(query: String, controller: ScreenController): Target {
    val q = normalizeName(query)
    val snapshot = try {
        controller.snapshot()
    } catch (_: ToolException) {
        null
    }
    snapshot?.elements
        ?.map { it to it.matchScore(q) }
        ?.filter { it.second > 0 }
        ?.maxWithOrNull(compareBy<Pair<ScreenElement, Int>>({ it.second }, { it.first.interactive }, { it.first.enabled }))
        ?.let { return Target.Element(it.first) }
    val lines = ocr(controller)
    val line = lines.map { it to textScore(it.text, q) }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
        ?: fail("No element or visible text matches «$query». Call read_screen (or take_screenshot) to see what is on screen.")
    return Target.At(Point(line.bounds.centerX(), line.bounds.centerY()), "«${line.text.ellipsize(40)}» (found by OCR)")
}

private suspend fun ocr(controller: ScreenController): List<OcrLine> {
    val bitmap = controller.screenshot()
    return try {
        Ocr.recognize(bitmap)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fail("Text recognition failed: ${e.message}")
    } finally {
        bitmap.recycle()
    }
}

/** Spanish description of the target arguments for summaries. */
private fun targetLabel(args: JsonObject): String {
    args.int("element_id")?.let { id ->
        return ScreenSession.snapshot?.byId(id)?.let { "«${it.shortLabel}»" } ?: "el elemento $id"
    }
    args.str("text")?.takeIf { it.isNotBlank() }?.let { return "«${it.ellipsize(40)}»" }
    val x = args.double("x")
    val y = args.double("y")
    if (x != null && y != null) return "(${x.roundToInt()}, ${y.roundToInt()})"
    val ix = args.double("image_x")
    val iy = args.double("image_y")
    if (ix != null && iy != null) return "(${ix.roundToInt()}, ${iy.roundToInt()}) de la captura"
    return "la pantalla"
}

internal fun SchemaBuilder.screenParam() {
    string("screen", "Which screen: 'main' (the phone's, default) or 'virtual' (the agent's simulated screen from create_virtual_screen).", enum = listOf("main", "virtual"))
}

private fun SchemaBuilder.targetParams(verb: String) {
    screenParam()
    integer("element_id", "Element id from the latest read_screen/find_elements/annotated screenshot. Preferred.")
    string("text", "Visible text or content description of the element to $verb (case/accent-insensitive; exact matches win). Uses OCR if the tree has no match.")
    number("x", "Screen X in pixels.")
    number("y", "Screen Y in pixels.")
    number("image_x", "X on the last screenshot image (converted to screen pixels).")
    number("image_y", "Y on the last screenshot image (converted to screen pixels).")
}

private fun format(value: Double) = String.format(Locale.US, "%.3f", value)

private fun secondsLabel(seconds: Double) = String.format(Locale.US, "%.1f", seconds).removeSuffix(".0")

// ---- Reading -----------------------------------------------------------------------------------

private val readScreen = tool(
    name = "read_screen",
    title = "Leer la pantalla",
    category = ToolCategory.SCREEN,
    description = """
        Reads what is on screen as a compact list of UI elements from the accessibility tree, plus the foreground app/activity and screen size.
        Line format: `[id] Class "text" desc="content description" hint="…" #view_id (x,y WxH) flags` where (x,y) is the element CENTER and WxH its size, in screen pixels; flags: clickable, long-clickable, editable, scrollable, checked/unchecked, selected, focused, password, disabled. Unlabeled buttons show the text of their children.
        Strategy for operating the phone: 1) prefer direct tools and intents (launch_app, start_intent, open_url, open_settings, send_sms, make_call, set_alarm…) over driving the UI; 2) to drive the UI, call read_screen and act with element_id on tap/long_press/type_text/scroll (cheapest and most precise); 3) only when the list is empty or misses what you need (games, canvas, maps, video, some web views) use take_screenshot (vision) or ocr_screen.
        Ids belong to this read: after the screen changes, read again before using ids.
    """.trimIndent(),
    parameters = schema {
        screenParam()
        integer("max_elements", "Maximum element lines to return (default 150, max 500).")
    },
) { args ->
    val snapshot = controller(args).snapshot()
    ScreenSession.remember(snapshot, isVirtual(args))
    ok(snapshot.render((args.int("max_elements") ?: 150).coerceIn(10, 500)))
}

private val findElements = tool(
    name = "find_elements",
    title = "Buscar en pantalla",
    category = ToolCategory.SCREEN,
    description = "Reads the screen and returns only the elements whose text, content description, hint or view id contains the query " +
        "(case- and accent-insensitive), in read_screen's line format. Cheaper than read_screen on long screens. The ids are valid for tap/type_text/scroll.",
    parameters = schema {
        screenParam()
        string("query", "Text to look for.", required = true)
        boolean("interactive_only", "Only return elements that can be tapped, typed into, toggled or scrolled.")
    },
    summary = { "Buscar «${it.str("query").orEmpty().ellipsize(40)}» en pantalla" },
) { args ->
    val query = args.reqStr("query")
    val q = normalizeName(query)
    val snapshot = controller(args).snapshot()
    ScreenSession.remember(snapshot, isVirtual(args))
    val interactiveOnly = args.bool("interactive_only") ?: false
    val matches = snapshot.elements
        .filter { (!interactiveOnly || it.interactive) && it.matchScore(q) > 0 }
        .sortedByDescending { it.matchScore(q) }
        .take(60)
    if (matches.isEmpty()) {
        ok(snapshot.header() + "No element matches «$query» among ${snapshot.elements.size} elements. Try another wording, read_screen, scroll, or ocr_screen.")
    } else {
        ok(snapshot.renderMatches(matches))
    }
}

private val takeScreenshot = tool(
    name = "take_screenshot",
    title = "Captura de pantalla",
    category = ToolCategory.SCREEN,
    description = "Captures the screen and attaches it as an image (downscaled to at most 1600 px). By default interactive elements are boxed " +
        "and numbered: the numbers are element_id values (they replace earlier read_screen ids). Use it when read_screen is empty or " +
        "insufficient (games, canvas, images, visual layout). The reply states the image size, the real screen size and the scale; " +
        "tap/swipe take screen pixels, or image_x/image_y measured on this image.",
    parameters = schema {
        screenParam()
        boolean("annotate", "Draw numbered boxes on interactive elements (default from the user's settings).")
    },
    summary = { "Captura de pantalla" },
) { args ->
    if (!settings.visionEnabled) {
        fail("Screenshots for the model are turned off in the user's settings (vision). Use read_screen for the element tree or ocr_screen for the visible text.")
    }
    val controller = controller(args)
    val annotate = args.bool("annotate") ?: settings.annotateScreenshots
    var marksNote: String? = null
    val snapshot: ScreenSnapshot? = if (annotate) {
        try {
            controller.snapshot().also { ScreenSession.remember(it, isVirtual(args)) }
        } catch (e: ToolException) {
            marksNote = "Element boxes unavailable: ${e.message}"
            null
        }
    } else null
    val bitmap = controller.screenshot()
    val saved = try {
        ScreenImages.save(context, bitmap, snapshot?.elements?.filter { it.interactive }.orEmpty())
    } finally {
        bitmap.recycle()
    }
    val info = saved.info
    ScreenSession.remember(info)
    val app = snapshot?.app ?: controller.foregroundApp()
    val text = buildString {
        append("Screenshot of ").append(app.describe()).append(".\n")
        append("Image ").append(info.imageWidth).append('x').append(info.imageHeight).append(" px; real screen ")
            .append(info.screenWidth).append('x').append(info.screenHeight).append(" px; scale ").append(format(info.scale))
            .append(" (image = screen × scale). ").append(COORDINATES_NOTE).append('\n')
        val marked = snapshot?.elements?.count { it.interactive } ?: 0
        when {
            snapshot != null && marked > 0 ->
                append("Numbered boxes mark ").append(marked).append(" interactive elements; use the numbers as element_id.")
            snapshot != null -> append("The accessibility tree has no interactive elements here; use image_x/image_y or ocr_screen.")
            marksNote != null -> append(marksNote)
        }
    }
    ToolOutput(text.trimEnd(), images = listOf(saved.file))
}

private val ocrScreen = tool(
    name = "ocr_screen",
    title = "Leer texto (OCR)",
    category = ToolCategory.SCREEN,
    description = "Recognises the text visible on screen with on-device OCR (Latin script) and returns each line with its center and size in " +
        "screen pixels, ready for tap x/y. Use it when read_screen misses text (games, canvas, images, some web views) or vision is off.",
    parameters = schema { screenParam() },
    summary = { "Leer el texto de la pantalla" },
) { args ->
    val lines = ocr(controller(args))
    if (lines.isEmpty()) {
        ok("No text recognised on screen.")
    } else {
        ok(buildString {
            append("Text on screen (").append(lines.size).append(" lines; (x,y WxH) = center and size in screen pixels):\n")
            lines.take(250).forEach { line ->
                val b = line.bounds
                append('"').append(line.text.ellipsize(120)).append("\" (")
                    .append(b.centerX()).append(',').append(b.centerY()).append(' ')
                    .append(b.width()).append('x').append(b.height()).append(")\n")
            }
            if (lines.size > 250) append("… ").append(lines.size - 250).append(" more lines")
        }.trimEnd())
    }
}

// ---- Actions -----------------------------------------------------------------------------------

private val tap = tool(
    name = "tap",
    title = "Tocar",
    category = ToolCategory.SCREEN,
    description = "Taps an element (by element_id, or by visible text) or a point. With element_id the element is activated through accessibility " +
        "when possible (works even if partly covered); otherwise a tap gesture is sent at its center. $COORDINATES_NOTE " +
        "Waits for the UI to settle and returns the foreground app; call read_screen to see the result.",
    parameters = schema { targetParams("tap") },
    summary = { "Tocar ${targetLabel(it)}" },
) { args ->
    val controller = controller(args)
    val target = target(args, controller)
    val message = act(args) {
        when (target) {
            is Target.Element -> "Tapped [${target.element.id}] «${target.element.shortLabel}» (${controller.click(target.element)})."
            is Target.At -> {
                controller.tap(target.point.x, target.point.y)
                "Tapped ${target.label}."
            }
        }
    }
    controller.finish(message)
}

private val longPress = tool(
    name = "long_press",
    title = "Mantener pulsado",
    category = ToolCategory.SCREEN,
    description = "Long-presses an element or point (context menus, selection mode, drag handles). Same targeting as tap. $COORDINATES_NOTE",
    parameters = schema { targetParams("long-press") },
    summary = { "Mantener pulsado ${targetLabel(it)}" },
) { args ->
    val controller = controller(args)
    val target = target(args, controller)
    val message = act(args) {
        when (target) {
            is Target.Element -> "Long-pressed [${target.element.id}] «${target.element.shortLabel}» (${controller.longClick(target.element)})."
            is Target.At -> {
                controller.longPress(target.point.x, target.point.y)
                "Long-pressed ${target.label}."
            }
        }
    }
    controller.finish(message)
}

private val doubleTap = tool(
    name = "double_tap",
    title = "Doble toque",
    category = ToolCategory.SCREEN,
    description = "Double-taps an element or point (zoom in maps/photos, like a post). Same targeting as tap. $COORDINATES_NOTE",
    parameters = schema { targetParams("double-tap") },
    summary = { "Doble toque en ${targetLabel(it)}" },
) { args ->
    val controller = controller(args)
    val (point, label) = when (val target = target(args, controller)) {
        is Target.Element -> Point(target.element.centerX, target.element.centerY) to "[${target.element.id}] «${target.element.shortLabel}»"
        is Target.At -> target.point to target.label
    }
    act(args) { controller.doubleTap(point.x, point.y) }
    controller.finish("Double-tapped $label.")
}

private val typeText = tool(
    name = "type_text",
    title = "Escribir texto",
    category = ToolCategory.SCREEN,
    description = "Types text into a text field: the element given by element_id, else the focused field (or the only one on screen). " +
        "Inserts at the cursor unless clear=true replaces the content. submit=true presses the keyboard's enter/search/send action afterwards. " +
        "Full Unicode is supported. To send a chat message, prefer tapping the app's send button after typing if submit does not send.",
    parameters = schema {
        screenParam()
        string("text", "Text to type. May be empty with clear=true to just empty the field.")
        integer("element_id", "Text field to type into (from read_screen). Optional when a field is already focused.")
        boolean("clear", "Replace the field's current content instead of inserting (default false).")
        boolean("submit", "Press the keyboard action (enter/search/send) after typing (default false).")
    },
    summary = { args ->
        val text = args.str("text").orEmpty()
        if (text.isEmpty() && args.bool("clear") == true) "Vaciar el campo de texto" else "Escribir «${text.ellipsize(40)}»"
    },
) { args ->
    val text = args.str("text").orEmpty()
    val clear = args.bool("clear") ?: false
    if (text.isEmpty() && !clear) fail("Pass the text to type (or clear=true to empty the field).")
    val element = args.int("element_id")?.let { elementOn(args, it) }
    val controller = controller(args)
    val message = act(args) { controller.typeText(text, element, clear, args.bool("submit") ?: false) }
    controller.finish(message)
}

private val swipe = tool(
    name = "swipe",
    title = "Deslizar",
    category = ToolCategory.SCREEN,
    description = "Swipes from (x1,y1) to (x2,y2) in screen pixels, or from (image_x1,image_y1) to (image_x2,image_y2) on the last screenshot. " +
        "Use for carousels, sliders, drag gestures and pull-to-refresh; for lists prefer scroll. Short durations fling, long ones drag.",
    parameters = schema {
        screenParam()
        number("x1", "Start X (screen pixels).")
        number("y1", "Start Y (screen pixels).")
        number("x2", "End X (screen pixels).")
        number("y2", "End Y (screen pixels).")
        number("image_x1", "Start X on the last screenshot.")
        number("image_y1", "Start Y on the last screenshot.")
        number("image_x2", "End X on the last screenshot.")
        number("image_y2", "End Y on the last screenshot.")
        integer("duration_ms", "Gesture duration (default 300, 50-10000).")
    },
    summary = { args ->
        val x1 = args.double("x1") ?: args.double("image_x1")
        val y1 = args.double("y1") ?: args.double("image_y1")
        val x2 = args.double("x2") ?: args.double("image_x2")
        val y2 = args.double("y2") ?: args.double("image_y2")
        if (x1 != null && y1 != null && x2 != null && y2 != null) {
            "Deslizar de (${x1.roundToInt()}, ${y1.roundToInt()}) a (${x2.roundToInt()}, ${y2.roundToInt()})"
        } else "Deslizar"
    },
) { args ->
    val from = point(args, "x1", "y1", "image_x1", "image_y1") ?: fail("Pass x1/y1 (or image_x1/image_y1).")
    val to = point(args, "x2", "y2", "image_x2", "image_y2") ?: fail("Pass x2/y2 (or image_x2/image_y2).")
    val duration = (args.long("duration_ms") ?: 300L).coerceIn(50L, 10_000L)
    val controller = controller(args)
    act(args) { controller.swipe(from.x, from.y, to.x, to.y, duration) }
    controller.finish("Swiped from (${from.x}, ${from.y}) to (${to.x}, ${to.y}) in $duration ms.")
}

private val scroll = tool(
    name = "scroll",
    title = "Desplazar",
    category = ToolCategory.SCREEN,
    description = "Scrolls a list or page. direction is where the content moves into view: 'down' shows what is further down (like swiping up), " +
        "'right' shows what is further right. Pass element_id of a scrollable element (or any element inside it) to scroll that one; " +
        "otherwise the largest scrollable area is used. Then read_screen to see the new items.",
    parameters = schema {
        screenParam()
        string("direction", "Which content to reveal.", required = true, enum = ScrollDirection.entries.map { it.name.lowercase() })
        integer("element_id", "Scrollable element (or a child of it) from read_screen.")
    },
    summary = { args ->
        when (args.str("direction")?.lowercase()) {
            "up" -> "Desplazar hacia arriba"
            "left" -> "Desplazar hacia la izquierda"
            "right" -> "Desplazar hacia la derecha"
            else -> "Desplazar hacia abajo"
        }
    },
) { args ->
    val raw = args.reqStr("direction")
    val direction = ScrollDirection.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: fail("direction must be up, down, left or right.")
    val element = args.int("element_id")?.let { elementOn(args, it) }
    val controller = controller(args)
    val message = act(args) { controller.scroll(direction, element) }
    controller.finish(message)
}

private val pressKey = tool(
    name = "press_key",
    title = "Pulsar tecla",
    category = ToolCategory.SCREEN,
    description = "Presses a system key or performs a system action: navigation (back, home, recents, all_apps), notification shade " +
        "(notifications, quick_settings, close_notifications), power_dialog, lock_screen, wake_up, take_system_screenshot (saved to the gallery; " +
        "use take_screenshot to see the screen yourself), text keys (enter, delete = backspace, forward_delete, tab, escape, space), dpad keys, " +
        "volume and media keys. Volume/media keys work without screen control.",
    parameters = schema {
        screenParam()
        string("key", "Key or action to press.", required = true, enum = DeviceKey.entries.map { it.id })
    },
    summary = { args -> args.str("key")?.let(DeviceKey::byId)?.let { "Pulsar ${it.spanish}" } ?: "Pulsar tecla" },
) { args ->
    val raw = args.reqStr("key")
    val key = DeviceKey.byId(raw) ?: fail("Unknown key '$raw'. Valid keys: ${DeviceKey.entries.joinToString { it.id }}.")
    if (key.isLocal) {
        ok(key.performLocal(context))
    } else {
        val controller = controller(args)
        val message = act(args) { controller.pressKey(key) }
        controller.finish(message)
    }
}

private val waitTool = tool(
    name = "wait",
    title = "Esperar",
    category = ToolCategory.SCREEN,
    description = "Waits for the UI: either a fixed number of seconds (loading, animations), or until some text appears on screen (until_text, " +
        "polled every ~0.8 s, up to `seconds`, default 10). Returns whether the text appeared and the element that matched.",
    parameters = schema {
        screenParam()
        number("seconds", "Seconds to wait, or the maximum wait with until_text (max 30).")
        string("until_text", "Stop as soon as an element (or OCR text, on screens without a tree) containing this text is visible.")
    },
    summary = { args ->
        args.str("until_text")?.takeIf { it.isNotBlank() }?.let { "Esperar a que aparezca «${it.ellipsize(40)}»" }
            ?: "Esperar ${secondsLabel((args.double("seconds") ?: 2.0).coerceIn(0.1, 30.0))} s"
    },
) { args ->
    val untilText = args.str("until_text")?.takeIf { it.isNotBlank() }
    val seconds = (args.double("seconds") ?: if (untilText != null) 10.0 else 2.0).coerceIn(0.1, 30.0)
    if (untilText == null) {
        delay((seconds * 1000).toLong())
        val app = try {
            controller(args).foregroundApp().describe()
        } catch (_: ToolException) {
            null
        }
        ok("Waited ${secondsLabel(seconds)} s." + (app?.let { "\nForeground app: $it" } ?: ""))
    } else {
        waitForText(controller(args), untilText, seconds, isVirtual(args))
    }
}

private const val POLL_MS = 800L

/** Polls the tree (OCR when the tree is empty or unreadable) until [text] shows up or [seconds] pass. */
private suspend fun waitForText(controller: ScreenController, text: String, seconds: Double, virtual: Boolean): ToolOutput {
    val q = normalizeName(text)
    val timeoutMs = (seconds * 1000).toLong()
    val start = System.currentTimeMillis()
    while (true) {
        val snapshot = try {
            controller.snapshot()
        } catch (_: ToolException) {
            null
        }
        val element = snapshot?.elements?.filter { it.matchScore(q) > 0 }?.maxByOrNull { it.matchScore(q) }
        val found = element?.line() ?: if (snapshot == null || snapshot.elements.isEmpty()) {
            val lines = try {
                ocr(controller)
            } catch (_: ToolException) {
                emptyList()
            }
            lines.firstOrNull { textScore(it.text, q) > 0 }
                ?.let { "\"${it.text}\" at (${it.bounds.centerX()},${it.bounds.centerY()}) (OCR)" }
        } else null
        val elapsed = System.currentTimeMillis() - start
        if (found != null) {
            if (snapshot != null && element != null) ScreenSession.remember(snapshot, virtual)
            val app = snapshot?.app ?: controller.foregroundApp()
            return ok("«$text» appeared after ${secondsLabel(elapsed / 1000.0)} s: $found\nForeground app: ${app.describe()}")
        }
        if (elapsed >= timeoutMs) break
        delay(POLL_MS.coerceAtMost(timeoutMs - elapsed))
    }
    return ok(
        "«$text» did not appear within ${secondsLabel(seconds)} s. Foreground app: ${controller.foregroundApp().describe()}. " +
            "Call read_screen to see the current screen."
    )
}

private val getCurrentApp = tool(
    name = "get_current_app",
    title = "App en primer plano",
    category = ToolCategory.SCREEN,
    description = "Returns the app (package, name) and activity currently in the foreground.",
    parameters = schema { screenParam() },
    summary = { "Ver la app en primer plano" },
) { args ->
    val app = controller(args).foregroundApp()
    val pkg = app.packageName ?: return@tool ok("The foreground app could not be determined.")
    val name = runCatching {
        context.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() }
    }.getOrNull()
    ok(buildString {
        append("Foreground app: ").append(pkg)
        name?.let { append(" (").append(it).append(')') }
        app.activity?.let { append("\nActivity: ").append(it) }
    })
}

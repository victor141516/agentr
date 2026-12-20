package com.agentr.tools.screen

import android.content.Context
import android.content.Intent
import com.agentr.device.PrivilegedShell
import com.agentr.device.VirtualScreen
import com.agentr.device.VirtualScreenSpec
import com.agentr.tools.int
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.fail
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import kotlinx.coroutines.delay

fun virtualScreenTools(): List<AgentTool> = listOf(createVirtualScreen, removeVirtualScreen, moveApp)

private val createVirtualScreen = tool(
    name = "create_virtual_screen",
    title = "Crear pantalla virtual",
    category = ToolCategory.SCREEN,
    description = "Create this conversation's virtual (simulated) screen: an invisible screen where you open and drive apps while the " +
        "user keeps using the phone normally (it never takes their keyboard or Back key focus). It only works while the phone's screen " +
        "is on: for long work there, call keep_screen_on first. Use it ONLY when the user asks for it (\"hazlo en la pantalla " +
        "virtual/simulada\", \"en segundo plano\", \"sin que lo vea\"). Then pass screen='virtual' to launch_app, open_url, start_intent " +
        "and to every screen tool. Size: preset 'phone' (default: the phone's native resolution and density) or 'compact' (half the " +
        "pixels each way and half the density, same layout; faster screenshots and OCR); width/height/density override the preset; " +
        "orientation portrait (default) or landscape, regardless of how the phone is held. Calling it again when the screen exists " +
        "resizes that same screen (same display, apps stay open) instead of making another. Remove it with remove_virtual_screen when " +
        "done (it is removed by itself after 10 minutes unused). Needs Shizuku and Android 14+.",
    parameters = schema {
        string("preset", "Base size: phone (native, default) or compact (half resolution and density)", enum = listOf("phone", "compact"))
        string("orientation", "portrait (default) or landscape", enum = listOf("portrait", "landscape"))
        integer("width", "Custom width in px (with height; overrides the preset)")
        integer("height", "Custom height in px (with width; overrides the preset)")
        integer("density", "Custom density in dpi (default: the preset's)")
    },
    summary = { a ->
        listOfNotNull(a.str("preset"), a.str("orientation"), a.int("width")?.let { "${it}x${a.int("height")}" })
            .joinToString(" ").let { if (it.isEmpty()) "Crear la pantalla virtual" else "Pantalla virtual: $it" }
    },
) { args ->
    VirtualScreen.requireAwake(context)
    val preset = when (args.str("preset")?.trim()?.lowercase()) {
        null, "" -> null
        "phone" -> VirtualScreenSpec.Preset.PHONE
        "compact" -> VirtualScreenSpec.Preset.COMPACT
        else -> fail("preset must be 'phone' or 'compact'.")
    }
    val orientation = when (args.str("orientation")?.trim()?.lowercase()) {
        null, "" -> null
        "portrait" -> VirtualScreenSpec.Orientation.PORTRAIT
        "landscape" -> VirtualScreenSpec.Orientation.LANDSCAPE
        else -> fail("orientation must be 'portrait' or 'landscape'.")
    }
    val (nw, nh, ndpi) = VirtualScreen.nativeSize(context)
    val size = try {
        VirtualScreenSpec.resolve(nw, nh, ndpi, preset, orientation, args.int("width"), args.int("height"), args.int("density"))
    } catch (e: IllegalArgumentException) {
        fail(e.message ?: "Invalid size.")
    }
    val (info, created) = VirtualScreen.create(context, conversationId, size)
    val shape = if (info.width > info.height) "landscape" else "portrait"
    ok(
        (if (created) "Virtual screen created" else "Existing virtual screen updated") +
            ": display ${info.displayId}, ${info.width}x${info.height} px at ${info.dpi} dpi, $shape. Pass screen='virtual' to open " +
            "apps and to the screen tools. When there is something for the user to see, move it to the main screen with move_app." +
            if (!created) " Element ids and screenshot coordinates from before the change are no longer valid: read the screen again." else "",
    )
}

private val removeVirtualScreen = tool(
    name = "remove_virtual_screen",
    title = "Quitar pantalla virtual",
    category = ToolCategory.SCREEN,
    description = "Remove the agent's virtual screen (apps still on it are closed) and restore the settings it changed. Call it when you " +
        "finish working on it; move first with move_app anything the user should keep.",
    parameters = schema(),
    summary = { "Quitar la pantalla virtual" },
) {
    if (VirtualScreen.remove(context, conversationId)) ok("Virtual screen removed.") else ok("There was no virtual screen.")
}

private val moveApp = tool(
    name = "move_app",
    title = "Mover app de pantalla",
    category = ToolCategory.SCREEN,
    description = "Move the app shown on one screen to the other, keeping it open: from='virtual' brings what you prepared on the " +
        "virtual screen to the user's screen (to='main'); from='main' sends the user's current app to the virtual screen. Some apps " +
        "keep their state when moved (browsers, forms); others reset it: compare before and after (see the instructions).",
    parameters = schema {
        string("from", "Screen the app is on now", required = true, enum = listOf("virtual", "main"))
        string("app", "Optional package name; default: the app on top of that screen")
    },
    summary = { a -> if (a.str("from") == "main") "Mover la app a la pantalla virtual" else "Traer la app a la pantalla principal" },
) { args ->
    val from = args.reqStr("from").trim().lowercase()
    if (from != "virtual" && from != "main") fail("from must be 'virtual' or 'main'.")
    val info = VirtualScreen.require(conversationId)
    val shell = PrivilegedShell.available(context) ?: fail("Moving apps between screens needs Shizuku (or root).")
    val source = if (from == "virtual") info.displayId else 0
    val target = if (from == "virtual") 0 else info.displayId
    val pkg = args.str("app")?.trim()?.takeIf { it.isNotEmpty() }

    val dump = shell.exec("dumpsys activity activities", 10_000).stdout
    val section = dump.substringAfter("Display #$source ", "").substringBefore("Display #")
    // Each task block lists its activities; take the first task whose activity matches the package (or the top one).
    val taskId = Regex("""\* Task\{\S+ #(\d+)""").findAll(section).map { it.groupValues[1] }.firstOrNull { id ->
        if (pkg == null) true
        else section.substringAfter("#$id").substringBefore("* Task{").contains("$pkg/")
    } ?: fail(
        if (pkg != null) "$pkg is not open on the $from screen."
        else "There is no app open on the $from screen.",
    )
    val r = shell.exec("am display move-stack $taskId $target", 10_000)
    if (!r.isSuccess) fail("Could not move it: ${r.stderr.ifBlank { r.stdout }.trim().take(300)}")
    delay(1200)
    ok(
        "Moved task $taskId from the $from screen to the ${if (target == 0) "main" else "virtual"} screen." +
            if (target == 0) " Read it with read_screen (screen='main') to check nothing was lost." else "",
    )
}

/** `am start --display` for the virtual screen (apps open there only through the shell). */
internal suspend fun startOnVirtual(context: Context, conversationId: String, intent: Intent): String {
    val info = VirtualScreen.require(conversationId)
    VirtualScreen.requireAwake(context)
    val shell = PrivilegedShell.available(context) ?: fail("The virtual screen needs Shizuku (or root).")
    val cmd = buildString {
        append("am start --user 0 --display ").append(info.displayId).append(" -f 0x18000000")
        intent.action?.let { append(" -a ").append(q(it)) }
        intent.data?.let { append(" -d ").append(q(it.toString())) }
        intent.type?.let { append(" -t ").append(q(it)) }
        intent.categories?.forEach { append(" -c ").append(q(it)) }
        intent.component?.let { append(" -n ").append(q(it.flattenToShortString())) }
            ?: intent.`package`?.let { append(" -p ").append(q(it)) }
        intent.extras?.let { extras ->
            for (key in extras.keySet()) {
                when (val v = @Suppress("DEPRECATION") extras.get(key)) {
                    is String -> append(" --es ").append(q(key)).append(' ').append(q(v))
                    is Boolean -> append(" --ez ").append(q(key)).append(' ').append(v)
                    is Int -> append(" --ei ").append(q(key)).append(' ').append(v)
                    is Long -> append(" --el ").append(q(key)).append(' ').append(v)
                    is Double, is Float -> append(" --ef ").append(q(key)).append(' ').append(v)
                }
            }
        }
    }
    val r = shell.exec(cmd, 15_000)
    val out = (r.stdout + r.stderr)
    if (!r.isSuccess || out.contains("Error", ignoreCase = false) || out.contains("Exception")) {
        fail("Could not open it on the virtual screen: ${out.trim().lines().take(3).joinToString(" ").take(300)}")
    }
    return "on the virtual screen"
}

private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

package com.agentr.tools.apps

import android.content.Context
import com.agentr.device.PrivilegedShell
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolRisk
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool

/**
 * App shortcuts (the ones a long press on an app icon shows: static, dynamic and pinned), read from the system's
 * shortcut service through Shizuku (`cmd shortcut get-shortcuts`), since only the default launcher may read them
 * through the official API. Each one stores the intent it launches, which `am start` can replay.
 */
object AppShortcuts {
    data class Shortcut(
        val pkg: String,
        val id: String,
        val shortLabel: String,
        val longLabel: String,
        val kind: String,
        val disabled: Boolean,
        /** The last intent of the shortcut (the one that does the action), as parsed from the dump. */
        val intent: ParsedIntent?,
    )

    data class ParsedIntent(
        val action: String?,
        val data: String?,
        val component: String?,
        val pkg: String?,
        val categories: List<String>,
        val extras: Map<String, Any>,
    )

    /** Shortcuts of [packages] (all launchable apps when null). */
    suspend fun read(context: Context, shell: PrivilegedShell, packages: List<String>?): List<Shortcut> {
        val pkgs = packages ?: launchableApps(context).map { it.packageName }
        if (pkgs.isEmpty()) return emptyList()
        // flags: 1 manifest | 2 dynamic | 4 pinned | 8 cached
        val cmd = pkgs.joinToString("; ") { "echo '@@PKG $it'; cmd shortcut get-shortcuts --flags 15 '$it' 2>/dev/null" }
        val out = shell.exec(cmd, 30_000).stdout
        val result = mutableListOf<Shortcut>()
        var current = ""
        val block = StringBuilder()
        fun flush() {
            if (block.isNotEmpty()) parse(current, block.toString())?.let(result::add)
            block.setLength(0)
        }
        for (line in out.lineSequence()) {
            when {
                line.startsWith("@@PKG ") -> { flush(); current = line.removePrefix("@@PKG ").trim() }
                line.startsWith("ShortcutInfo {") -> { flush(); block.append(line).append('\n') }
                else -> if (block.isNotEmpty()) block.append(line).append('\n')
            }
        }
        flush()
        return result
    }

    private fun field(block: String, name: String): String? =
        Regex("""(?m)^\s*$name=(.*?)(?:, resId=.*)?$""").find(block)?.groupValues?.get(1)?.trim()?.takeIf { it != "null" }

    private fun parse(pkg: String, block: String): Shortcut? {
        val id = Regex("""ShortcutInfo \{id=([^,]+),""").find(block)?.groupValues?.get(1) ?: return null
        val flags = Regex("""flags=0x[0-9a-f]+ \[([^\]]*)\]""").find(block)?.groupValues?.get(1).orEmpty()
        val kind = when {
            "Man" in flags -> "fijo"
            "Dyn" in flags -> "dinámico"
            "Pin" in flags -> "anclado"
            else -> "guardado"
        }
        val disabled = "Dis" in flags || field(block, "disabledReason")?.let { it != "[Not disabled]" } == true
        val intentsLine = Regex("""(?m)^\s*intents=\[(.*)\]\s*$""").find(block)?.groupValues?.get(1)
        return Shortcut(
            pkg = pkg,
            id = id,
            shortLabel = field(block, "shortLabel").orEmpty(),
            longLabel = field(block, "longLabel").orEmpty(),
            kind = kind,
            disabled = disabled,
            intent = intentsLine?.let(::lastIntent),
        )
    }

    /** The last "Intent { … }/extras" in a dump line (a shortcut may stack several; the last one acts). */
    private fun lastIntent(line: String): ParsedIntent? {
        val m = Regex("""Intent \{ (.*?) \}/(null|PersistableBundle\[\{(.*?)\}\])""").findAll(line).lastOrNull() ?: return null
        val body = m.groupValues[1]
        fun tok(key: String) = Regex("""(?:^| )$key=(\S+)""").find(body)?.groupValues?.get(1)
        val cats = Regex("""cat=\[([^\]]*)\]""").find(body)?.groupValues?.get(1)?.split(',')?.map { it.trim() }.orEmpty()
        val component = tok("cmp")?.let { c ->
            // "pkg/.Activity" or "pkg/full.Name"
            val (p, cls) = c.split('/', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            "$p/" + if (cls.startsWith(".")) p + cls else cls
        }
        return ParsedIntent(
            action = tok("act"),
            data = tok("dat"),
            component = component,
            pkg = tok("pkg"),
            categories = cats,
            extras = parseBundle(m.groupValues.getOrNull(3).orEmpty()),
        )
    }

    /** "a=1, b=text, c=true" → typed map (numbers as Long, booleans, the rest strings). Nested values are dropped. */
    private fun parseBundle(s: String): Map<String, Any> {
        if (s.isBlank()) return emptyMap()
        val out = linkedMapOf<String, Any>()
        for (part in s.split(", ")) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            val k = part.substring(0, i).trim()
            val v = part.substring(i + 1).trim()
            if (v.startsWith("[") || v.startsWith("{") || v.startsWith("PersistableBundle")) continue
            out[k] = v.toLongOrNull() ?: v.toBooleanStrictOrNull() ?: v
        }
        return out
    }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** The `am start` command that replays [shortcut]'s intent. */
    fun command(shortcut: Shortcut): String? {
        val i = shortcut.intent ?: return null
        val sb = StringBuilder("am start -W")
        i.action?.let { sb.append(" -a ").append(q(it)) }
        i.data?.let { sb.append(" -d ").append(q(it)) }
        i.categories.forEach { sb.append(" -c ").append(q(it)) }
        when {
            i.component != null -> sb.append(" -n ").append(q(i.component))
            else -> sb.append(" -p ").append(q(i.pkg ?: shortcut.pkg))
        }
        sb.append(" -f 0x10000000") // new task
        i.extras.forEach { (k, v) ->
            when (v) {
                is Long -> sb.append(if (v in Int.MIN_VALUE..Int.MAX_VALUE) " --ei " else " --el ").append(q(k)).append(' ').append(v)
                is Boolean -> sb.append(" --ez ").append(q(k)).append(' ').append(v)
                else -> sb.append(" --es ").append(q(k)).append(' ').append(q(v.toString()))
            }
        }
        return sb.toString()
    }
}

internal val listAppShortcuts = tool(
    name = "list_app_shortcuts",
    title = "Accesos directos de apps",
    category = ToolCategory.APPS,
    description = "List app shortcuts: the actions an app offers on a long press of its icon (e.g. Tailscale 'Connect', " +
        "YouTube 'Search', Telegram's recent chats, a contact's chat in WhatsApp). Launching one with run_app_shortcut does " +
        "that action in one step, without driving the UI: check them before navigating an app by hand. Pass 'app' (name or " +
        "package) for one app, or 'query' to search labels across all apps. Needs Shizuku.",
    parameters = schema {
        string("app", "App name or package to list (default: all apps)")
        string("query", "Only shortcuts whose label contains this text")
    },
    summary = { a -> "Accesos directos: ${a.str("app") ?: a.str("query") ?: "todas las apps"}" },
) { args ->
    val shell = PrivilegedShell.available(context) ?: fail("Shizuku is not available: app shortcuts can only be read through it.")
    val appArg = args.str("app")?.takeIf { it.isNotBlank() }
    val pkgs = appArg?.let { listOf((findApp(context, it) ?: fail("No installed app matches '$it'.")).packageName) }
    val query = args.str("query")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val labels = launchableApps(context).associate { it.packageName to it.label }
    val all = AppShortcuts.read(context, shell, pkgs)
        .filter { s -> query == null || listOf(s.shortLabel, s.longLabel, labels[s.pkg].orEmpty()).any { it.lowercase().contains(query) } }
    if (all.isEmpty()) return@tool ok(if (pkgs != null) "This app publishes no shortcuts." else "No shortcuts found.")
    val text = all.groupBy { it.pkg }.entries.joinToString("\n") { (pkg, list) ->
        "${labels[pkg] ?: pkg} ($pkg):\n" + list.distinctBy { it.id }.joinToString("\n") { s ->
            val label = s.longLabel.takeIf { it.isNotBlank() && it != s.shortLabel }?.let { "${s.shortLabel} — $it" } ?: s.shortLabel
            "  - id=${s.id} · ${label.ellipsize(100)} · ${s.kind}" + if (s.disabled) " · desactivado" else ""
        }
    }
    ok(text.take(15_000))
}

internal val runAppShortcut = tool(
    name = "run_app_shortcut",
    title = "Lanzar acceso directo",
    category = ToolCategory.APPS,
    risk = ToolRisk.SENSITIVE,
    description = "Run an app shortcut found with list_app_shortcuts (by app and id): it performs that action directly, " +
        "e.g. connect a VPN, open a given chat or start a search. Returns the activity that opened. Needs Shizuku.",
    parameters = schema {
        string("app", "App name or package of the shortcut", required = true)
        string("id", "Shortcut id from list_app_shortcuts", required = true)
    },
    summary = { a -> "Acceso directo ${a.str("id").orEmpty()} de ${a.str("app").orEmpty()}" },
) { args ->
    val shell = PrivilegedShell.available(context) ?: fail("Shizuku is not available: app shortcuts can only be run through it.")
    val app = findApp(context, args.reqStr("app")) ?: fail("No installed app matches '${args.reqStr("app")}'.")
    val id = args.reqStr("id")
    val shortcut = AppShortcuts.read(context, shell, listOf(app.packageName)).firstOrNull { it.id == id }
        ?: fail("${app.label} has no shortcut with id '$id'. Call list_app_shortcuts to see its shortcuts.")
    if (shortcut.disabled) fail("That shortcut is disabled by the app.")
    val cmd = AppShortcuts.command(shortcut) ?: fail("This shortcut has no intent that can be replayed.")
    val r = shell.exec(cmd, 15_000)
    val out = (r.stdout + r.stderr).trim()
    if (!r.isSuccess || out.contains("Error", ignoreCase = true) || out.contains("Exception")) {
        fail("Could not run it (the app may only allow its launcher to): ${out.lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" ")}")
    }
    val activity = Regex("""Activity: (\S+)""").find(out)?.groupValues?.get(1)
    ok("Ran '${shortcut.shortLabel}' of ${app.label}" + (activity?.let { ". Opened: $it" } ?: "."))
}

internal val listAppActivities = tool(
    name = "list_app_activities",
    title = "Pantallas de una app",
    category = ToolCategory.APPS,
    description = "List the activities (screens) of an app that other apps may open, with the intent actions and link " +
        "schemes each one accepts. Use it to find a deep entry point for start_intent or open_url when the app has no " +
        "shortcut for it.",
    parameters = schema {
        string("app", "App name or package", required = true)
    },
    summary = { a -> "Pantallas de ${a.str("app").orEmpty()}" },
) { args ->
    val app = findApp(context, args.reqStr("app")) ?: fail("No installed app matches '${args.reqStr("app")}'.")
    val shell = PrivilegedShell.available(context)
    // dumpsys package lists each exported activity under its intent filters ("Action:", "Scheme:", "Authority:").
    val dump = shell?.exec("dumpsys package ${app.packageName}", 15_000)?.stdout
        ?: fail("Shizuku is not available: needed to read the app's intent filters.")
    val section = dump.substringAfter("Activity Resolver Table:", "").substringBefore("Receiver Resolver Table:").substringBefore("Service Resolver Table:")
    val byActivity = linkedMapOf<String, MutableSet<String>>()
    var currentActivity: String? = null
    var filterLines = mutableListOf<String>()
    fun close() {
        val a = currentActivity ?: return
        val actions = filterLines.mapNotNull { Regex("""Action: "([^"]+)"""").find(it)?.groupValues?.get(1) }
        val schemes = filterLines.mapNotNull { Regex("""Scheme: "([^"]+)"""").find(it)?.groupValues?.get(1) }
        val hosts = filterLines.mapNotNull { Regex("""Authority: "([^"]+)"""").find(it)?.groupValues?.get(1) }
        val desc = buildList {
            actions.filter { it != "android.intent.action.VIEW" || schemes.isEmpty() }.forEach { add("action $it") }
            if (schemes.isNotEmpty()) add("links " + schemes.distinct().joinToString(",") { s -> if (hosts.isEmpty()) "$s:" else hosts.distinct().take(4).joinToString(",") { h -> "$s://$h" } })
        }
        if (desc.isNotEmpty()) byActivity.getOrPut(a) { linkedSetOf() }.addAll(desc)
    }
    for (line in section.lineSequence()) {
        val m = Regex("""^\s+[0-9a-f]+ (\S+/\S+) filter""").find(line)
        if (m != null) { close(); currentActivity = m.groupValues[1]; filterLines = mutableListOf(); continue }
        if (currentActivity != null) filterLines += line
    }
    close()
    if (byActivity.isEmpty()) return@tool ok("${app.label} exposes no activities with intent filters.")
    ok(
        "${app.label} (${app.packageName}) — open with start_intent (component + action) or open_url (links):\n" +
            byActivity.entries.joinToString("\n") { (a, d) -> "- $a: ${d.take(8).joinToString("; ")}" }.take(15_000),
    )
}

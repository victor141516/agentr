package com.agentr.tools.apps

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolRisk
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatTime
import com.agentr.tools.io
import com.agentr.tools.launchActivity
import com.agentr.tools.normalizeName
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.strList
import com.agentr.tools.tool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

fun appTools(): List<AgentTool> = listOf(
    listApps, launchApp, listAppShortcuts, runAppShortcut, listAppActivities, openUrl, startIntent, openSettings, appInfo,
    shareText, uninstallApp,
)

private val APPS = ToolCategory.APPS

/** A launchable app. */
data class InstalledApp(val label: String, val packageName: String)

/** Launchable apps sorted by label. */
@Suppress("DEPRECATION") // Flag-object overloads need API 33; minSdk is 31.
fun launchableApps(context: Context): List<InstalledApp> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(intent, 0)
        .map { InstalledApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
}

/** Resolves an exact package name or a fuzzy app label to an installed app. */
@Suppress("DEPRECATION")
fun findApp(context: Context, query: String): InstalledApp? {
    val pm = context.packageManager
    val q = query.trim()
    runCatching { pm.getApplicationInfo(q, 0) }.getOrNull()?.let {
        return InstalledApp(pm.getApplicationLabel(it).toString(), it.packageName)
    }
    val needle = normalizeName(q)
    if (needle.isEmpty()) return null
    val words = needle.split(Regex("\\s+"))
    return launchableApps(context)
        .map { app ->
            val label = normalizeName(app.label)
            val score = when {
                label == needle -> 100
                label.startsWith(needle) -> 80
                label.contains(needle) -> 60
                app.packageName.lowercase().contains(needle.replace(" ", "")) -> 50
                words.all { label.contains(it) } -> 40
                else -> 0
            }
            app to score - label.length / 10
        }
        .filter { it.second > 0 }
        .maxByOrNull { it.second }
        ?.first
}

private fun ToolContext.requireApp(query: String) = findApp(context, query)
    ?: fail("No installed app matches '$query'. Use list_apps to see the installed apps.")

private val listApps = tool(
    name = "list_apps",
    title = "Listar aplicaciones",
    category = APPS,
    description = "List the launchable apps installed on the phone (label and package name). Use it to find the package of an app before launching it or building an intent. Optionally filter by a query matched against label and package.",
    parameters = schema { string("query", "Optional case-insensitive filter on app label or package name") },
    summary = { a -> a.str("query")?.let { "Buscar aplicaciones: $it" } ?: "Listar aplicaciones" },
) { args ->
    val query = args.str("query")?.let(::normalizeName).orEmpty()
    val apps = io { launchableApps(context) }
        .filter { query.isEmpty() || normalizeName(it.label).contains(query) || it.packageName.lowercase().contains(query) }
    if (apps.isEmpty()) ok("No apps match '$query'.")
    else ok("${apps.size} apps:\n" + apps.joinToString("\n") { "${it.label} — ${it.packageName}" })
}

private val launchApp = tool(
    name = "launch_app",
    title = "Abrir aplicación",
    category = APPS,
    description = "Open an installed app by package name or by (fuzzy) app name, e.g. 'WhatsApp' or 'com.whatsapp'. After launching, use the screen tools to see and operate it.",
    parameters = schema {
        string("app", "Package name or app name", required = true)
        string("screen", "Where to open it: 'main' (the phone's screen, default) or 'virtual' (the agent's simulated screen; create it first with create_virtual_screen).", enum = listOf("main", "virtual"))
    },
    summary = { a -> "Abrir ${a.str("app")}" + if (a.str("screen") == "virtual") " en la pantalla virtual" else "" },
) { args ->
    val app = io { requireApp(args.reqStr("app")) }
    val pm = context.packageManager
    val intent = pm.getLaunchIntentForPackage(app.packageName)
        ?: pm.getLeanbackLaunchIntentForPackage(app.packageName)
        ?: fail("${app.label} (${app.packageName}) has no launchable activity.")
    if (com.agentr.tools.screen.isVirtual(args)) {
        com.agentr.tools.screen.startOnVirtual(context, conversationId, intent)
        return@tool ok("Launched ${app.label} (${app.packageName}) on the virtual screen. Use the screen tools with screen='virtual'.")
    }
    context.launchActivity(intent)
    ok("Launched ${app.label} (${app.packageName}).")
}

private val openUrl = tool(
    name = "open_url",
    title = "Abrir enlace",
    category = APPS,
    description = "Open a URL or URI (https:, tel:, geo:, mailto:, app deep links…) with the default handler, or with a specific app when 'package' is given. Use fetch_url instead when you only need to read a web page's content.",
    parameters = schema {
        string("url", "URL or URI to open; 'https://' is added when there is no scheme", required = true)
        string("package", "Optional package name of the app that should open it")
        string("screen", "Where to open it: 'main' (the phone's screen, default) or 'virtual' (the agent's simulated screen; create it first with create_virtual_screen).", enum = listOf("main", "virtual"))
    },
    summary = { a -> "Abrir ${a.str("url")}" + if (a.str("screen") == "virtual") " en la pantalla virtual" else "" },
) { args ->
    val raw = args.reqStr("url").trim()
    val uri = Uri.parse(if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(raw)) raw else "https://$raw")
    val pkg = args.str("package")?.takeIf { it.isNotBlank() }
    val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    if (com.agentr.tools.screen.isVirtual(args)) {
        pkg?.let(intent::setPackage)
        com.agentr.tools.screen.startOnVirtual(context, conversationId, intent)
        return@tool ok("Opened $uri on the virtual screen${pkg?.let { " with $it" }.orEmpty()}. Use the screen tools with screen='virtual'.")
    }
    if (pkg == null) {
        context.launchActivity(intent)
        return@tool ok("Opened $uri.")
    }
    try {
        context.startActivity(Intent(intent).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ok("Opened $uri with $pkg.")
    } catch (e: ActivityNotFoundException) {
        context.launchActivity(intent)
        ok("$pkg cannot open $uri, so it was opened with the default app instead.")
    }
}

private val startIntent = tool(
    name = "start_intent",
    title = "Lanzar intent",
    category = APPS,
    description = "Start an Android activity with an arbitrary intent (always with FLAG_ACTIVITY_NEW_TASK). Use it for deep links and app features that have no dedicated tool. Extras accept string, number, boolean or arrays of strings.",
    parameters = schema {
        string("action", "Intent action, e.g. android.intent.action.VIEW")
        string("data", "Data URI")
        string("mime_type", "MIME type")
        string("package", "Target package")
        string("component", "Explicit component 'package/.Activity' or 'package/full.ClassName'")
        string("class_name", "Fully qualified activity class (requires 'package')")
        stringArray("categories", "Intent categories, e.g. android.intent.category.BROWSABLE")
        obj("extras", "Extras as a JSON object of string/number/boolean/string-array values")
        stringArray("flags", "Additional flags by name, e.g. FLAG_ACTIVITY_CLEAR_TOP or CLEAR_TASK")
        string("screen", "Where to open it: 'main' (the phone's screen, default) or 'virtual' (the agent's simulated screen; create it first with create_virtual_screen).", enum = listOf("main", "virtual"))
    },
    summary = { a -> "Lanzar intent ${listOfNotNull(a.str("action"), a.str("data"), a.str("package") ?: a.str("component")).joinToString(" ")}" },
) { args ->
    val intent = Intent()
    args.str("action")?.let(intent::setAction)
    val data = args.str("data")?.let(Uri::parse)
    val mime = args.str("mime_type")
    when {
        data != null && mime != null -> intent.setDataAndType(data, mime)
        data != null -> intent.data = data
        mime != null -> intent.type = mime
    }
    val pkg = args.str("package")
    pkg?.let(intent::setPackage)
    args.str("component")?.let { c ->
        intent.component = ComponentName.unflattenFromString(c) ?: fail("Invalid component '$c'; use 'package/.Activity'.")
    }
    args.str("class_name")?.let { cls ->
        intent.component = ComponentName(pkg ?: fail("'class_name' requires 'package'."), cls)
    }
    args.strList("categories")?.forEach(intent::addCategory)
    (args["extras"] as? JsonObject)?.forEach { (key, value) -> putExtra(intent, key, value) }
    args.strList("flags")?.forEach { intent.addFlags(intentFlag(it)) }
    if (intent.action == null && intent.component == null && intent.`package` == null && intent.data == null) {
        fail("Provide at least an action, data, package or component.")
    }
    if (com.agentr.tools.screen.isVirtual(args)) {
        com.agentr.tools.screen.startOnVirtual(context, conversationId, intent)
        return@tool ok("Started on the virtual screen: ${intent.toUri(0)}")
    }
    context.launchActivity(intent)
    ok("Started activity for intent: ${intent.toUri(0)}")
}

private fun putExtra(intent: Intent, key: String, value: kotlinx.serialization.json.JsonElement) {
    when (value) {
        is JsonPrimitive -> when {
            value.isString -> intent.putExtra(key, value.content)
            value.booleanOrNull != null -> intent.putExtra(key, value.booleanOrNull!!)
            value.longOrNull != null -> value.longOrNull!!.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) intent.putExtra(key, it.toInt()) else intent.putExtra(key, it) }
            value.doubleOrNull != null -> intent.putExtra(key, value.doubleOrNull!!)
            else -> intent.putExtra(key, value.contentOrNull)
        }
        is JsonArray -> intent.putExtra(key, value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toTypedArray())
        else -> fail("Extra '$key' must be a string, number, boolean or array of strings.")
    }
}

private fun intentFlag(name: String): Int {
    val upper = name.trim().uppercase()
    val candidates = listOf(upper, "FLAG_$upper", "FLAG_ACTIVITY_$upper")
    for (field in candidates) {
        runCatching { return Intent::class.java.getField(field).getInt(null) }
    }
    val numeric = if (upper.startsWith("0X")) upper.drop(2).toIntOrNull(16) else upper.toIntOrNull()
    return numeric
        ?: fail("Unknown intent flag '$name'.")
}

private val settingsPages = mapOf(
    "main" to Settings.ACTION_SETTINGS,
    "wifi" to Settings.ACTION_WIFI_SETTINGS,
    "internet" to Settings.Panel.ACTION_INTERNET_CONNECTIVITY,
    "network" to Settings.ACTION_WIRELESS_SETTINGS,
    "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
    "display" to Settings.ACTION_DISPLAY_SETTINGS,
    "sound" to Settings.ACTION_SOUND_SETTINGS,
    "battery" to Intent.ACTION_POWER_USAGE_SUMMARY,
    "battery_saver" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
    "apps" to Settings.ACTION_APPLICATION_SETTINGS,
    "app_details" to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
    "notifications" to "android.settings.ALL_APPS_NOTIFICATION_SETTINGS",
    "do_not_disturb" to "android.settings.ZEN_MODE_SETTINGS",
    "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
    "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
    "date" to Settings.ACTION_DATE_SETTINGS,
    "language" to Settings.ACTION_LOCALE_SETTINGS,
    "keyboard" to Settings.ACTION_INPUT_METHOD_SETTINGS,
    "developer" to Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
    "nfc" to Settings.ACTION_NFC_SETTINGS,
    "airplane" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
    "data_usage" to Settings.ACTION_DATA_USAGE_SETTINGS,
    "security" to Settings.ACTION_SECURITY_SETTINGS,
    "privacy" to Settings.ACTION_PRIVACY_SETTINGS,
    "default_apps" to Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
    "accounts" to Settings.ACTION_SYNC_SETTINGS,
    "vpn" to Settings.ACTION_VPN_SETTINGS,
    "cast" to Settings.ACTION_CAST_SETTINGS,
    "device_info" to Settings.ACTION_DEVICE_INFO_SETTINGS,
    "usage_access" to Settings.ACTION_USAGE_ACCESS_SETTINGS,
    "overlay" to Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
    "write_settings" to Settings.ACTION_MANAGE_WRITE_SETTINGS,
    "all_files_access" to Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION,
)

/** Pages whose intent targets one app through a package: URI. */
private val packageUriPages = setOf("app_details", "overlay", "write_settings")

private val openSettings = tool(
    name = "open_settings",
    title = "Abrir ajustes",
    category = APPS,
    description = "Open a page of the system Settings app. Use 'page' for common pages; 'app_details' and 'notifications' accept 'package' to open that app's page. Use 'action' for any other Settings intent action (e.g. android.settings.HOTSPOT_SETTINGS is not public; prefer documented actions).",
    parameters = schema {
        string("page", "Settings page", enum = settingsPages.keys.toList())
        string("package", "Package for app-specific pages (app_details, notifications, overlay, write_settings)")
        string("action", "Raw settings intent action, used instead of 'page'")
    },
    summary = { a -> "Abrir ajustes: ${a.str("page") ?: a.str("action") ?: "principal"}" },
) { args ->
    val page = args.str("page")
    val pkg = args.str("package")?.takeIf { it.isNotBlank() }
    val intent = when {
        args.str("action") != null -> Intent(args.reqStr("action"))
        page == "notifications" && pkg != null ->
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
        page in packageUriPages ->
            Intent(settingsPages.getValue(page!!), Uri.parse("package:${pkg ?: if (page == "app_details") fail("'app_details' requires 'package'.") else context.packageName}"))
        page != null -> Intent(settingsPages[page] ?: fail("Unknown settings page '$page'."))
        else -> Intent(Settings.ACTION_SETTINGS)
    }
    context.launchActivity(intent)
    ok("Opened settings (${intent.action}${pkg?.let { " for $it" } ?: ""}).")
}

private val appInfo = tool(
    name = "app_info",
    title = "Información de app",
    category = APPS,
    description = "Get details of an installed app by package or name: label, version, install and update dates, whether it is enabled, system app and target SDK.",
    parameters = schema { string("app", "Package name or app name", required = true) },
    summary = { a -> "Información de ${a.str("app")}" },
) { args ->
    io {
        val app = requireApp(args.reqStr("app"))
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(app.packageName, 0)
        val ai = info.applicationInfo ?: fail("No application info for ${app.packageName}.")
        ok(
            buildString {
                appendLine("Label: ${app.label}")
                appendLine("Package: ${app.packageName}")
                appendLine("Version: ${info.versionName ?: "?"} (${info.longVersionCode})")
                appendLine("Installed: ${formatTime(info.firstInstallTime)}")
                appendLine("Updated: ${formatTime(info.lastUpdateTime)}")
                appendLine("Enabled: ${ai.enabled}")
                appendLine("System app: ${ai.flags and ApplicationInfo.FLAG_SYSTEM != 0}")
                appendLine("Target SDK: ${ai.targetSdkVersion}")
                append("Launchable: ${pm.getLaunchIntentForPackage(app.packageName) != null}")
            },
        )
    }
}

private val shareText = tool(
    name = "share_text",
    title = "Compartir texto",
    category = APPS,
    description = "Share text through the Android share sheet, or directly with one app when 'package' is given. The user (or you, with screen tools) then picks the destination and sends.",
    parameters = schema {
        string("text", "Text to share", required = true)
        string("subject", "Optional subject (used by email apps)")
        string("package", "Optional package to share directly with")
    },
    summary = { a -> "Compartir: ${a.str("text").orEmpty().ellipsize(60)}" },
) { args ->
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, args.reqStr("text"))
    args.str("subject")?.let { send.putExtra(Intent.EXTRA_SUBJECT, it) }
    val pkg = args.str("package")?.takeIf { it.isNotBlank() }
    if (pkg != null) {
        context.launchActivity(send.setPackage(pkg))
        ok("Opened $pkg with the shared text.")
    } else {
        context.launchActivity(Intent.createChooser(send, "Compartir"))
        ok("Opened the share sheet.")
    }
}

private val uninstallApp = tool(
    name = "uninstall_app",
    title = "Desinstalar aplicación",
    category = APPS,
    description = "Ask Android to uninstall an app (by package or name). This opens the system confirmation dialog; the user must confirm it (or you can press OK with screen tools if the user explicitly asked).",
    parameters = schema { string("app", "Package name or app name", required = true) },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Desinstalar ${a.str("app")}" },
) { args ->
    val app = io { requireApp(args.reqStr("app")) }
    if (app.packageName == context.packageName) fail("Refusing to uninstall Agentr itself.")
    context.launchActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")))
    ok("Opened the uninstall confirmation for ${app.label} (${app.packageName}).")
}

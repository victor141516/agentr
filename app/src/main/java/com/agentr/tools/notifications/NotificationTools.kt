package com.agentr.tools.notifications

import android.app.PendingIntent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.agentr.device.AgentNotificationListener
import com.agentr.device.DeviceCapabilities
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolRisk
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatTime
import com.agentr.tools.int
import com.agentr.tools.bool
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

fun notificationTools(): List<AgentTool> = listOf(
    notify, readNotifications, dismissNotification, replyToNotification, notificationAction, openNotification,
)

private val notify = tool(
    name = "notify",
    title = "Mostrar notificación",
    category = ToolCategory.NOTIFICATIONS,
    description = "Show a notification to the user from Agentr (title + text); tapping it opens this conversation. Use it when " +
        "the user asks to be notified, or in routines and long tasks to alert them of something worth their attention (not " +
        "for the final answer of a routine: that is notified automatically). Reusing 'tag' replaces the earlier notification " +
        "with that tag instead of adding another; 'important' makes it pop up with sound.",
    parameters = schema {
        string("title", "Short title", required = true)
        string("text", "Body text (plain text or light Markdown)")
        string("tag", "Optional id: a later notify with the same tag replaces this one")
        boolean("important", "Pop up with sound (default false: a normal notification)")
    },
    summary = { a -> "Notificar: ${a.str("title").orEmpty().ellipsize(60)}" },
) { args ->
    val title = args.reqStr("title")
    val shown = com.agentr.agent.Notifications.agentNotice(
        context, conversationId, title, args.str("text").orEmpty(), args.str("tag")?.takeIf { it.isNotBlank() }, args.bool("important") == true,
    )
    if (!shown) fail("Agentr is not allowed to post notifications. Ask the user to allow them in Android Settings › Apps › Agentr › Notifications.")
    ok("Notification shown: $title")
}

private val NOTIFICATIONS = ToolCategory.NOTIFICATIONS

const val NOTIFICATION_ACCESS_HINT =
    "Notification access is not enabled for Agentr. Ask the user to enable it in Agentr › Ajustes › Permisos (Acceso a notificaciones)."

/** Fails when notification access is off. */
fun ToolContext.requireNotificationAccess() {
    if (!DeviceCapabilities.isNotificationListenerEnabled(context)) fail(NOTIFICATION_ACCESS_HINT)
}

/** The connected listener; asks the system to rebind it when access is granted but it is not bound yet. */
private suspend fun ToolContext.listener(): AgentNotificationListener {
    requireNotificationAccess()
    AgentNotificationListener.instance?.let { return it }
    NotificationListenerService.requestRebind(AgentNotificationListener.componentName(context))
    return withTimeoutOrNull(3_000) {
        var current = AgentNotificationListener.instance
        while (current == null) {
            delay(100)
            current = AgentNotificationListener.instance
        }
        current
    } ?: fail("The notification listener is enabled but not connected yet. Try again in a few seconds; if it persists, the user should toggle notification access off and on.")
}

private suspend fun ToolContext.notification(key: String): Pair<AgentNotificationListener, StatusBarNotification> {
    val l = listener()
    val sbn = l.find(key) ?: fail("No active notification with key '$key'. Call read_notifications to get current keys.")
    return l to sbn
}

private const val KEY_HELP = "Notification key from read_notifications"

private val readNotifications = tool(
    name = "read_notifications",
    title = "Leer notificaciones",
    category = NOTIFICATIONS,
    description = "List the active notifications (newest first) with their key, app, title, text (including recent chat messages) and action buttons. Actions marked [reply] accept text via reply_to_notification. Use this to check new messages from WhatsApp, Telegram, SMS, email, etc.",
    parameters = schema {
        string("package", "Only notifications from this package (e.g. com.whatsapp)")
        integer("limit", "Maximum notifications (default 30, max 100)")
    },
    summary = { a -> "Leer notificaciones${a.str("package")?.let { " de $it" }.orEmpty()}" },
) { args ->
    val pkg = args.str("package")?.takeIf { it.isNotBlank() }
    val limit = (args.int("limit") ?: 30).coerceIn(1, 100)
    val items = io { listener().list() }
        .filter { pkg == null || it.packageName == pkg || it.appLabel.equals(pkg, ignoreCase = true) }
        .take(limit)
    if (items.isEmpty()) return@tool ok("No active notifications${pkg?.let { " from $it" }.orEmpty()}.")
    ok(items.joinToString("\n\n") { n ->
        buildString {
            append("key: ${n.key}\n${n.appLabel} (${n.packageName}) · ${formatTime(n.postTime)}")
            if (n.ongoing) append(" · ongoing")
            if (n.groupSummary) append(" · group summary")
            if (n.title.isNotBlank()) append("\nTitle: ${n.title}")
            if (n.text.isNotBlank()) append("\nText: ${n.text.ellipsize(1500)}")
            if (n.actions.isNotEmpty()) append("\nActions: ${n.actions.joinToString { if (it.acceptsInput) "${it.title} [reply]" else it.title }}")
        }
    })
}

private val dismissNotification = tool(
    name = "dismiss_notification",
    title = "Descartar notificación",
    category = NOTIFICATIONS,
    description = "Dismiss one notification by key, or all clearable notifications with key 'all'.",
    parameters = schema { string("key", "$KEY_HELP, or 'all'", required = true) },
    summary = { a -> if (a.str("key") == "all") "Descartar todas las notificaciones" else "Descartar notificación" },
) { args ->
    val key = args.reqStr("key")
    if (key == "all") {
        listener().dismissAll()
        return@tool ok("Dismissed all clearable notifications.")
    }
    val (l, sbn) = notification(key)
    if (!sbn.isClearable) fail("That notification is ongoing and cannot be dismissed.")
    l.dismiss(key)
    ok("Dismissed the notification.")
}

private val replyToNotification = tool(
    name = "reply_to_notification",
    title = "Responder notificación",
    category = NOTIFICATIONS,
    description = "Send a text reply through a notification's inline reply action (WhatsApp, Telegram, Messages, Signal, etc.) without opening the app. Get the key from read_notifications; the notification must show a [reply] action.",
    parameters = schema {
        string("key", KEY_HELP, required = true)
        string("text", "Reply text", required = true)
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Responder: ${a.str("text").orEmpty().ellipsize(60)}" },
) { args ->
    val text = args.reqStr("text")
    val (l, sbn) = notification(args.reqStr("key"))
    val action = try {
        l.reply(sbn, text)
    } catch (e: IllegalStateException) {
        fail("${e.message} Open the app (launch_app) and reply with the screen tools instead.")
    } catch (e: PendingIntent.CanceledException) {
        fail("The app cancelled its reply action; the notification may be outdated. Read notifications again.")
    }
    ok("Replied via '$action' to ${sbn.packageName}.")
}

private val notificationAction = tool(
    name = "notification_action",
    title = "Acción de notificación",
    category = NOTIFICATIONS,
    description = "Press an action button of a notification by its title (e.g. 'Mark as read', 'Archive', 'Snooze'). Get key and action titles from read_notifications.",
    parameters = schema {
        string("key", KEY_HELP, required = true)
        string("action", "Action title as listed by read_notifications", required = true)
    },
    risk = ToolRisk.SENSITIVE,
    summary = { a -> "Pulsar «${a.str("action")}» en una notificación" },
) { args ->
    val (l, sbn) = notification(args.reqStr("key"))
    val performed = try {
        l.perform(sbn, args.reqStr("action"))
    } catch (e: IllegalArgumentException) {
        fail(e.message ?: "Action not found.")
    } catch (e: PendingIntent.CanceledException) {
        fail("The app cancelled that action; the notification may be outdated.")
    }
    ok("Pressed '$performed' on the ${sbn.packageName} notification.")
}

private val openNotification = tool(
    name = "open_notification",
    title = "Abrir notificación",
    category = NOTIFICATIONS,
    description = "Open a notification as if the user tapped it (usually opens the related chat, email or screen in its app). Then use the screen tools.",
    parameters = schema { string("key", KEY_HELP, required = true) },
    summary = { "Abrir notificación" },
) { args ->
    val (l, sbn) = notification(args.reqStr("key"))
    val opened = try {
        l.open(sbn)
    } catch (e: PendingIntent.CanceledException) {
        fail("The app cancelled this notification's tap action.")
    }
    if (!opened) fail("This notification has no tap action; use launch_app with ${sbn.packageName}.")
    ok("Opened the ${sbn.packageName} notification.")
}

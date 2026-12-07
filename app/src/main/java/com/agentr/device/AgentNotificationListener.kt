package com.agentr.device

import android.app.Person
import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap

/** An action button of a notification. */
data class NotificationActionInfo(val title: String, val acceptsInput: Boolean)

/** Snapshot of an active notification. */
data class NotificationInfo(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val ongoing: Boolean,
    val clearable: Boolean,
    val groupSummary: Boolean,
    val actions: List<NotificationActionInfo>,
)

/**
 * Notification access: lists, dismisses and acts on other apps' notifications, and grants
 * MediaSessionManager access to active media sessions.
 */
class AgentNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun list(): List<NotificationInfo> =
        (activeNotifications ?: emptyArray()).sortedByDescending { it.postTime }.map(::describe)

    fun find(key: String): StatusBarNotification? = activeNotifications?.firstOrNull { it.key == key }

    fun dismiss(key: String) = cancelNotification(key)

    fun dismissAll() = cancelAllNotifications()

    /**
     * Replies through the first action that accepts free-form input (phone or Wear extender actions).
     * Returns the title of the action used.
     */
    fun reply(sbn: StatusBarNotification, text: String): String {
        val action = allActions(sbn.notification).firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
            ?: throw IllegalStateException("This notification has no reply action.")
        val inputs = action.remoteInputs
        val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
        val fillIn = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(inputs, fillIn, results)
        RemoteInput.setResultsSource(fillIn, RemoteInput.SOURCE_FREE_FORM_INPUT)
        action.actionIntent.fire(fillIn)
        return action.title?.toString().orEmpty()
    }

    /** Fires the action whose title matches [title] (case-insensitive, then substring). */
    fun perform(sbn: StatusBarNotification, title: String): String {
        val actions = allActions(sbn.notification)
        val action = actions.firstOrNull { it.title?.toString().equals(title, ignoreCase = true) }
            ?: actions.firstOrNull { it.title?.toString()?.contains(title, ignoreCase = true) == true }
            ?: throw IllegalArgumentException(
                "No action '$title'. Available: ${actions.joinToString { it.title?.toString().orEmpty() }.ifEmpty { "none" }}",
            )
        action.actionIntent.fire()
        return action.title?.toString().orEmpty()
    }

    /** Opens the notification as if tapped. */
    fun open(sbn: StatusBarNotification): Boolean {
        val intent: PendingIntent = sbn.notification.contentIntent ?: return false
        intent.fire()
        return true
    }

    /** Sends with our background-activity-start privilege so tapped intents can open their app. */
    private fun PendingIntent.fire(fillIn: Intent? = null) {
        val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                .toBundle()
        } else null
        send(this@AgentNotificationListener, 0, fillIn, null, null, null, options)
    }

    private fun describe(sbn: StatusBarNotification): NotificationInfo {
        val n = sbn.notification
        val extras = n.extras
        return NotificationInfo(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = labelOf(sbn.packageName),
            title = (extras.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty(),
            text = bodyOf(extras),
            postTime = sbn.postTime,
            ongoing = sbn.isOngoing,
            clearable = sbn.isClearable,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            actions = allActions(n).map { a ->
                NotificationActionInfo(a.title?.toString().orEmpty(), a.remoteInputs?.any { it.allowFreeFormInput } == true)
            },
        )
    }

    private fun bodyOf(extras: Bundle): String {
        // MessagingStyle stores each message as a Bundle with "text", "sender" and "sender_person".
        @Suppress("DEPRECATION")
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES).orEmpty().mapNotNull { it as? Bundle }
        if (messages.isNotEmpty()) {
            val self = extras.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME) ?: "Me"
            return messages.takeLast(MAX_MESSAGES).joinToString("\n") { m ->
                @Suppress("DEPRECATION")
                val sender = (m.getParcelable<Parcelable>("sender_person") as? Person)?.name ?: m.getCharSequence("sender") ?: self
                "$sender: ${m.getCharSequence("text") ?: ""}"
            }
        }
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.takeIf { it.isNotEmpty() }?.let { lines ->
            return lines.joinToString("\n")
        }
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT)
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
        return listOfNotNull(text?.toString(), sub?.toString()?.let { "($it)" }).joinToString(" ")
    }

    private fun allActions(n: Notification): List<Notification.Action> {
        val phone = n.actions?.toList().orEmpty()
        val wear = Notification.WearableExtender(n).actions.orEmpty()
        return phone + wear.filter { w -> phone.none { it.title?.toString() == w.title?.toString() } }
    }

    private fun labelOf(pkg: String): String = labels.getOrPut(pkg) {
        runCatching {
            @Suppress("DEPRECATION")
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrElse { if (it is PackageManager.NameNotFoundException) pkg else throw it }
    }

    private val labels = ConcurrentHashMap<String, String>()

    companion object {
        private const val MAX_MESSAGES = 8

        @Volatile
        var instance: AgentNotificationListener? = null

        fun componentName(context: Context) = ComponentName(context, AgentNotificationListener::class.java)
    }
}

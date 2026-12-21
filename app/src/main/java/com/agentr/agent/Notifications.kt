package com.agentr.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.agentr.AgentrApp
import com.agentr.AppGraph
import com.agentr.MainActivity
import com.agentr.R
import com.agentr.core.stripMarkdown
import com.agentr.core.AppVisibility
import com.agentr.core.model.Role
import com.agentr.graph

object Notifications {
    const val ID_SERVICE = 1
    private const val ACTION_APPROVE = "com.agentr.APPROVE"
    private const val ACTION_DENY = "com.agentr.DENY"
    private const val ACTION_ANSWER = "com.agentr.ANSWER"
    private const val EXTRA_CONVERSATION = "conversation"
    private const val EXTRA_ANSWER = "answer"
    /** Android shows at most three actions on a notification. */
    private const val MAX_ACTIONS = 3

    private fun nm(context: Context) = context.getSystemService(NotificationManager::class.java)

    private fun canPost(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun conversationIntent(context: Context, conversationId: String): PendingIntent =
        PendingIntent.getActivity(
            context, conversationId.hashCode(),
            Intent(Intent.ACTION_VIEW, Uri.parse("agentr://conversation/$conversationId"), context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** One slot per conversation for whatever it is waiting on: an approval or a question. */
    private fun promptId(conversationId: String) = 1000 + (conversationId.hashCode() and 0xffff)
    private fun resultId(conversationId: String) = 100_000 + (conversationId.hashCode() and 0xffff)

    /** Asks for approval from the notification shade when the user is not looking at the chat. */
    fun approval(graph: AppGraph, conversationId: String, request: ApprovalRequest) {
        val ctx = graph.app
        if (!canPost(ctx) || AppVisibility.visibleConversationId == conversationId && AppVisibility.isForeground) return
        fun action(action: String, code: Int) = PendingIntent.getBroadcast(
            ctx, promptId(conversationId) * 2 + code,
            Intent(action).setClass(ctx, ApprovalReceiver::class.java).putExtra(EXTRA_CONVERSATION, conversationId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(ctx, AgentrApp.CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("¿Permitir «${request.toolTitle}»?")
            .setContentText(request.summary)
            // Safe mode: the real content goes in the notification too (not a model's summary).
            .setStyle(Notification.BigTextStyle().bigText(request.safe?.let { s ->
                listOfNotNull(s.destination.takeIf { it.isNotBlank() }?.let { "Destino: $it" }, s.content.take(600), s.warnings.joinToString("\n").ifBlank { null })
                    .joinToString("\n\n")
            } ?: request.summary))
            .setContentIntent(conversationIntent(ctx, conversationId))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .addAction(Notification.Action.Builder(null, "Permitir", action(ACTION_APPROVE, 0)).build())
            .addAction(Notification.Action.Builder(null, "Denegar", action(ACTION_DENY, 1)).build())
            .build()
        nm(ctx).notify(promptId(conversationId), n)
    }

    /** Asks an `ask_user` question from the notification shade: up to three options as actions. */
    fun question(graph: AppGraph, conversationId: String, request: QuestionRequest) {
        val ctx = graph.app
        if (!canPost(ctx) || AppVisibility.visibleConversationId == conversationId && AppVisibility.isForeground) return
        val builder = Notification.Builder(ctx, AgentrApp.CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(request.question)
            .setContentText(request.options.joinToString(" · "))
            .setStyle(Notification.BigTextStyle().bigText(request.options.joinToString("\n") { "• $it" }))
            .setContentIntent(conversationIntent(ctx, conversationId))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
        if (request.options.size <= MAX_ACTIONS) {
            request.options.forEachIndexed { index, option ->
                val intent = PendingIntent.getBroadcast(
                    ctx, promptId(conversationId) * 8 + index,
                    Intent(ACTION_ANSWER).setClass(ctx, ApprovalReceiver::class.java)
                        .putExtra(EXTRA_CONVERSATION, conversationId)
                        .putExtra(EXTRA_ANSWER, option),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                builder.addAction(Notification.Action.Builder(null, option, intent).build())
            }
        }
        nm(ctx).notify(promptId(conversationId), builder.build())
    }

    /** Tells the user a secret is needed; it is typed in the chat's own field, never in the notification. */
    fun secret(graph: AppGraph, conversationId: String, request: SecretRequest) {
        val ctx = graph.app
        if (!canPost(ctx) || AppVisibility.visibleConversationId == conversationId && AppVisibility.isForeground) return
        val n = Notification.Builder(ctx, AgentrApp.CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Agentr necesita ${request.name}")
            .setContentText(request.purpose)
            .setStyle(Notification.BigTextStyle().bigText(request.purpose))
            .setContentIntent(conversationIntent(ctx, conversationId))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .build()
        nm(ctx).notify(promptId(conversationId), n)
    }

    fun cancelPrompt(context: Context, conversationId: String) = nm(context).cancel(promptId(conversationId))

    /**
     * A notification the agent posts on purpose (notify tool); tapping it opens [conversationId]. Each call is a new
     * notification unless it reuses [tag]. Returns false when notifications are not allowed.
     */
    fun agentNotice(context: Context, conversationId: String, title: String, text: String, tag: String?, important: Boolean): Boolean {
        if (!canPost(context)) return false
        val n = Notification.Builder(context, if (important) AgentrApp.CHANNEL_APPROVALS else AgentrApp.CHANNEL_RESULTS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(text.stripMarkdown().take(200))
            .setStyle(Notification.BigTextStyle().bigText(text.stripMarkdown().take(2000)))
            .setContentIntent(conversationIntent(context, conversationId))
            .setAutoCancel(true)
            .build()
        val id = if (tag != null) 200_000 + ((conversationId + tag).hashCode() and 0xffff) else (System.currentTimeMillis() % 1_000_000).toInt() + 300_000
        nm(context).notify(id, n)
        return true
    }

    private const val ID_UNLOCK = 2

    /** The agent needs the screen and the phone is locked: ask the user to unlock it (the agent waits meanwhile). */
    fun unlockNeeded(context: Context) {
        if (!canPost(context)) return
        val n = Notification.Builder(context, AgentrApp.CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Desbloquea el móvil")
            .setContentText("Agentr necesita la pantalla para seguir con la tarea. Esperará unos minutos.")
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .build()
        nm(context).notify(ID_UNLOCK, n)
    }

    fun cancelUnlockNeeded(context: Context) = nm(context).cancel(ID_UNLOCK)

    /** Posts the final answer when the user is elsewhere (routines post their own). */
    fun finished(graph: AppGraph, conversationId: String, failed: Boolean = false) {
        val ctx = graph.app
        val conv = graph.conversations.get(conversationId) ?: return
        if (conv.routineId != null) return
        if (AppVisibility.isForeground && AppVisibility.visibleConversationId == conversationId) return
        if (AppVisibility.isForeground && !failed) return
        val last = conv.messages.lastOrNull { it.role == Role.ASSISTANT }
        result(ctx, conversationId, conv.title, if (failed) "Error: ${last?.error.orEmpty()}" else last?.text.orEmpty().ifBlank { "Tarea terminada" })
    }

    fun result(context: Context, conversationId: String, title: String, text: String) {
        if (!canPost(context)) return
        val n = Notification.Builder(context, AgentrApp.CHANNEL_RESULTS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(text.stripMarkdown().take(200))
            .setStyle(Notification.BigTextStyle().bigText(text.stripMarkdown().take(2000)))
            .setContentIntent(conversationIntent(context, conversationId))
            .setAutoCancel(true)
            .build()
        nm(context).notify(resultId(conversationId), n)
    }

    /** Notification actions: approve/deny a tool, or pick an option of a question. */
    class ApprovalReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getStringExtra(EXTRA_CONVERSATION) ?: return
            val agent = context.graph.agent
            when (intent.action) {
                ACTION_ANSWER -> intent.getStringExtra(EXTRA_ANSWER)?.let { agent.answerQuestion(id, it) }
                else -> agent.respondApproval(id, approved = intent.action == ACTION_APPROVE)
            }
        }
    }
}

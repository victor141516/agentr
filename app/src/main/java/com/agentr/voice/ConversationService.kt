package com.agentr.voice

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.agentr.AgentrApp
import com.agentr.R
import com.agentr.agent.Notifications
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Microphone foreground service for the conversation mode: Android only lets an app record in the
 * background if a service of type "microphone" was started while the app was visible.
 */
class ConversationService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        startForeground(
            ID, build(ConversationMode.state.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        lifecycleScope.launch {
            ConversationMode.state.collectLatest { s ->
                if (s == null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    getSystemService(NotificationManager::class.java).notify(ID, build(s))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> ConversationMode.stop()
            ACTION_INTERRUPT -> ConversationMode.interrupt()
            ACTION_SEND -> ConversationMode.sendNow()
        }
        return START_NOT_STICKY
    }

    private fun build(s: ConversationMode.State?): Notification {
        fun action(a: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, ConversationService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when (s?.phase) {
            ConversationMode.Phase.LISTENING -> "Escuchando${s.engine.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()}…" +
                s.saying.takeIf { it.isNotBlank() }?.let { " «${it.takeLast(80)}»" }.orEmpty()
            ConversationMode.Phase.THINKING -> "Pensando…"
            ConversationMode.Phase.SPEAKING -> "Respondiendo"
            null -> "Preparando…"
        }
        val builder = Notification.Builder(this, AgentrApp.CHANNEL_AGENT)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Modo conversación")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        s?.let { builder.setContentIntent(Notifications.conversationIntent(this, it.conversationId)) }
        if (s?.phase == ConversationMode.Phase.SPEAKING) {
            builder.addAction(Notification.Action.Builder(null, "Interrumpir", action(ACTION_INTERRUPT, 1)).build())
        }
        if (s?.hold != null && s.saying.isNotBlank()) {
            builder.addAction(Notification.Action.Builder(null, "Enviar ya", action(ACTION_SEND, 3)).build())
        }
        builder.addAction(Notification.Action.Builder(null, "Terminar", action(ACTION_STOP, 2)).build())
        return builder.build()
    }

    companion object {
        private const val ID = 4207
        private const val ACTION_STOP = "com.agentr.CONVERSATION_STOP"
        private const val ACTION_INTERRUPT = "com.agentr.CONVERSATION_INTERRUPT"
        private const val ACTION_SEND = "com.agentr.CONVERSATION_SEND"

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, ConversationService::class.java))
            } catch (e: Exception) {
                Log.w("ConversationService", "Not started: ${e.message}")
            }
        }
    }
}

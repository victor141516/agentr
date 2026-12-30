package com.agentr.agent

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.agentr.AgentrApp
import com.agentr.MainActivity
import com.agentr.R
import com.agentr.graph
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the process alive while any agent run or side conversation is active, so the agent can
 * keep operating other apps. Stops itself when the last run finishes.
 */
class AgentService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        startForeground(Notifications.ID_SERVICE, build(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        lifecycleScope.launch {
            // Stay alive while the agent runs or background work it started is still going (so it can be told
            // when that work ends, even with Agentr in the background).
            kotlinx.coroutines.flow.combine(graph.agent.runs, com.agentr.tools.BackgroundTasks.running, graph.sideChats.runs) { runs, bg, side -> (runs + side) to bg }
                .collectLatest { (runs, bg) ->
                    val nm = getSystemService(android.app.NotificationManager::class.java)
                    when {
                        runs.isNotEmpty() -> nm.notify(Notifications.ID_SERVICE, build(runs.values.first(), runs.size))
                        bg.isNotEmpty() -> nm.notify(Notifications.ID_SERVICE, buildBackground(bg.size, bg.first().title))
                        else -> {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            graph.agent.stopAll()
            graph.sideChats.stopAll()
        }
        return START_NOT_STICKY
    }

    private fun build(run: LiveRun?, count: Int = 1): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, AgentService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val content = run?.let { Notifications.conversationIntent(this, it.conversationId) }
            ?: PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val title = when {
            count > 1 -> "Agentr está trabajando en $count tareas"
            else -> "Agentr está trabajando"
        }
        val text = run?.let { if (it.step > 0) "Paso ${it.step} · ${it.status}" else it.status } ?: "Preparando…"
        return Notification.Builder(this, AgentrApp.CHANNEL_AGENT)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(content)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "Detener", stop).build())
            .build()
    }

    private fun buildBackground(count: Int, title: String): Notification =
        Notification.Builder(this, AgentrApp.CHANNEL_AGENT)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(if (count == 1) "1 tarea en segundo plano" else "$count tareas en segundo plano")
            .setContentText(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()

    companion object {
        private const val ACTION_STOP = "com.agentr.STOP"

        /** Starts the service; silently skipped when Android forbids background FGS starts (e.g. from a routine). */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, AgentService::class.java))
            } catch (e: Exception) {
                Log.w("AgentService", "Foreground service not started: ${e.message}")
            }
        }
    }
}

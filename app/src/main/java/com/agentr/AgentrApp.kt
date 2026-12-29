package com.agentr

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import com.agentr.core.AppVisibility
import com.agentr.device.overlay.AgentOverlay
import kotlinx.coroutines.launch

class AgentrApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_AGENT, "Agente en ejecución", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Se muestra mientras el agente trabaja en segundo plano"
                },
                NotificationChannel(CHANNEL_RESULTS, "Respuestas y rutinas", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Resultados de rutinas y tareas terminadas en segundo plano"
                },
                NotificationChannel(CHANNEL_APPROVALS, "Confirmaciones", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "El agente necesita tu permiso para continuar"
                },
            )
        )
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { AppVisibility.startedActivities++ }
            override fun onActivityStopped(activity: Activity) { AppVisibility.startedActivities-- }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        graph.scope.launch { graph.routineScheduler.rescheduleAll() }
        graph.scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { com.agentr.skills.BundledSkills.install(this@AgentrApp) } }
        AgentOverlay.start(graph)
        graph.audioDevices.start()
        com.agentr.agent.BackgroundNotifier.install(graph)
    }

    companion object {
        const val CHANNEL_AGENT = "agent"
        const val CHANNEL_RESULTS = "results"
        const val CHANNEL_APPROVALS = "approvals"
    }
}

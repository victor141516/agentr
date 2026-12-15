package com.agentr.web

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
import com.agentr.MainActivity
import com.agentr.R
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Keeps the app alive while the web remote is on, with a notification to see it and turn it off. */
class WebRemoteService : LifecycleService() {

    /** While the web access is on the phone must keep serving with the screen off: CPU awake, wifi at full power. */
    private var cpuLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(ID, build(WebRemote.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        cpuLock = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "agentr:web-remote")
            .apply { setReferenceCounted(false); acquire(MAX_LOCK_MS) }
        wifiLock = runCatching {
            @Suppress("DEPRECATION")
            getSystemService(android.net.wifi.WifiManager::class.java)
                .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "agentr:web-remote")
                .apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        lifecycleScope.launch {
            WebRemote.state.collectLatest { s ->
                if (s == null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    getSystemService(NotificationManager::class.java).notify(ID, build(s))
                }
            }
        }
    }

    override fun onDestroy() {
        runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) WebRemote.stop(this)
        return START_NOT_STICKY
    }

    private fun build(s: WebRemote.State?): Notification {
        val connected = s?.clients?.count { it.status == WebRemote.Status.APPROVED && it.connected } ?: 0
        val pending = s?.clients?.count { it.status == WebRemote.Status.PENDING && it.connected } ?: 0
        val text = when {
            s == null -> "Arrancando…"
            connected > 0 -> if (connected == 1) "1 navegador conectado" else "$connected navegadores conectados"
            // Someone is waiting for approval: the countdown is paused meanwhile.
            pending > 0 -> "Esperando tu aprobación"
            else -> "Nadie conectado · se apaga en ${s.idleSecondsLeft ?: 15} s"
        }
        val address = s?.addresses?.firstOrNull()?.let { "https://$it:${WebRemote.HTTPS_PORT}" }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, WebRemoteService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            this, 8, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, AgentrApp.CHANNEL_AGENT)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Acceso web activo")
            .setContentText(listOfNotNull(text, address).joinToString(" · "))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "Apagar", stop).build())
            .build()
    }

    companion object {
        private const val ID = 4310
        /** Safety cap: the lock is released by onDestroy, this only guards against a leak. */
        private const val MAX_LOCK_MS = 12 * 60 * 60 * 1000L
        private const val ACTION_STOP = "com.agentr.WEB_STOP"

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, WebRemoteService::class.java))
            } catch (e: Exception) {
                Log.w("WebRemoteService", "Not started: ${e.message}")
            }
        }
    }
}

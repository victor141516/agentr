package com.agentr.web

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.agentr.AgentrApp
import com.agentr.MainActivity
import com.agentr.R

/** The phone-side prompt "Someone wants to connect from IP" with Allow / Reject, one per pending browser. */
object WebApprovals {
    private const val ACTION_ALLOW = "com.agentr.WEB_ALLOW"
    private const val ACTION_REJECT = "com.agentr.WEB_REJECT"
    private const val EXTRA_TOKEN = "token"
    private val shown = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun id(token: String) = 500_000 + (token.hashCode() and 0xffff)

    fun ask(context: Context, token: String, ip: String, browser: String) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        fun action(action: String, code: Int) = PendingIntent.getBroadcast(
            context, id(token) * 2 + code,
            Intent(action).setClass(context, Receiver::class.java).putExtra(EXTRA_TOKEN, token),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            context, 7, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(context, AgentrApp.CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Alguien quiere conectarse a Agentr")
            .setContentText("$browser desde $ip")
            .setStyle(Notification.BigTextStyle().bigText("$browser desde $ip quiere usar Agentr en remoto. Si no eres tú, recházalo."))
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Permitir", action(ACTION_ALLOW, 0)).build())
            .addAction(Notification.Action.Builder(null, "Rechazar", action(ACTION_REJECT, 1)).build())
            .build()
        context.getSystemService(NotificationManager::class.java).notify(id(token), n)
        shown += token
    }

    fun cancel(context: Context, token: String) {
        context.getSystemService(NotificationManager::class.java).cancel(id(token))
        shown -= token
    }

    fun cancelAll(context: Context) = shown.toList().forEach { cancel(context, it) }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val token = intent.getStringExtra(EXTRA_TOKEN) ?: return
            when (intent.action) {
                ACTION_ALLOW -> WebRemote.approve(context, token)
                ACTION_REJECT -> WebRemote.reject(context, token)
            }
        }
    }
}

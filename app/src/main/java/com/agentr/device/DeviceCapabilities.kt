package com.agentr.device

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import rikka.shizuku.Shizuku

enum class ShizukuState(val label: String) {
    NOT_INSTALLED("No instalado"),
    NOT_RUNNING("Instalado, no iniciado"),
    NO_PERMISSION("Sin permiso"),
    GRANTED("Concedido"),
}

/** A runtime permission group shown in the permissions screen. */
data class PermissionGroup(val key: String, val title: String, val description: String, val permissions: List<String>)

/** Status checks and settings intents for every capability the tools rely on. */
object DeviceCapabilities {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_REQUEST_CODE = 4711

    val runtimeGroups = listOf(
        PermissionGroup("notifications", "Notificaciones", "Avisos de progreso, rutinas y confirmaciones", listOf(Manifest.permission.POST_NOTIFICATIONS)),
        PermissionGroup("phone", "Llamadas", "Iniciar llamadas directamente y leer el registro", listOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_CALL_LOG)),
        PermissionGroup("sms", "SMS", "Enviar y leer mensajes de texto", listOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_SMS)),
        PermissionGroup("contacts", "Contactos", "Buscar y crear contactos", listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)),
        PermissionGroup("calendar", "Calendario", "Consultar y crear eventos", listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)),
        PermissionGroup("location", "Ubicación", "Saber dónde estás para responder preguntas locales", listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)),
        PermissionGroup("media", "Fotos y vídeos", "Buscar las últimas fotos de la galería", listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)),
        PermissionGroup("microphone", "Micrófono", "Dictar mensajes por voz", listOf(Manifest.permission.RECORD_AUDIO)),
    )

    fun isGranted(context: Context, group: PermissionGroup) =
        group.permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun hasPermission(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    // ---- Accessibility ----

    fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(context, AgentAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    fun accessibilitySettingsIntent() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- Notification listener ----

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
        val me = ComponentName(context, AgentNotificationListener::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    fun notificationListenerSettingsIntent(context: Context) =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(context, AgentNotificationListener::class.java).flattenToString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- Storage ----

    fun hasAllFilesAccess() = Environment.isExternalStorageManager()

    fun allFilesAccessIntent(context: Context) =
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- Display over other apps (floating bubble without accessibility) ----

    fun canDrawOverlays(context: Context) = Settings.canDrawOverlays(context)

    fun overlayIntent(context: Context) =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- Write settings (brightness, timeout) ----

    fun canWriteSettings(context: Context) = Settings.System.canWrite(context)

    fun writeSettingsIntent(context: Context) =
        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- Do not disturb ----

    fun hasDndAccess(context: Context) =
        context.getSystemService(android.app.NotificationManager::class.java).isNotificationPolicyAccessGranted

    fun dndAccessIntent() = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- Shizuku ----

    fun shizukuState(context: Context): ShizukuState {
        val installed = runCatching { context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0) }.isSuccess
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        return when {
            running && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false) -> ShizukuState.GRANTED
            running -> ShizukuState.NO_PERMISSION
            installed -> ShizukuState.NOT_RUNNING
            else -> ShizukuState.NOT_INSTALLED
        }
    }

    /** Shows Shizuku's permission dialog; the result arrives through Shizuku's listener. */
    fun requestShizukuPermission() {
        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
    }

    fun shizukuLaunchIntent(context: Context): Intent =
        context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun appDetailsIntent(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

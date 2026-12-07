package com.agentr.ui.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.PictureInPicture
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.DoNotDisturbOn
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SettingsSuggest
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.agentr.device.DeviceCapabilities
import com.agentr.device.PermissionGroup
import com.agentr.device.ShizukuState
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

// ---- State -------------------------------------------------------------------------------------

/** Snapshot of every capability the tools rely on; [refresh] re-reads them from the system. */
@Stable
internal class PermissionsState(private val context: Context) {
    var accessibility by mutableStateOf(false); private set
    var notificationListener by mutableStateOf(false); private set
    var allFiles by mutableStateOf(false); private set
    var writeSettings by mutableStateOf(false); private set
    var overlay by mutableStateOf(false); private set
    var dnd by mutableStateOf(false); private set
    var shizuku by mutableStateOf(ShizukuState.NOT_INSTALLED); private set
    var runtime by mutableStateOf(emptyMap<String, Boolean>()); private set

    fun refresh() {
        accessibility = DeviceCapabilities.isAccessibilityEnabled(context)
        notificationListener = DeviceCapabilities.isNotificationListenerEnabled(context)
        allFiles = DeviceCapabilities.hasAllFilesAccess()
        writeSettings = DeviceCapabilities.canWriteSettings(context)
        overlay = DeviceCapabilities.canDrawOverlays(context)
        dnd = DeviceCapabilities.hasDndAccess(context)
        shizuku = DeviceCapabilities.shizukuState(context)
        runtime = DeviceCapabilities.runtimeGroups.associate { it.key to DeviceCapabilities.isGranted(context, it) }
    }

    /** Granted count over the non-optional capabilities (Shizuku is optional). */
    val granted: Int
        get() = listOf(accessibility, notificationListener, allFiles, writeSettings, dnd, overlay).count { it } + runtime.values.count { it }

    val total: Int get() = 6 + DeviceCapabilities.runtimeGroups.size
}

/** Permission state refreshed on every resume and whenever Shizuku's binder or permission changes. */
@Composable
internal fun rememberPermissionsState(): PermissionsState {
    val context = LocalContext.current
    val state = remember(context) { PermissionsState(context.applicationContext).apply { refresh() } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { state.refresh() }
    DisposableEffect(state) {
        val onResult = Shizuku.OnRequestPermissionResultListener { _, _ -> state.refresh() }
        val onBinder = Shizuku.OnBinderReceivedListener { state.refresh() }
        val onDead = Shizuku.OnBinderDeadListener { state.refresh() }
        Shizuku.addRequestPermissionResultListener(onResult)
        Shizuku.addBinderReceivedListenerSticky(onBinder)
        Shizuku.addBinderDeadListener(onDead)
        onDispose {
            Shizuku.removeRequestPermissionResultListener(onResult)
            Shizuku.removeBinderReceivedListener(onBinder)
            Shizuku.removeBinderDeadListener(onDead)
        }
    }
    return state
}

/**
 * Returns a function that requests a runtime permission group. When Android stops showing the dialog
 * (permanently denied) the next request opens the app's details page instead.
 */
@Composable
internal fun rememberPermissionGroupRequester(state: PermissionsState, snackbar: SnackbarHostState): (PermissionGroup) -> Unit {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var pendingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var blocked by rememberSaveable { mutableStateOf(emptyList<String>()) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        state.refresh()
        val group = DeviceCapabilities.runtimeGroups.firstOrNull { it.key == pendingKey }
        pendingKey = null
        val denied = result.filterValues { !it }.keys
        if (group == null || denied.isEmpty() || activity == null) return@rememberLauncherForActivityResult
        if (denied.none { activity.shouldShowRequestPermissionRationale(it) }) {
            blocked = blocked + group.key
            scope.launch {
                val action = snackbar.showSnackbar(
                    message = "Permiso de ${group.title.lowercase()} denegado. Actívalo en los ajustes de la app.",
                    actionLabel = "Ajustes",
                )
                if (action == SnackbarResult.ActionPerformed) context.startActivitySafely(DeviceCapabilities.appDetailsIntent(context))
            }
        }
    }
    return { group ->
        if (group.key in blocked) {
            context.startActivitySafely(DeviceCapabilities.appDetailsIntent(context))
        } else {
            pendingKey = group.key
            launcher.launch(group.permissions.toTypedArray())
        }
    }
}

// ---- Screen ------------------------------------------------------------------------------------

@Composable
internal fun PermissionsScreen(onBack: () -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    val state = rememberPermissionsState()
    val request = rememberPermissionGroupRequester(state, snackbar)

    SettingsPage(title = "Permisos", onBack = onBack, snackbar = snackbar) {
        item {
            Text(
                "${state.granted} de ${state.total} permisos concedidos. Concede solo los que necesites: " +
                    "el agente te avisará cuando le falte alguno.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        sectionHeader("Control del teléfono")
        item { AccessibilityRow(state) }
        item { ShizukuRow(state) }
        sectionHeader("Accesos especiales")
        item { NotificationListenerRow(state) }
        item { AllFilesRow(state) }
        item { WriteSettingsRow(state) }
        item { OverlayRow(state) }
        item { DndRow(state) }
        sectionHeader("Permisos de la app")
        items(DeviceCapabilities.runtimeGroups, key = { "group_${it.key}" }) { group -> RuntimeGroupRow(group, state, request) }
    }
}

// ---- Rows (shared with onboarding) -------------------------------------------------------------

@Composable
internal fun AccessibilityRow(state: PermissionsState) {
    val context = LocalContext.current
    PermissionRow(
        icon = Icons.Outlined.Accessibility,
        title = "Servicio de accesibilidad",
        description = "Leer la pantalla y tocar, deslizar o escribir en cualquier app. " +
            "Si Android lo marca como ajuste restringido: Información de la app › ⋮ › Permitir ajustes restringidos.",
        granted = state.accessibility,
        actionLabel = "Activar",
    ) {
        context.startActivitySafely(DeviceCapabilities.accessibilitySettingsIntent(), DeviceCapabilities.appDetailsIntent(context))
    }
}

@Composable
internal fun NotificationListenerRow(state: PermissionsState) {
    val context = LocalContext.current
    PermissionRow(
        icon = Icons.Outlined.NotificationsActive,
        title = "Acceso a notificaciones",
        description = "Leer y descartar las notificaciones de otras apps",
        granted = state.notificationListener,
        actionLabel = "Activar",
    ) {
        context.startActivitySafely(
            DeviceCapabilities.notificationListenerSettingsIntent(context),
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
        )
    }
}

@Composable
internal fun AllFilesRow(state: PermissionsState) {
    val context = LocalContext.current
    PermissionRow(
        icon = Icons.Outlined.FolderOpen,
        title = "Acceso a todos los archivos",
        description = "Leer, crear y organizar archivos en el almacenamiento",
        granted = state.allFiles,
    ) {
        context.startActivitySafely(
            DeviceCapabilities.allFilesAccessIntent(context),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
        )
    }
}

@Composable
internal fun WriteSettingsRow(state: PermissionsState) {
    val context = LocalContext.current
    PermissionRow(
        icon = Icons.Outlined.SettingsSuggest,
        title = "Modificar ajustes del sistema",
        description = "Cambiar el brillo y el tiempo de apagado de pantalla",
        granted = state.writeSettings,
    ) {
        context.startActivitySafely(DeviceCapabilities.writeSettingsIntent(context), DeviceCapabilities.appDetailsIntent(context))
    }
}

@Composable
internal fun OverlayRow(state: PermissionsState) {
    val context = LocalContext.current
    PermissionRow(
        icon = Icons.Outlined.PictureInPicture,
        title = "Mostrar sobre otras apps",
        description = "Burbuja flotante del agente cuando el servicio de accesibilidad está desactivado",
        granted = state.overlay,
    ) {
        context.startActivitySafely(DeviceCapabilities.overlayIntent(context), DeviceCapabilities.appDetailsIntent(context))
    }
}

@Composable
internal fun DndRow(state: PermissionsState) {
    val context = LocalContext.current
    PermissionRow(
        icon = Icons.Outlined.DoNotDisturbOn,
        title = "No molestar",
        description = "Activar y desactivar el modo No molestar",
        granted = state.dnd,
    ) {
        context.startActivitySafely(DeviceCapabilities.dndAccessIntent())
    }
}

@Composable
internal fun ShizukuRow(state: PermissionsState) {
    val context = LocalContext.current
    val shizuku = state.shizuku
    PermissionRow(
        icon = Icons.Outlined.Terminal,
        title = "Shizuku (opcional)",
        description = "Comandos con privilegios de ADB y control de pantalla sin accesibilidad",
        granted = shizuku == ShizukuState.GRANTED,
        status = shizuku.label,
        actionLabel = when (shizuku) {
            ShizukuState.NOT_INSTALLED -> "Instalar"
            ShizukuState.NOT_RUNNING -> "Abrir"
            ShizukuState.NO_PERMISSION, ShizukuState.GRANTED -> "Permitir"
        },
    ) {
        when (shizuku) {
            ShizukuState.NO_PERMISSION -> DeviceCapabilities.requestShizukuPermission()
            else -> context.startActivitySafely(DeviceCapabilities.shizukuLaunchIntent(context))
        }
    }
}

@Composable
internal fun RuntimeGroupRow(group: PermissionGroup, state: PermissionsState, request: (PermissionGroup) -> Unit) {
    PermissionRow(
        icon = group.icon,
        title = group.title,
        description = group.description,
        granted = state.runtime[group.key] == true,
    ) { request(group) }
}

private val PermissionGroup.icon: ImageVector
    get() = when (key) {
        "notifications" -> Icons.Outlined.Notifications
        "phone" -> Icons.Outlined.Call
        "sms" -> Icons.Outlined.Sms
        "contacts" -> Icons.Outlined.Contacts
        "calendar" -> Icons.Outlined.Event
        "location" -> Icons.Outlined.LocationOn
        "media" -> Icons.Outlined.PhotoLibrary
        "microphone" -> Icons.Outlined.Mic
        else -> Icons.Outlined.Security
    }

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    description: String,
    granted: Boolean,
    status: String? = null,
    actionLabel: String = "Conceder",
    onAction: () -> Unit,
) {
    val statusColor = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(description)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(
                        if (granted) Icons.Filled.CheckCircle else Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        status ?: if (granted) "Concedido" else "No concedido",
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                    )
                }
            }
        },
        leadingContent = { SettingsIcon(icon) },
        trailingContent = if (granted) null else {
            { FilledTonalButton(onClick = onAction) { Text(actionLabel) } }
        },
        modifier = if (granted) Modifier else Modifier.clickable(onClick = onAction),
    )
}

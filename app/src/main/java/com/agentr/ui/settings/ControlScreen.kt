package com.agentr.ui.settings

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.material.icons.outlined.Assistant
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Grid4x4
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.PictureInPicture
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.runtime.Composable
import com.agentr.core.settings.ControlMode
import com.agentr.device.ShizukuState

private val ControlMode.explanation: String
    get() = when (this) {
        ControlMode.AUTO -> "Usa accesibilidad cuando está activa y Shizuku como alternativa."
        ControlMode.ACCESSIBILITY -> "La opción más precisa: lee los elementos de la pantalla y actúa sobre ellos directamente."
        ControlMode.SHIZUKU -> "Funciona sin el servicio de accesibilidad mediante comandos ADB. Requiere emparejar Shizuku y es menos preciso."
    }

private fun isDefaultAssistant(context: Context): Boolean {
    val roles = context.getSystemService(RoleManager::class.java) ?: return false
    return roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)
}

/** Asks for the phone's PIN, checks it with the system and saves it encrypted (or removes it). */
@Composable
private fun PinDialog(saved: Boolean, onDone: () -> Unit) {
    val graph = rememberGraph()
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    com.agentr.ui.glass.AppAlertDialog(
        onDismissRequest = onDone,
        title = { Text("PIN de desbloqueo") },
        text = {
            androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                Text(
                    "Se guarda cifrado en el móvil y solo se usa para desbloquear la pantalla cuando una tarea la necesita. " +
                        "Se teclea a través de Shizuku, así que quien tenga acceso a Shizuku o ADB podría verlo. Si cambias el PIN, actualízalo aquí.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it; error = null },
                    label = { Text("PIN o contraseña del móvil") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { { Text(it) } },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = pin.isNotEmpty() && !busy, onClick = {
                busy = true
                scope.launch {
                    com.agentr.device.ScreenGuard.verifyPin(context, pin)
                        .onSuccess { graph.credentials.update { it.copy(screenPin = pin) }; onDone() }
                        .onFailure { error = it.message }
                    busy = false
                }
            }) { Text("Guardar") }
        },
        dismissButton = {
            if (saved) TextButton(onClick = { graph.credentials.update { it.copy(screenPin = null) }; onDone() }) { Text("Quitar") }
            else TextButton(onClick = onDone) { Text("Cancelar") }
        },
    )
}

@Composable
internal fun ControlScreen(onBack: () -> Unit, onOpenPermissions: () -> Unit) {
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val permissions = rememberPermissionsState()
    val context = LocalContext.current
    var isAssistant by remember { mutableStateOf(isDefaultAssistant(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { isAssistant = isDefaultAssistant(context) }

    SettingsPage(title = "Control del teléfono", onBack = onBack) {
        sectionHeader("Asistente")
        item(key = "assistant") {
            SettingsLink(
                icon = Icons.Outlined.Assistant,
                title = if (isAssistant) "Agentr es tu asistente digital" else "Usar Agentr como asistente digital",
                summary = if (isAssistant) {
                    "Mantén pulsado el botón de encendido (si tu móvil lo tiene asignado al asistente) o desliza desde una esquina inferior para hablar con Agentr encima de cualquier app. Toca para cambiarlo."
                } else {
                    "Elige Agentr en «App de asistente digital» para abrirlo con el botón de encendido o deslizando desde una esquina, sin salir de la app en la que estés."
                },
            ) {
                context.startActivitySafely(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS), Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            }
        }

        sectionHeader("Pantalla bloqueada")
        item(key = "unlock") {
            val credentials by graph.credentials.credentials.collectAsState()
            var editing by remember { mutableStateOf(false) }
            val saved = !credentials.screenPin.isNullOrEmpty()
            SettingsLink(
                icon = Icons.Outlined.LockOpen,
                title = if (saved) "Desbloqueo automático activado" else "Desbloqueo automático",
                summary = if (saved) {
                    "Si una tarea necesita la pantalla y el móvil está bloqueado, Agentr teclea tu PIN y vuelve a bloquearlo al terminar. Toca para cambiarlo o quitarlo."
                } else {
                    "Guarda el PIN del móvil (cifrado) para que las tareas programadas puedan desbloquearlo solas. Sin él, Agentr te avisa y espera a que desbloquees."
                },
            ) { editing = true }
            if (editing) PinDialog(saved = saved, onDone = { editing = false })
        }
        // How the PIN is typed: the lock screen differs between Android builds.
        com.agentr.core.settings.UnlockMethod.entries.forEach { method ->
            item(key = "unlock_${method.name}") {
                SettingsRadio(
                    title = method.label,
                    summary = method.description,
                    selected = settings.unlockMethod == method,
                ) { graph.updateSettings { it.copy(unlockMethod = method) } }
            }
        }

        sectionHeader("Modo de control")
        ControlMode.entries.forEach { mode ->
            item(key = "mode_${mode.name}") {
                SettingsRadio(
                    title = mode.label,
                    summary = mode.explanation,
                    selected = settings.controlMode == mode,
                    icon = when (mode) {
                        ControlMode.AUTO -> Icons.Outlined.AutoAwesome
                        ControlMode.ACCESSIBILITY -> Icons.Outlined.Accessibility
                        ControlMode.SHIZUKU -> Icons.Outlined.Terminal
                    },
                ) { graph.updateSettings { it.copy(controlMode = mode) } }
            }
        }
        val missing = when (settings.controlMode) {
            ControlMode.AUTO -> if (!permissions.accessibility && permissions.shizuku != ShizukuState.GRANTED) "accesibilidad o Shizuku" else null
            ControlMode.ACCESSIBILITY -> if (!permissions.accessibility) "el servicio de accesibilidad" else null
            ControlMode.SHIZUKU -> if (permissions.shizuku != ShizukuState.GRANTED) "Shizuku" else null
        }
        missing?.let { need ->
            item(key = "missing") {
                SettingsLink(
                    icon = Icons.Outlined.Accessibility,
                    title = "Falta activar $need",
                    summary = "Sin él, el agente no puede controlar la pantalla. Toca para abrir los permisos.",
                    onClick = onOpenPermissions,
                )
            }
        }

        sectionHeader("Capturas de pantalla")
        item(key = "vision") {
            SettingsSwitch(
                icon = Icons.Outlined.Visibility,
                title = "Visión",
                summary = "Envía capturas al modelo para que vea la pantalla. Más fiable en apps con poca accesibilidad, pero consume muchos más tokens.",
                checked = settings.visionEnabled,
            ) { on -> graph.updateSettings { it.copy(visionEnabled = on) } }
        }
        item(key = "annotate") {
            SettingsSwitch(
                icon = Icons.Outlined.Grid4x4,
                title = "Marcar elementos en las capturas",
                summary = "Dibuja recuadros numerados sobre los elementos para que el modelo los señale con precisión.",
                checked = settings.annotateScreenshots,
                enabled = settings.visionEnabled,
            ) { on -> graph.updateSettings { it.copy(annotateScreenshots = on) } }
        }

        sectionHeader("Burbuja flotante")
        item(key = "overlay") {
            SettingsSwitch(
                icon = Icons.Outlined.PictureInPicture,
                title = "Mostrar la burbuja",
                summary = "Aparece sobre otras apps mientras el agente trabaja y sigue ahí al terminar: tócala para responder por voz. " +
                    "Arrástrala para moverla o suéltala en ✕ para ocultarla. Necesita el servicio de accesibilidad o el permiso «Mostrar sobre otras apps».",
                checked = settings.overlayEnabled,
            ) { on -> graph.updateSettings { it.copy(overlayEnabled = on) } }
        }
        item(key = "overlay_messages") {
            SettingsSwitch(
                icon = Icons.Outlined.ChatBubbleOutline,
                title = "Mostrar mensajes en la burbuja",
                summary = if (settings.overlayMessages) "Enseña a su lado los mensajes del agente, lo que está haciendo y sus preguntas, para responder ahí mismo"
                else "Solo se ve la burbuja. Si el agente te pregunta algo, tócala para responder en la app",
                checked = settings.overlayMessages,
                enabled = settings.overlayEnabled,
            ) { on -> graph.updateSettings { it.copy(overlayMessages = on) } }
        }
    }
}

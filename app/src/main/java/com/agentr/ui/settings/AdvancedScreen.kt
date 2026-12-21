package com.agentr.ui.settings

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.agentr.BuildConfig
import com.agentr.core.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun validateUrl(value: String): String? {
    if (value.isEmpty()) return null
    val uri = value.toUri()
    return if ((uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrEmpty()) null
    else "Introduce una URL completa, por ejemplo https://ejemplo.com"
}

@Composable
internal fun AdvancedScreen(onBack: () -> Unit) {
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var confirmReset by rememberSaveable { mutableStateOf(false) }

    SettingsPage(title = "Avanzado", onBack = onBack, snackbar = snackbar) {
        sectionHeader("Endpoints")
        item(key = "openai_url") {
            SettingsTextField(
                icon = Icons.Outlined.Cloud,
                title = "URL base de OpenAI",
                value = settings.openaiBaseUrl,
                emptySummary = "Oficial",
                dialogDescription = "Déjalo vacío para usar el servidor oficial. Útil para proxies compatibles.",
                placeholder = "https://api.openai.com/v1",
                keyboardType = KeyboardType.Uri,
                validate = ::validateUrl,
            ) { url -> graph.updateSettings { it.copy(openaiBaseUrl = url.trimEnd('/')) } }
        }
        item(key = "anthropic_url") {
            SettingsTextField(
                icon = Icons.Outlined.Cloud,
                title = "URL base de Anthropic",
                value = settings.anthropicBaseUrl,
                emptySummary = "Oficial",
                dialogDescription = "Déjalo vacío para usar el servidor oficial. Útil para proxies compatibles.",
                placeholder = "https://api.anthropic.com",
                keyboardType = KeyboardType.Uri,
                validate = ::validateUrl,
            ) { url -> graph.updateSettings { it.copy(anthropicBaseUrl = url.trimEnd('/')) } }
        }

        sectionHeader("Desarrollo")
        item(key = "mock") {
            SettingsTextField(
                icon = Icons.Outlined.DeveloperMode,
                title = "Servidor simulado",
                value = settings.mockServerUrl,
                emptySummary = "Desactivado",
                dialogDescription = "Envía todas las peticiones (API e inicios de sesión) a este servidor de pruebas en lugar de " +
                    "OpenAI y Anthropic. Desde el emulador, el ordenador es 10.0.2.2. Déjalo vacío para desactivarlo.",
                placeholder = "http://10.0.2.2:8787",
                keyboardType = KeyboardType.Uri,
                validate = ::validateUrl,
            ) { url -> graph.updateSettings { it.copy(mockServerUrl = url.trimEnd('/')) } }
        }
        if (settings.mockServerUrl.isNotEmpty()) {
            item(key = "mock_note") {
                InfoNote(
                    "El servidor simulado está activo: las respuestas no proceden de un modelo real.",
                    icon = Icons.Outlined.WarningAmber,
                )
            }
        }

        sectionHeader("Datos")
        item(key = "delete") {
            SettingsLink(
                icon = Icons.Outlined.DeleteForever,
                title = "Borrar todas las conversaciones",
                summary = "Elimina el historial y las capturas guardadas",
                onClick = { confirmDelete = true },
            )
        }
        item(key = "reset") {
            SettingsLink(
                icon = Icons.Outlined.RestartAlt,
                title = "Restablecer ajustes",
                summary = "Vuelve a los valores predeterminados; conserva las cuentas",
                onClick = { confirmReset = true },
            )
        }
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = "Borrar conversaciones",
            text = "Se eliminarán todas las conversaciones y sus imágenes. Esta acción no se puede deshacer.",
            confirmLabel = "Borrar",
            onDismiss = { confirmDelete = false },
        ) {
            scope.launch {
                withContext(Dispatchers.IO) { graph.conversations.deleteAll() }
                snackbar.showSnackbar("Conversaciones eliminadas")
            }
        }
    }
    if (confirmReset) {
        ConfirmDialog(
            title = "Restablecer ajustes",
            text = "Todos los ajustes volverán a sus valores predeterminados. Las cuentas y claves conectadas se conservan.",
            confirmLabel = "Restablecer",
            onDismiss = { confirmReset = false },
        ) {
            scope.launch {
                graph.settings.update { AppSettings(authMethod = it.authMethod, onboardingDone = true) }
                snackbar.showSnackbar("Ajustes restablecidos")
            }
        }
    }
}

@Composable
internal fun AboutScreen(onBack: () -> Unit) {
    SettingsPage(title = "Acerca de", onBack = onBack) {
        item(key = "hero") {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(24.dp),
            ) {
                TonalIcon(Icons.Outlined.SmartToy, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                Text("Agentr", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Versión ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Un agente de IA que conversa contigo y maneja tu teléfono: abre apps, toca y escribe en la pantalla, " +
                        "gestiona archivos, mensajes, calendario y mucho más.",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
            }
        }
        item(key = "updates") {
            val context = androidx.compose.ui.platform.LocalContext.current
            val updater = (context.applicationContext as com.agentr.AgentrApp).graph.updater
            val scope = rememberCoroutineScope()
            val state by updater.state.collectAsStateWithLifecycle()
            var asked by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
            if (asked) com.agentr.update.UpdateCheckEffect(updater) { msg ->
                asked = false
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
            }
            SettingsLink(
                icon = Icons.Outlined.SystemUpdate,
                title = "Buscar actualizaciones",
                summary = when (val s = state) {
                    com.agentr.update.AppUpdater.State.Checking -> "Comprobando…"
                    is com.agentr.update.AppUpdater.State.Available -> "Disponible la ${s.release.version}"
                    is com.agentr.update.AppUpdater.State.Downloading -> "Descargando… ${(s.progress * 100).toInt()} %"
                    is com.agentr.update.AppUpdater.State.Installing -> "Instalando la ${s.release.version}…"
                    else -> "Se comprueba sola al abrir la app (cada 5 minutos como mucho), con las releases de GitHub."
                },
            ) {
                asked = true
                scope.launch { updater.check(force = true) }
            }
        }
        sectionHeader("Avisos")
        item(key = "control") {
            SettingsInfo(
                icon = Icons.Outlined.WarningAmber,
                title = "El agente puede equivocarse",
                summary = "Actúa en tu nombre en otras apps. Revisa las acciones sensibles antes de confirmarlas y no le confíes " +
                    "operaciones irreversibles sin supervisión.",
            )
        }
        item(key = "privacy") {
            SettingsInfo(
                icon = Icons.Outlined.Lock,
                title = "Privacidad",
                summary = "Las conversaciones, los recuerdos y las credenciales se guardan solo en este dispositivo. El contenido " +
                    "de la pantalla y los datos que use el agente se envían al proveedor del modelo (OpenAI o Anthropic).",
            )
        }
        item(key = "terms") {
            SettingsInfo(
                icon = Icons.Outlined.Gavel,
                title = "Cuentas de suscripción",
                summary = SUBSCRIPTION_NOTE,
            )
        }
        item(key = "brand") {
            SettingsInfo(
                icon = Icons.Outlined.Info,
                title = "Proyecto independiente",
                summary = "Agentr no está afiliado a OpenAI ni a Anthropic. ChatGPT, Codex, Claude y Claude Code son marcas de sus respectivos propietarios.",
            )
        }
    }
}

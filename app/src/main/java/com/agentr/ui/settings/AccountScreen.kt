package com.agentr.ui.settings

import com.agentr.ui.glass.AppAlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Pin
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.auth.AccountInfo
import com.agentr.auth.AuthState
import com.agentr.auth.DeviceCode
import com.agentr.auth.RateLimits
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.Provider
import com.agentr.ui.glass.AppAlertDialog
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val SUBSCRIPTION_NOTE =
    "Los inicios de sesión con suscripción usan el OAuth de los clientes oficiales Codex, Claude Code y Gemini CLI. " +
        "El uso queda sujeto a los límites de tu plan y a las condiciones del proveedor, que pueden restringir su uso desde otras aplicaciones. " +
        "Google lo prohíbe expresamente y puede suspender la cuenta: para Gemini, la clave de API es la opción permitida."

@Composable
internal fun AccountScreen(onBack: () -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    SettingsPage(title = "Cuenta", onBack = onBack, snackbar = snackbar) {
        item {
            Text(
                "Conecta al menos una cuenta o clave y elige cuál usa el agente.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        item { AccountMethodsSection(snackbar = snackbar, selectable = true) }
        item { InfoNote(SUBSCRIPTION_NOTE, icon = Icons.Outlined.Policy) }
    }
}

/** Login flows that show a dialog. Saveable so the dialog survives configuration changes. */
private enum class LoginFlow { CODEX_BROWSER, CODEX_DEVICE, CODEX_IMPORT, CLAUDE_BROWSER, CLAUDE_TOKEN, GOOGLE_RISK, GOOGLE_BROWSER }

/**
 * Cards for every [AuthMethod] with their connection state and login/test/logout actions.
 * Shared by the account settings page and onboarding.
 */
@Composable
internal fun AccountMethodsSection(snackbar: SnackbarHostState, selectable: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val auth by remember(graph) { graph.auth.state }.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var flow by rememberSaveable { mutableStateOf<LoginFlow?>(null) }
    var loginUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var logoutTarget by rememberSaveable { mutableStateOf<AuthMethod?>(null) }
    var testing by remember { mutableStateOf<AuthMethod?>(null) }

    fun message(text: String) {
        scope.launch { snackbar.showSnackbar(text) }
    }

    fun onLoggedIn(method: AuthMethod, text: String) {
        flow = null
        loginUrl = null
        graph.scope.launch {
            graph.settings.update { if (it.authMethod == null) it.copy(authMethod = method) else it }
            graph.models.refresh(method)
        }
        message(text)
    }

    fun startBrowserLogin(target: LoginFlow, begin: () -> String) {
        runCatching(begin)
            .onSuccess { url ->
                loginUrl = url
                flow = target
                context.openCustomTab(url)
            }
            .onFailure { message("No se pudo iniciar el inicio de sesión: ${it.userMessage()}") }
    }

    val actions = MethodActions(
        onTest = { m ->
            testing = m
            scope.launch {
                val result = graph.auth.test(m)
                testing = null
                snackbar.showSnackbar(result.fold({ it }, { "Error: ${it.userMessage()}" }))
            }
        },
        onLogout = { logoutTarget = it },
        onSelect = { m -> if (auth.isConfigured(m)) graph.updateSettings { it.copy(authMethod = m) } },
    )

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ProviderLabel("OpenAI")
        MethodCard(AuthMethod.CODEX_OAUTH, auth, settings.authMethod, selectable, testing, actions) {
            auth.codexRateLimits?.let { RateLimitBars(it) }
            if (auth.codex == null) {
                Button(
                    onClick = { startBrowserLogin(LoginFlow.CODEX_BROWSER, graph.auth::beginCodexBrowserLogin) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Login, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Iniciar sesión con ChatGPT")
                }
                AlternativeActions {
                    TextButton(onClick = { flow = LoginFlow.CODEX_DEVICE }) {
                        Icon(Icons.Outlined.Pin, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Usar código de dispositivo")
                    }
                    TextButton(onClick = { flow = LoginFlow.CODEX_IMPORT }) {
                        Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Importar auth.json")
                    }
                }
            }
        }
        MethodCard(AuthMethod.OPENAI_API_KEY, auth, settings.authMethod, selectable, testing, actions) {
            ApiKeyEditor(AuthMethod.OPENAI_API_KEY, configured = auth.openAiKeyHint != null) {
                onLoggedIn(AuthMethod.OPENAI_API_KEY, "Clave de OpenAI guardada")
            }
        }
        ProviderLabel("Anthropic")
        MethodCard(AuthMethod.CLAUDE_OAUTH, auth, settings.authMethod, selectable, testing, actions) {
            if (auth.claude == null) {
                Button(
                    onClick = { startBrowserLogin(LoginFlow.CLAUDE_BROWSER, graph.auth::beginClaudeLogin) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Login, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Iniciar sesión con Claude")
                }
                AlternativeActions {
                    TextButton(onClick = { flow = LoginFlow.CLAUDE_TOKEN }) {
                        Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Pegar token de claude setup-token")
                    }
                }
            }
        }
        MethodCard(AuthMethod.ANTHROPIC_API_KEY, auth, settings.authMethod, selectable, testing, actions) {
            ApiKeyEditor(AuthMethod.ANTHROPIC_API_KEY, configured = auth.anthropicKeyHint != null) {
                onLoggedIn(AuthMethod.ANTHROPIC_API_KEY, "Clave de Anthropic guardada")
            }
        }
        ProviderLabel("Google")
        MethodCard(AuthMethod.GOOGLE_OAUTH, auth, settings.authMethod, selectable, testing, actions) {
            if (auth.google == null) {
                Text(
                    "Usa el plan Google AI Pro/Ultra de Google One. Google no permite este acceso desde aplicaciones de terceros " +
                        "y puede suspender tu cuenta: te lo explicamos antes de continuar.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Button(onClick = { flow = LoginFlow.GOOGLE_RISK }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.AutoMirrored.Outlined.Login, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Iniciar sesión con Google")
                }
            }
        }
        MethodCard(AuthMethod.GEMINI_API_KEY, auth, settings.authMethod, selectable, testing, actions) {
            ApiKeyEditor(AuthMethod.GEMINI_API_KEY, configured = auth.geminiKeyHint != null) {
                onLoggedIn(AuthMethod.GEMINI_API_KEY, "Clave de Gemini guardada")
            }
        }
    }

    val close = {
        flow = null
        loginUrl = null
    }
    when (flow) {
        LoginFlow.CODEX_BROWSER -> CodexBrowserDialog(
            url = loginUrl,
            onSuccess = { onLoggedIn(AuthMethod.CODEX_OAUTH, "Sesión de ChatGPT iniciada") },
            onCancel = {
                graph.auth.cancelCodexBrowserLogin()
                close()
            },
        )
        LoginFlow.CODEX_DEVICE -> CodexDeviceDialog(
            onSuccess = { onLoggedIn(AuthMethod.CODEX_OAUTH, "Sesión de ChatGPT iniciada") },
            onCancel = close,
        )
        LoginFlow.CODEX_IMPORT -> AsyncTextDialog(
            title = "Importar auth.json",
            description = "Pega el contenido de ~/.codex/auth.json de un equipo donde hayas iniciado sesión con Codex CLI.",
            label = "auth.json",
            placeholder = "{\"tokens\": { … }}",
            singleLine = false,
            confirmLabel = "Importar",
            submit = graph.auth::importCodexAuthJson,
            onSuccess = { onLoggedIn(AuthMethod.CODEX_OAUTH, "Cuenta de ChatGPT importada") },
            onCancel = close,
        )
        LoginFlow.CLAUDE_BROWSER -> AsyncTextDialog(
            title = "Iniciar sesión con Claude",
            description = "Autoriza el acceso en la página de Claude. Al terminar verás un código; cópialo y pégalo aquí.",
            label = "Código de autorización",
            placeholder = "código#estado",
            confirmLabel = "Conectar",
            submit = graph.auth::completeClaudeLogin,
            onSuccess = { onLoggedIn(AuthMethod.CLAUDE_OAUTH, "Sesión de Claude iniciada") },
            onCancel = close,
            header = { loginUrl?.let { url -> ReopenBrowserButton { context.openCustomTab(url) } } },
        )
        LoginFlow.CLAUDE_TOKEN -> AsyncTextDialog(
            title = "Token de Claude Code",
            description = "Ejecuta «claude setup-token» en un equipo con Claude Code y pega aquí el token que genera (sk-ant-oat…).",
            label = "Token",
            placeholder = "sk-ant-oat…",
            confirmLabel = "Guardar",
            secret = true,
            submit = graph.auth::setClaudeToken,
            onSuccess = { onLoggedIn(AuthMethod.CLAUDE_OAUTH, "Token de Claude guardado") },
            onCancel = close,
        )
        LoginFlow.GOOGLE_RISK -> GoogleRiskDialog(
            onConfirm = { startBrowserLogin(LoginFlow.GOOGLE_BROWSER, graph.auth::beginGoogleLogin) },
            onCancel = close,
        )
        LoginFlow.GOOGLE_BROWSER -> GoogleBrowserDialog(
            url = loginUrl,
            onSuccess = { onLoggedIn(AuthMethod.GOOGLE_OAUTH, "Sesión de Google iniciada") },
            onCancel = {
                graph.auth.cancelGoogleLogin()
                close()
            },
        )
        null -> Unit
    }

    logoutTarget?.let { m ->
        val subscription = m.subscription
        ConfirmDialog(
            title = if (subscription) "Cerrar sesión" else "Eliminar clave",
            text = if (subscription) "Se borrarán las credenciales de «${m.label}» de este dispositivo." else "Se borrará la clave guardada de «${m.label}».",
            confirmLabel = if (subscription) "Cerrar sesión" else "Eliminar",
            onDismiss = { logoutTarget = null },
        ) {
            scope.launch {
                graph.auth.logout(m)
                graph.settings.update { s ->
                    if (s.authMethod != m) s
                    else s.copy(authMethod = AuthMethod.entries.firstOrNull { it != m && graph.auth.state.value.isConfigured(it) })
                }
                snackbar.showSnackbar(if (subscription) "Sesión cerrada" else "Clave eliminada")
            }
        }
    }
}

private class MethodActions(
    val onTest: (AuthMethod) -> Unit,
    val onLogout: (AuthMethod) -> Unit,
    val onSelect: (AuthMethod) -> Unit,
)

@Composable
private fun ProviderLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 8.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlternativeActions(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) { content() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MethodCard(
    method: AuthMethod,
    auth: AuthState,
    active: AuthMethod?,
    selectable: Boolean,
    testing: AuthMethod?,
    actions: MethodActions,
    content: @Composable () -> Unit,
) {
    val configured = auth.isConfigured(method)
    val isActive = active == method
    val container by animateColorAsState(
        if (isActive) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        label = "methodCard",
    )
    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).animateContentSize(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = if (selectable) {
                    Modifier.selectable(selected = isActive, enabled = configured, role = Role.RadioButton) { actions.onSelect(method) }
                } else Modifier,
            ) {
                if (selectable) {
                    RadioButton(selected = isActive, onClick = null, enabled = configured)
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(method.label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        statusLine(method, auth),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (configured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (isActive && selectable) {
                        Text("En uso", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                if (configured) {
                    Icon(Icons.Filled.CheckCircle, contentDescription = "Conectado", tint = MaterialTheme.colorScheme.primary)
                }
            }
            content()
            if (configured) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { actions.onTest(method) }, enabled = testing == null) {
                        if (testing == method) {
                            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(ButtonDefaults.IconSize))
                        } else {
                            Icon(Icons.Outlined.NetworkCheck, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        }
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Probar conexión")
                    }
                    OutlinedButton(onClick = { actions.onLogout(method) }) {
                        Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(if (method.subscription) "Cerrar sesión" else "Eliminar clave")
                    }
                }
            }
        }
    }
}

private fun statusLine(method: AuthMethod, auth: AuthState): String = when (method) {
    AuthMethod.CODEX_OAUTH -> auth.codex?.describe() ?: "No conectado"
    AuthMethod.CLAUDE_OAUTH -> auth.claude?.describe() ?: "No conectado"
    AuthMethod.OPENAI_API_KEY -> auth.openAiKeyHint?.let { "Clave guardada: $it" } ?: "Sin clave"
    AuthMethod.ANTHROPIC_API_KEY -> auth.anthropicKeyHint?.let { "Clave guardada: $it" } ?: "Sin clave"
    AuthMethod.GOOGLE_OAUTH -> auth.google?.describe() ?: "No conectado"
    AuthMethod.GEMINI_API_KEY -> auth.geminiKeyHint?.let { "Clave guardada: $it" } ?: "Sin clave"
}

private fun AccountInfo.describe(): String =
    listOfNotNull(email, plan?.let { "Plan ${it.replaceFirstChar { c -> c.titlecase(Locale.ROOT) }}" })
        .joinToString(" · ")
        .ifEmpty { "Conectado" }

// ---- Rate limits -------------------------------------------------------------------------------

@Composable
private fun RateLimitBars(limits: RateLimits) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        limits.primaryUsedPercent?.let { LimitBar(it, limits.primaryWindowMinutes, limits.primaryResetAt) }
        limits.secondaryUsedPercent?.let { LimitBar(it, limits.secondaryWindowMinutes, limits.secondaryResetAt) }
    }
}

@Composable
private fun LimitBar(usedPercent: Double, windowMinutes: Int?, resetAt: Long?) {
    val fraction = (usedPercent / 100).toFloat().coerceIn(0f, 1f)
    val color = if (usedPercent >= 90) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row {
            Text(windowLabel(windowMinutes), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Text("${usedPercent.toInt()} % usado", style = MaterialTheme.typography.labelLarge, color = color)
        }
        LinearProgressIndicator(
            progress = { fraction },
            color = color,
            modifier = Modifier.fillMaxWidth().height(6.dp),
        )
        resetAt?.let {
            Text(
                "Se restablece ${formatDateTime(it)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun windowLabel(minutes: Int?): String = when {
    minutes == null -> "Límite de uso"
    minutes == 7 * 24 * 60 -> "Límite semanal"
    minutes % (24 * 60) == 0 -> "Límite de ${minutes / (24 * 60)} días"
    minutes % 60 == 0 -> "Límite de ${minutes / 60} h"
    else -> "Límite de $minutes min"
}

private val spanish: Locale = Locale.forLanguageTag("es")
private val dateTimeFormat = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", spanish)

internal fun formatDateTime(epochMillis: Long): String =
    dateTimeFormat.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

internal fun Throwable.userMessage(): String = message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName

// ---- API keys ----------------------------------------------------------------------------------

@Composable
private fun ApiKeyEditor(method: AuthMethod, configured: Boolean, onSaved: () -> Unit) {
    val context = LocalContext.current
    val graph = rememberGraph()
    val scope = rememberCoroutineScope()
    var editing by rememberSaveable(configured) { mutableStateOf(!configured) }
    var key by rememberSaveable { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val provider = method.provider

    if (!editing) {
        TextButton(onClick = { editing = true }) { Text("Cambiar clave") }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = key,
            onValueChange = {
                key = it
                error = null
            },
            label = { Text("Clave de API") },
            placeholder = { Text(when (provider) { Provider.OPENAI -> "sk-…"; Provider.ANTHROPIC -> "sk-ant-…"; Provider.GOOGLE -> "AIza…" }) },
            singleLine = true,
            isError = error != null,
            supportingText = error?.let { { Text(it) } },
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            trailingIcon = {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = if (visible) "Ocultar" else "Mostrar",
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                context.openCustomTab(
                    when (provider) {
                        Provider.OPENAI -> "https://platform.openai.com/api-keys"
                        Provider.ANTHROPIC -> "https://console.anthropic.com/settings/keys"
                        Provider.GOOGLE -> "https://aistudio.google.com/apikey"
                    },
                )
            }) {
                Text("Obtener una clave")
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            }
            Spacer(Modifier.weight(1f))
            if (configured) TextButton(onClick = { editing = false }) { Text("Cancelar") }
            Button(
                enabled = key.isNotBlank() && !saving,
                onClick = {
                    saving = true
                    scope.launch {
                        graph.auth.setApiKey(method, key.trim())
                            .onSuccess {
                                key = ""
                                visible = false
                                editing = false
                                onSaved()
                            }
                            .onFailure { error = it.userMessage() }
                        saving = false
                    }
                },
            ) { Text("Guardar") }
        }
    }
}

// ---- Dialogs -----------------------------------------------------------------------------------

@Composable
private fun ReopenBrowserButton(onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = ButtonDefaults.TextButtonWithIconContentPadding) {
        Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text("Abrir de nuevo la página")
    }
}

/** Dialog with a text field whose value is submitted asynchronously; shows progress and errors inline. */
@Composable
private fun AsyncTextDialog(
    title: String,
    description: String,
    label: String,
    placeholder: String,
    confirmLabel: String,
    submit: suspend (String) -> Result<Unit>,
    onSuccess: () -> Unit,
    onCancel: () -> Unit,
    singleLine: Boolean = true,
    secret: Boolean = false,
    externalError: String? = null,
    header: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val shownError = error ?: externalError

    AppAlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                header()
                Text(description, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = null
                    },
                    label = { Text(label) },
                    placeholder = { Text(placeholder) },
                    singleLine = singleLine,
                    minLines = if (singleLine) 1 else 5,
                    maxLines = if (singleLine) 1 else 10,
                    isError = shownError != null,
                    supportingText = shownError?.let { { Text(it) } },
                    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri,
                        autoCorrectEnabled = false,
                    ),
                    trailingIcon = {
                        IconButton(onClick = { context.clipboardText()?.let { text = it.trim() } }) {
                            Icon(Icons.Outlined.ContentPaste, contentDescription = "Pegar")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank() && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        submit(text.trim())
                            .onSuccess { onSuccess() }
                            .onFailure { error = it.userMessage() }
                        busy = false
                    }
                },
            ) {
                if (busy) CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp)) else Text(confirmLabel)
            }
        },
        dismissButton = { TextButton(onClick = onCancel, enabled = !busy) { Text("Cancelar") } },
    )
}

@Composable
private fun CodexBrowserDialog(url: String?, onSuccess: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val graph = rememberGraph()
    val currentOnSuccess by rememberUpdatedState(onSuccess)
    var awaitError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        graph.auth.awaitCodexBrowserLogin()
            .onSuccess { currentOnSuccess() }
            .onFailure { awaitError = it.userMessage() }
    }

    AsyncTextDialog(
        title = "Iniciar sesión con ChatGPT",
        description = "Si al terminar el navegador muestra un error de conexión, copia la dirección completa " +
            "(http://localhost:1455/auth/callback?…) y pégala aquí.",
        label = "Dirección de redirección",
        placeholder = "http://localhost:1455/auth/callback?code=…",
        confirmLabel = "Continuar",
        submit = graph.auth::completeCodexFromRedirect,
        onSuccess = onSuccess,
        onCancel = onCancel,
        externalError = awaitError,
        header = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (awaitError == null) CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                Text(
                    if (awaitError == null) "Completa el inicio de sesión en el navegador. Volverás aquí automáticamente."
                    else "No se pudo completar el inicio de sesión automáticamente.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            }
            url?.let { ReopenBrowserButton { context.openCustomTab(it) } }
            HorizontalDivider()
        },
    )
}

/** What Google says about this access, and the way out (the API key). Must be accepted before the login starts. */
@Composable
private fun GoogleRiskDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    AppAlertDialog(
        onDismissRequest = onCancel,
        icon = { Icon(Icons.Outlined.Policy, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text("Riesgo para tu cuenta de Google") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Este inicio de sesión usa el acceso del Gemini CLI. Según los términos de Google, acceder a Gemini Code Assist " +
                        "con software de terceros «es una violación de los términos y políticas aplicables» y " +
                        "«puede ser motivo de suspensión o cancelación de tu cuenta».",
                )
                Text(
                    "Agentr es software de terceros. Lo que arriesgas es tu cuenta de Google (Gmail, Drive, Fotos…), no solo tu " +
                        "suscripción de Google One.",
                    fontWeight = FontWeight.SemiBold,
                )
                Text("Si prefieres no asumirlo, usa una clave de API de Gemini: es la forma permitida.")
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Entiendo el riesgo y continúo", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancelar") } },
    )
}

@Composable
private fun GoogleBrowserDialog(url: String?, onSuccess: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val graph = rememberGraph()
    val currentOnSuccess by rememberUpdatedState(onSuccess)
    var awaitError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        graph.auth.awaitGoogleLogin()
            .onSuccess { currentOnSuccess() }
            .onFailure { awaitError = it.userMessage() }
    }

    AsyncTextDialog(
        title = "Iniciar sesión con Google",
        description = "Si al terminar el navegador muestra un error de conexión, copia la dirección completa " +
            "(http://127.0.0.1:…/oauth2callback?…) y pégala aquí.",
        label = "Dirección de redirección",
        placeholder = "http://127.0.0.1:…/oauth2callback?code=…",
        confirmLabel = "Continuar",
        submit = graph.auth::completeGoogleFromRedirect,
        onSuccess = onSuccess,
        onCancel = onCancel,
        externalError = awaitError,
        header = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (awaitError == null) CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                Text(
                    if (awaitError == null) "Completa el inicio de sesión en el navegador. Volverás aquí automáticamente."
                    else "No se pudo completar el inicio de sesión automáticamente.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            }
            url?.let { ReopenBrowserButton { context.openCustomTab(it) } }
            HorizontalDivider()
        },
    )
}

@Composable
private fun CodexDeviceDialog(onSuccess: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val graph = rememberGraph()
    val currentOnSuccess by rememberUpdatedState(onSuccess)
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    var code by remember { mutableStateOf<DeviceCode?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(attempt) {
        error = null
        code = null
        graph.auth.beginCodexDeviceLogin()
            .onSuccess { c ->
                code = c
                graph.auth.awaitCodexDeviceLogin(c)
                    .onSuccess { currentOnSuccess() }
                    .onFailure { error = it.userMessage() }
            }
            .onFailure { error = it.userMessage() }
    }

    AppAlertDialog(
        onDismissRequest = {},
        title = { Text("Código de dispositivo") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val c = code
                when {
                    error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                    c == null -> CircularProgressIndicator()
                    else -> {
                        Text(
                            "Abre la página de verificación, inicia sesión en ChatGPT e introduce este código:",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                c.userCode,
                                style = MaterialTheme.typography.headlineMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 3.sp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            IconButton(onClick = { context.copyToClipboard("Código", c.userCode) }) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = "Copiar código")
                            }
                        }
                        FilledTonalButton(onClick = {
                            context.copyToClipboard("Código", c.userCode)
                            context.openCustomTab(c.verificationUrl)
                        }) {
                            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text("Abrir página")
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("Esperando aprobación…", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(
                            "Si la página rechaza el código, activa el inicio de sesión con código de dispositivo en los ajustes de seguridad de ChatGPT.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (error != null) TextButton(onClick = { attempt++ }) { Text("Reintentar") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancelar") } },
    )
}

// ---- Clipboard ---------------------------------------------------------------------------------

internal fun Context.copyToClipboard(label: String, text: String) {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun Context.clipboardText(): String? =
    getSystemService(ClipboardManager::class.java).primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.coerceToText(this)
        ?.toString()

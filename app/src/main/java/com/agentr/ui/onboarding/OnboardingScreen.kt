package com.agentr.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.Celebration
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.device.DeviceCapabilities
import com.agentr.ui.settings.AccessibilityRow
import com.agentr.ui.settings.AccountMethodsSection
import com.agentr.ui.settings.AllFilesRow
import com.agentr.ui.settings.InfoNote
import com.agentr.ui.settings.NotificationListenerRow
import com.agentr.ui.settings.RuntimeGroupRow
import com.agentr.ui.settings.SUBSCRIPTION_NOTE
import com.agentr.ui.settings.ShizukuRow
import com.agentr.ui.settings.TonalIcon
import com.agentr.ui.settings.collectSettings
import com.agentr.ui.settings.rememberGraph
import com.agentr.ui.settings.rememberPermissionGroupRequester
import com.agentr.ui.settings.rememberPermissionsState
import kotlinx.coroutines.launch

private const val PAGE_COUNT = 4

/** First-run flow: welcome, account connection, essential permissions and a final summary. */
@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    val graph = rememberGraph()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val pager = rememberPagerState { PAGE_COUNT }
    var finishing by remember { mutableStateOf(false) }
    val page = pager.currentPage
    val last = page == PAGE_COUNT - 1

    fun finish() {
        if (finishing) return
        finishing = true
        scope.launch {
            graph.settings.update { it.copy(onboardingDone = true) }
            onDone()
        }
    }

    fun goTo(target: Int) {
        scope.launch { pager.animateScrollToPage(target) }
    }

    BackHandler(enabled = page > 0) { goTo(page - 1) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp).height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!last) TextButton(onClick = ::finish, enabled = !finishing) { Text("Saltar") }
            }
        },
        bottomBar = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Box(Modifier.weight(1f)) {
                    if (page > 0) TextButton(onClick = { goTo(page - 1) }) { Text("Atrás") }
                }
                PageIndicator(count = PAGE_COUNT, current = page)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    Button(
                        enabled = !finishing,
                        onClick = { if (last) finish() else goTo(page + 1) },
                    ) { Text(if (last) "Empezar" else "Siguiente") }
                }
            }
        },
    ) { padding ->
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().padding(padding)) { index ->
            when (index) {
                0 -> WelcomePage()
                1 -> AccountPage(snackbar)
                2 -> PermissionsPage(snackbar)
                else -> ReadyPage()
            }
        }
    }
}

@Composable
private fun PageIndicator(count: Int, current: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { i ->
            val selected = i == current
            val width by animateDpAsState(if (selected) 24.dp else 8.dp, label = "dotWidth")
            val color by animateColorAsState(
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                label = "dotColor",
            )
            Box(Modifier.height(8.dp).width(width).background(color, CircleShape))
        }
    }
}

@Composable
private fun PageColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

@Composable
private fun Hero(icon: ImageVector, title: String, subtitle: String) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.padding(top = 16.dp).size(112.dp),
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, modifier = Modifier.size(56.dp)) }
    }
    Spacer(Modifier.height(24.dp))
    Text(
        title,
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 24.dp),
    )
    Spacer(Modifier.height(8.dp))
    Text(
        subtitle,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 32.dp),
    )
    Spacer(Modifier.height(24.dp))
}

@Composable
private fun Feature(icon: ImageVector, title: String, text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
    ) {
        TonalIcon(icon, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun WelcomePage() = PageColumn {
    Hero(Icons.Outlined.SmartToy, "Hola, soy Agentr", "Un agente de IA que conversa contigo y usa el teléfono por ti.")
    Feature(Icons.AutoMirrored.Outlined.Chat, "Pídelo con tus palabras", "Escribe o dicta lo que necesitas en varias conversaciones.")
    Feature(Icons.Outlined.TouchApp, "Maneja cualquier app", "Lee la pantalla, toca, desliza y escribe como lo harías tú.")
    Feature(Icons.Outlined.Hub, "Acceso directo al sistema", "Llamadas, SMS, contactos, calendario, alarmas, archivos y ajustes.")
    Feature(Icons.Outlined.Schedule, "Rutinas", "Programa tareas que se ejecutan solas cada día o cada cierto tiempo.")
    Feature(Icons.Outlined.Lock, "Tú tienes el control", "Confirma las acciones sensibles y elige qué herramientas puede usar.")
}

@Composable
private fun AccountPage(snackbar: SnackbarHostState) = PageColumn {
    Hero(
        Icons.Outlined.Key,
        "Conecta una cuenta",
        "Usa tu suscripción de ChatGPT o Claude, o una clave de API de OpenAI o Anthropic.",
    )
    AccountMethodsSection(snackbar = snackbar, selectable = false)
    Spacer(Modifier.height(8.dp))
    InfoNote(SUBSCRIPTION_NOTE)
}

@Composable
private fun PermissionsPage(snackbar: SnackbarHostState) = PageColumn {
    val state = rememberPermissionsState()
    val request = rememberPermissionGroupRequester(state, snackbar)
    val notifications = remember { DeviceCapabilities.runtimeGroups.first { it.key == "notifications" } }
    Hero(
        Icons.Outlined.Shield,
        "Permisos esenciales",
        "Para controlar el teléfono, Agentr necesita algunos accesos especiales. Puedes conceder el resto más tarde.",
    )
    AccessibilityRow(state)
    RuntimeGroupRow(notifications, state, request)
    NotificationListenerRow(state)
    AllFilesRow(state)
    ShizukuRow(state)
    InfoNote("Tienes todos los permisos en Ajustes › Permisos. El agente te avisará si le falta alguno para una tarea.")
}

@Composable
private fun ReadyPage() = PageColumn {
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val auth by remember(graph) { graph.auth.state }.collectAsStateWithLifecycle()
    val method = settings.authMethod?.takeIf(auth::isConfigured)
    Hero(
        Icons.Outlined.Celebration,
        "Todo listo",
        method?.let { "Usarás «${it.label}». Puedes cambiarlo cuando quieras en Ajustes." }
            ?: "Puedes explorar la app y conectar una cuenta más tarde desde Ajustes › Cuenta.",
    )
    if (method == null) {
        InfoNote("Sin una cuenta conectada el agente no puede responder.", icon = Icons.Outlined.WarningAmber)
    }
    Text(
        "Prueba a pedirle:",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
    )
    listOf(
        "Pon una alarma mañana a las 7:30",
        "Abre YouTube y busca recetas de paella",
        "Resume mis notificaciones",
        "Envía un WhatsApp a Ana diciendo que llego tarde",
    ).forEach { ExamplePrompt(it) }
}

@Composable
private fun ExamplePrompt(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Icon(Icons.AutoMirrored.Outlined.Chat, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text("«$text»", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

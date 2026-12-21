package com.agentr.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.BlurOn
import com.agentr.ui.glass.GlassSupport
import com.agentr.core.settings.UiStyle
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.clickable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.agentr.BuildConfig
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.ThemeMode

private object Routes {
    const val ROOT = "settings"
    const val ACCOUNT = "settings/account"
    const val MODEL = "settings/model"
    const val TOOLS = "settings/tools"
    const val PERMISSIONS = "settings/permissions"
    const val CONTROL = "settings/control"
    const val PERSONALIZATION = "settings/personalization"
    const val MEMORY = "settings/memory"
    const val SECRETS = "settings/secrets"
    const val ROUTINES = "settings/routines"
    const val SKILLS = "settings/skills"
    const val PROMPT = "settings/prompt"
    const val APPEARANCE = "settings/appearance"
    const val GLASS = "settings/glass"
    const val ADVANCED = "settings/advanced"
    const val ABOUT = "settings/about"
}

/** Registers the settings screens: entry route `settings`, sub-pages `settings/<page>`. */
fun NavGraphBuilder.settingsGraph(nav: NavController) {
    val open: (String) -> Unit = { route -> nav.navigate(route) { launchSingleTop = true } }

    composable(Routes.ROOT) { SettingsRootScreen(onBack = dropUnlessResumed { nav.popBackStack() }, onOpen = open) }
    composable(Routes.ACCOUNT) { AccountScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.MODEL) {
        ModelScreen(onBack = dropUnlessResumed { nav.popBackStack() }, onOpenAccount = { open(Routes.ACCOUNT) })
    }
    composable(Routes.TOOLS) { ToolsScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.PERMISSIONS) { PermissionsScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.CONTROL) {
        ControlScreen(onBack = dropUnlessResumed { nav.popBackStack() }, onOpenPermissions = { open(Routes.PERMISSIONS) })
    }
    composable(Routes.PERSONALIZATION) {
        PersonalizationScreen(onBack = dropUnlessResumed { nav.popBackStack() }, onOpenMemory = { open(Routes.MEMORY) })
    }
    composable(Routes.MEMORY) { MemoryScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.SECRETS) { SecretsScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.ROUTINES) { RoutinesScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.SKILLS) { SkillsScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.PROMPT) { PromptScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.APPEARANCE) {
        AppearanceScreen(onBack = dropUnlessResumed { nav.popBackStack() }, onOpenGlass = { open(Routes.GLASS) })
    }
    composable(Routes.GLASS) { GlassSettingsScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.ADVANCED) { AdvancedScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
    composable(Routes.ABOUT) { AboutScreen(onBack = dropUnlessResumed { nav.popBackStack() }) }
}

private fun AuthMethod.shortLabel() = when (this) {
    AuthMethod.CODEX_OAUTH -> "ChatGPT"
    AuthMethod.OPENAI_API_KEY -> "API de OpenAI"
    AuthMethod.CLAUDE_OAUTH -> "Claude"
    AuthMethod.ANTHROPIC_API_KEY -> "API de Anthropic"
    AuthMethod.GOOGLE_OAUTH -> "Google"
    AuthMethod.GEMINI_API_KEY -> "API de Gemini"
}

@Composable
private fun SettingsRootScreen(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val auth by remember(graph) { graph.auth.state }.collectAsStateWithLifecycle()
    val catalogs by remember(graph) { graph.models.catalogs }.collectAsStateWithLifecycle()
    val routines by remember(graph) { graph.routines.items }.collectAsStateWithLifecycle()
    val permissions = rememberPermissionsState()
    val toolNames = remember(graph) { graph.tools.all.map { it.name } }

    val method = settings.authMethod
    val accountSummary = when {
        method == null -> "Sin configurar"
        else -> {
            val info = when (method) {
                AuthMethod.CODEX_OAUTH -> auth.codex?.email
                AuthMethod.CLAUDE_OAUTH -> auth.claude?.email
                AuthMethod.OPENAI_API_KEY -> auth.openAiKeyHint
                AuthMethod.ANTHROPIC_API_KEY -> auth.anthropicKeyHint
                AuthMethod.GOOGLE_OAUTH -> auth.google?.email
                AuthMethod.GEMINI_API_KEY -> auth.geminiKeyHint
            }
            listOfNotNull(method.shortLabel(), info).joinToString(" · ")
        }
    }
    val modelSummary = method?.let { m ->
        val id = settings.modelFor(m)
        val name = catalogs[m]?.firstOrNull { it.id == id }?.name ?: id
        "$name · razonamiento ${settings.reasoning.label.lowercase()}"
    } ?: "Elige primero una cuenta"
    val enabledTools = toolNames.count { settings.isToolEnabled(it) }
    val activeRoutines = routines.count { it.enabled }

    SettingsPage(title = "Ajustes", onBack = onBack) {
        sectionHeader("Agente")
        item {
            RootEntry(Icons.Outlined.AccountCircle, "Cuenta", accountSummary, Palette.Primary) { onOpen(Routes.ACCOUNT) }
        }
        item {
            RootEntry(Icons.Outlined.SmartToy, "Modelo", modelSummary, Palette.Primary) { onOpen(Routes.MODEL) }
        }
        item {
            RootEntry(Icons.Outlined.Build, "Herramientas", "$enabledTools de ${toolNames.size} activas", Palette.Primary) {
                onOpen(Routes.TOOLS)
            }
        }
        item {
            val secrets by remember(graph) { graph.secrets.items }.collectAsStateWithLifecycle()
            val summary = when (secrets.size) {
                0 -> "Ninguna guardada"
                1 -> "1 guardada"
                else -> "${secrets.size} guardadas"
            }
            RootEntry(Icons.Outlined.Key, "Claves y contraseñas", summary, Palette.Primary) { onOpen(Routes.SECRETS) }
        }

        sectionHeader("Teléfono")
        item {
            RootEntry(
                Icons.Outlined.Security,
                "Permisos",
                "${permissions.granted} de ${permissions.total} concedidos",
                Palette.Secondary,
            ) { onOpen(Routes.PERMISSIONS) }
        }
        item {
            RootEntry(
                Icons.Outlined.TouchApp,
                "Control del teléfono",
                "${settings.controlMode.label} · visión ${if (settings.visionEnabled) "activada" else "desactivada"}",
                Palette.Secondary,
            ) { onOpen(Routes.CONTROL) }
        }

        sectionHeader("Personal")
        item {
            RootEntry(
                Icons.Outlined.Face,
                "Personalización",
                settings.userName.takeIf { it.isNotBlank() }?.let { "Hola, $it · instrucciones y memoria" } ?: "Tu nombre, instrucciones y memoria",
                Palette.Tertiary,
            ) { onOpen(Routes.PERSONALIZATION) }
        }
        item {
            RootEntry(
                Icons.Outlined.Schedule,
                "Rutinas",
                when {
                    routines.isEmpty() -> "Tareas programadas"
                    activeRoutines == 1 -> "1 rutina activa"
                    else -> "$activeRoutines rutinas activas"
                },
                Palette.Tertiary,
            ) { onOpen(Routes.ROUTINES) }
        }
        item {
            RootEntry(
                Icons.Outlined.AutoStories,
                "Skills",
                "Instrucciones reutilizables para el agente · skills.sh",
                Palette.Tertiary,
            ) { onOpen(Routes.SKILLS) }
        }
        item {
            RootEntry(
                Icons.Outlined.EditNote,
                "Instrucciones del agente",
                "Ver y editar lo que el agente lee antes de responder",
                Palette.Tertiary,
            ) { onOpen(Routes.PROMPT) }
        }

        sectionHeader("Aplicación")
        item {
            RootEntry(
                Icons.Outlined.Palette,
                "Apariencia",
                when (settings.themeMode) {
                    ThemeMode.SYSTEM -> "Tema del sistema"
                    ThemeMode.LIGHT -> "Tema claro"
                    ThemeMode.DARK -> "Tema oscuro"
                } + if (settings.dynamicColor) " · color dinámico" else "",
                Palette.Neutral,
            ) { onOpen(Routes.APPEARANCE) }
        }
        // The glass panel only exists while Liquid Glass is the active style.
        if (settings.uiStyle == UiStyle.GLASS && GlassSupport.available) {
            item {
                RootEntry(
                    Icons.Outlined.BlurOn,
                    "Ajustes del cristal",
                    "Desenfoque, refracción y opacidad · en vivo",
                    Palette.Neutral,
                ) { onOpen(Routes.GLASS) }
            }
        }
        item {
            RootEntry(
                Icons.Outlined.Tune,
                "Avanzado",
                if (settings.mockServerUrl.isNotEmpty()) "Servidor simulado activo" else "Endpoints, desarrollo y datos",
                Palette.Neutral,
            ) { onOpen(Routes.ADVANCED) }
        }
        item {
            RootEntry(Icons.Outlined.Info, "Acerca de", "Agentr ${BuildConfig.VERSION_NAME}", Palette.Neutral) { onOpen(Routes.ABOUT) }
        }
    }
}

private enum class Palette { Primary, Secondary, Tertiary, Neutral }

@Composable
private fun RootEntry(icon: ImageVector, title: String, summary: String, palette: Palette, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val (container: Color, content: Color) = when (palette) {
        Palette.Primary -> scheme.primaryContainer to scheme.onPrimaryContainer
        Palette.Secondary -> scheme.secondaryContainer to scheme.onSecondaryContainer
        Palette.Tertiary -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        Palette.Neutral -> scheme.surfaceContainerHighest to scheme.onSurfaceVariant
    }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(summary, maxLines = 2) },
        leadingContent = { TonalIcon(icon, container, content) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

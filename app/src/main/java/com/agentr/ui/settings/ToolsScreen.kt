package com.agentr.ui.settings

import com.agentr.ui.glass.AppSwitch
import com.agentr.ui.glass.AppAlertDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Message
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PermMedia
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.QuestionAnswer
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolRisk

internal val ToolCategory.icon: ImageVector
    get() = when (this) {
        ToolCategory.SCREEN -> Icons.Outlined.TouchApp
        ToolCategory.APPS -> Icons.Outlined.Apps
        ToolCategory.COMMUNICATION -> Icons.AutoMirrored.Outlined.Message
        ToolCategory.FILES -> Icons.Outlined.Folder
        ToolCategory.SYSTEM -> Icons.Outlined.Settings
        ToolCategory.SHELL -> Icons.Outlined.Terminal
        ToolCategory.PRODUCTIVITY -> Icons.Outlined.Event
        ToolCategory.NOTIFICATIONS -> Icons.Outlined.Notifications
        ToolCategory.MEDIA -> Icons.Outlined.PermMedia
        ToolCategory.WEB -> Icons.Outlined.Language
        ToolCategory.MEMORY -> Icons.Outlined.Psychology
        ToolCategory.INTERACTION -> Icons.Outlined.QuestionAnswer
        ToolCategory.CONVERSATIONS -> Icons.Outlined.Forum
    }

@Composable
internal fun ToolsScreen(onBack: () -> Unit) {
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val groups = remember(graph) { graph.tools.all.groupBy { it.category }.toSortedMap(compareBy { it.ordinal }) }

    var confirmYolo by rememberSaveable { mutableStateOf(false) }

    SettingsPage(title = "Herramientas", onBack = onBack) {
        sectionHeader("Modo seguro")
        item(key = "safe_mode") {
            SettingsSwitch(
                icon = Icons.Outlined.VerifiedUser,
                title = "Modo seguro",
                summary = if (settings.safeMode) "Activado: el agente no lee contenido no fiable (web, mensajes, archivos ajenos, la pantalla); " +
                    "lo procesa un modelo aislado sin herramientas y todo lo que sale se revisa y se confirma. Más lento y caro."
                else "Protege contra prompt injection: aísla el contenido no fiable y confirma lo que sale del móvil",
                checked = settings.safeMode,
            ) { on -> graph.updateSettings { it.copy(safeMode = on) } }
        }
        if (settings.safeMode) {
            item(key = "safe_level") {
                val levels = listOf(
                    0 to "0 · Solo acciones: ninguna herramienta devuelve contenido",
                    1 to "1 · Acciones y preguntas de sí o no sobre el contenido",
                    2 to "2 · Cajas y modelo aislado (recomendado)",
                    3 to "3 · Abierto: el contenido llega al agente; toda salida se confirma",
                )
                Column {
                    levels.forEach { (level, label) ->
                        SettingsRadio(
                            title = label,
                            summary = null,
                            selected = settings.safeModeLevel == level,
                            icon = Icons.Outlined.VerifiedUser,
                        ) { graph.updateSettings { it.copy(safeModeLevel = level) } }
                    }
                }
            }
            item(key = "safe_plan") {
                SettingsSwitch(
                    icon = Icons.Outlined.VerifiedUser,
                    title = "Aprobar un plan antes de actuar",
                    summary = "El agente propone qué enviará y a dónde; lo apruebas una vez y no puede salirse de ahí",
                    checked = settings.safeModePlan,
                ) { on -> graph.updateSettings { it.copy(safeModePlan = on) } }
            }
            item(key = "safe_trusted") {
                var editing by rememberSaveable { mutableStateOf(false) }
                SettingsLink(
                    icon = Icons.Outlined.VerifiedUser,
                    title = "Destinos de confianza",
                    summary = settings.safeTrustedDestinations.joinToString(", ").ifBlank { "Ninguno: se confirma todo lo que sale tras leer contenido no fiable" },
                ) { editing = true }
                if (editing) ListEditDialog(
                    "Destinos de confianza",
                    "Uno por línea: números, correos, dominios (ejemplo.com) o paquetes. No piden confirmación.",
                    settings.safeTrustedDestinations,
                    onDone = { editing = false },
                ) { list -> graph.updateSettings { it.copy(safeTrustedDestinations = list) } }
            }
            item(key = "safe_sources") {
                var editing by rememberSaveable { mutableStateOf(false) }
                SettingsLink(
                    icon = Icons.Outlined.VerifiedUser,
                    title = "Fuentes internas",
                    summary = settings.safeTrustedSources.joinToString(", ").ifBlank { "Ninguna: todo el contenido leído se aísla" },
                ) { editing = true }
                if (editing) ListEditDialog(
                    "Fuentes internas",
                    "Una por línea: carpetas (/sdcard/Documents/mio) o dominios cuyo contenido es de confianza y llega al agente sin aislar.",
                    settings.safeTrustedSources,
                    onDone = { editing = false },
                ) { list -> graph.updateSettings { it.copy(safeTrustedSources = list) } }
            }
            item(key = "safe_model") {
                var editing by rememberSaveable { mutableStateOf(false) }
                SettingsLink(
                    icon = Icons.Outlined.VerifiedUser,
                    title = "Modelo del agente aislado",
                    summary = settings.safeQuarantineModel.ifBlank { "El mismo de la conversación" },
                ) { editing = true }
                if (editing) ListEditDialog(
                    "Modelo del agente aislado",
                    "Id del modelo (de tu cuenta actual), por ejemplo uno más pequeño y barato. Vacío = el de la conversación.",
                    listOf(settings.safeQuarantineModel).filter { it.isNotBlank() },
                    onDone = { editing = false },
                ) { list -> graph.updateSettings { it.copy(safeQuarantineModel = list.firstOrNull().orEmpty()) } }
            }
            item {
                InfoNote(
                    "Con el modo seguro, las confirmaciones muestran el destino y el texto real que se enviará, y se piden aunque el modo YOLO " +
                        "esté activado. Para tocar la pantalla, un modelo aislado elige el elemento y otro lo comprueba viendo solo ese elemento.",
                )
            }
        }
        sectionHeader("Seguridad")
        item(key = "yolo") {
            SettingsSwitch(
                icon = Icons.Outlined.Bolt,
                title = "Modo YOLO",
                summary = if (settings.yoloMode) "Activado: el agente nunca pide permiso, ni para acciones irreversibles"
                else "No pedir permiso nunca: el agente hace todo sin confirmar, incluidas acciones irreversibles",
                checked = settings.yoloMode,
            ) { on ->
                if (on) confirmYolo = true else graph.updateSettings { it.copy(yoloMode = false) }
            }
        }
        item(key = "confirm") {
            SettingsSwitch(
                icon = Icons.Outlined.VerifiedUser,
                title = "Confirmar acciones sensibles",
                summary = if (settings.yoloMode) "Sin efecto mientras el modo YOLO está activado"
                else "Pregunta antes de llamar, enviar mensajes, borrar archivos o ejecutar comandos",
                checked = settings.confirmSensitive && !settings.yoloMode,
                enabled = !settings.yoloMode,
            ) { on -> graph.updateSettings { it.copy(confirmSensitive = on) } }
        }
        if (settings.alwaysAllowedTools.isNotEmpty()) {
            sectionHeader("Permitidas siempre")
            items(settings.alwaysAllowedTools.sorted(), key = { "allowed_$it" }) { name ->
                val tool = remember(name) { graph.tools.byName(name) }
                ListItem(
                    headlineContent = { Text(tool?.title ?: name) },
                    supportingContent = { Text(name, fontFamily = FontFamily.Monospace) },
                    leadingContent = { SettingsIcon(tool?.category?.icon ?: Icons.Outlined.VerifiedUser) },
                    trailingContent = {
                        IconButton(onClick = { graph.updateSettings { it.copy(alwaysAllowedTools = it.alwaysAllowedTools - name) } }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Volver a preguntar")
                        }
                    },
                )
            }
            item {
                InfoNote("Estas herramientas sensibles se ejecutan sin pedir confirmación. Quítalas para que el agente vuelva a preguntar.")
            }
        }

        sectionHeader("Categorías")
        items(groups.entries.toList(), key = { "category_${it.key.name}" }) { (category, tools) ->
            CategoryCard(
                category = category,
                tools = tools,
                disabled = settings.disabledTools,
                onCategoryChange = { on ->
                    val names = tools.map { it.name }.toSet()
                    graph.updateSettings { it.copy(disabledTools = if (on) it.disabledTools - names else it.disabledTools + names) }
                },
                onToolChange = { name, on ->
                    graph.updateSettings { it.copy(disabledTools = if (on) it.disabledTools - name else it.disabledTools + name) }
                },
            )
        }
    }

    if (confirmYolo) {
        AppAlertDialog(
            onDismissRequest = { confirmYolo = false },
            icon = { Icon(Icons.Outlined.Bolt, contentDescription = null) },
            title = { Text("¿Activar el modo YOLO?") },
            text = {
                Text(
                    "El agente no volverá a pedirte permiso: podrá llamar, enviar mensajes, borrar archivos, " +
                        "desinstalar apps o ejecutar comandos sin confirmación. Úsalo solo si confías en lo que le pides."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmYolo = false
                    graph.updateSettings { it.copy(yoloMode = true) }
                    graph.agent.approveAllPending()
                }) { Text("Activar") }
            },
            dismissButton = { TextButton(onClick = { confirmYolo = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun CategoryCard(
    category: ToolCategory,
    tools: List<AgentTool>,
    disabled: Set<String>,
    onCategoryChange: (Boolean) -> Unit,
    onToolChange: (String, Boolean) -> Unit,
) {
    var expanded by rememberSaveable(category) { mutableStateOf(false) }
    val enabledCount = tools.count { it.name !in disabled }
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, label = "expand")
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(category.title) },
            supportingContent = { Text("${category.description}\n$enabledCount de ${tools.size} activas") },
            leadingContent = {
                TonalIcon(category.icon, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppSwitch(checked = enabledCount > 0, onCheckedChange = onCategoryChange)
                    Icon(
                        Icons.Outlined.ExpandMore,
                        contentDescription = if (expanded) "Contraer" else "Expandir",
                        modifier = Modifier.padding(start = 8.dp).rotate(rotation),
                    )
                }
            },
            modifier = Modifier.clickable { expanded = !expanded },
        )
        AnimatedVisibility(expanded) {
            Column {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                tools.forEach { tool ->
                    val on = tool.name !in disabled
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(tool.title, modifier = Modifier.weight(1f, fill = false))
                                if (tool.risk == ToolRisk.SENSITIVE) SensitiveBadge()
                            }
                        },
                        supportingContent = { Text(tool.name, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) },
                        trailingContent = { AppSwitch(checked = on, onCheckedChange = null) },
                        modifier = Modifier.toggleable(value = on, role = Role.Switch) { onToolChange(tool.name, it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SensitiveBadge() {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Text("sensible", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

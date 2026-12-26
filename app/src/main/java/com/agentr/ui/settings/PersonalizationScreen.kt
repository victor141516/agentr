package com.agentr.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Mic
import com.agentr.core.settings.VoiceEngine
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.core.model.MemoryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp

private fun VoiceEngine.explanation(signedIn: Boolean): String = when (this) {
    VoiceEngine.SYSTEM -> "Reconocimiento de voz del teléfono (Google u otro). Muestra el texto mientras hablas."
    VoiceEngine.CLAUDE -> if (signedIn) "Transcribe con tu cuenta de Claude (como el dictado de Claude Code): el texto aparece palabra a palabra mientras hablas."
    else "Requiere iniciar sesión con tu cuenta de Claude en Ajustes › Cuenta."
    VoiceEngine.CODEX -> if (signedIn) "Transcribe con tu cuenta de ChatGPT (como el dictado de Codex): el texto aparece frase a frase, en cada pausa."
    else "Requiere iniciar sesión con tu cuenta de ChatGPT en Ajustes › Cuenta."
    VoiceEngine.GEMINI -> if (signedIn) "Transcribe con Gemini (tu cuenta de Google o tu clave de API): envía cada frase como audio y el texto aparece frase a frase, en cada pausa."
    else "Requiere iniciar sesión con Google o añadir una clave de API de Gemini en Ajustes › Cuenta."
}

@Composable
internal fun PersonalizationScreen(onBack: () -> Unit, onOpenMemory: () -> Unit) {
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val memories by remember(graph) { graph.memory.items }.collectAsStateWithLifecycle()
    val auth by graph.auth.state.collectAsStateWithLifecycle()

    SettingsPage(title = "Personalización", onBack = onBack) {
        sectionHeader("Sobre ti")
        item(key = "name") {
            SettingsTextField(
                icon = Icons.Outlined.Badge,
                title = "Tu nombre",
                value = settings.userName,
                emptySummary = "Cómo quieres que te llame el agente",
                placeholder = "Nombre",
            ) { name -> graph.updateSettings { it.copy(userName = name) } }
        }
        item(key = "instructions") {
            SettingsTextField(
                icon = Icons.AutoMirrored.Outlined.Notes,
                title = "Instrucciones personalizadas",
                value = settings.customInstructions,
                emptySummary = "Preferencias que el agente tendrá siempre en cuenta",
                dialogDescription = "Por ejemplo: «Responde de forma breve», «Mi idioma es el español», «Usa WhatsApp para mensajes».",
                singleLine = false,
            ) { text -> graph.updateSettings { it.copy(customInstructions = text) } }
        }

        sectionHeader("Memoria")
        item(key = "memory_enabled") {
            SettingsSwitch(
                icon = Icons.Outlined.Psychology,
                title = "Memoria",
                summary = "El agente puede recordar datos entre conversaciones",
                checked = settings.memoryEnabled,
            ) { on -> graph.updateSettings { it.copy(memoryEnabled = on) } }
        }
        item(key = "memory_link") {
            SettingsLink(
                icon = Icons.Outlined.Lightbulb,
                title = "Recuerdos guardados",
                summary = when (memories.size) {
                    0 -> "Ninguno todavía"
                    1 -> "1 recuerdo"
                    else -> "${memories.size} recuerdos"
                },
                onClick = onOpenMemory,
            )
        }

        sectionHeader("Dictado por voz")
        VoiceEngine.entries.forEach { engine ->
            val signedIn = when (engine) {
                VoiceEngine.SYSTEM -> true
                VoiceEngine.CLAUDE -> auth.claude != null
                VoiceEngine.CODEX -> auth.codex != null
                VoiceEngine.GEMINI -> auth.google != null || auth.geminiKeyHint != null
            }
            item(key = "voice_${engine.name}") {
                SettingsRadio(
                    title = engine.label,
                    summary = engine.explanation(signedIn),
                    selected = settings.voiceEngine == engine,
                    enabled = signedIn || settings.voiceEngine == engine,
                    icon = if (engine == VoiceEngine.SYSTEM) Icons.Outlined.Mic else Icons.Outlined.Cloud,
                ) { graph.updateSettings { it.copy(voiceEngine = engine) } }
            }
        }

        conversationModeSection(graph, settings)
        readAloudSection(graph, settings)
    }
}

@Composable
internal fun MemoryScreen(onBack: () -> Unit) {
    val graph = rememberGraph()
    val memories by remember(graph) { graph.memory.items }.collectAsStateWithLifecycle()
    var adding by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    fun io(block: () -> Unit) {
        graph.scope.launch(Dispatchers.IO) { block() }
    }

    SettingsPage(
        title = "Memoria",
        onBack = onBack,
        actions = {
            if (memories.isNotEmpty()) {
                IconButton(onClick = { confirmClear = true }) {
                    Icon(Icons.Outlined.DeleteSweep, contentDescription = "Borrar todo")
                }
            }
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                text = { Text("Añadir") },
            )
        },
        bottomPadding = PaddingValues(bottom = 96.dp),
    ) {
        if (memories.isEmpty()) {
            item {
                EmptyState(
                    icon = Icons.Outlined.Lightbulb,
                    title = "Sin recuerdos",
                    text = "Pide al agente que recuerde algo («recuerda que soy alérgico al marisco») o añádelo aquí.",
                )
            }
        }
        items(memories.asReversed(), key = { it.id }) { entry ->
            MemoryRow(
                entry = entry,
                onEdit = { editingId = entry.id },
                onDelete = { io { graph.memory.remove(entry.id) } },
            )
        }
    }

    if (adding) {
        TextInputDialog(
            title = "Nuevo recuerdo",
            initial = "",
            placeholder = "Algo que el agente deba recordar",
            singleLine = false,
            allowEmpty = false,
            confirmLabel = "Añadir",
            onDismiss = { adding = false },
            onConfirm = { text ->
                adding = false
                io { graph.memory.add(text) }
            },
        )
    }
    editingId?.let { id -> memories.firstOrNull { it.id == id } }?.let { entry ->
        TextInputDialog(
            title = "Editar recuerdo",
            initial = entry.text,
            singleLine = false,
            allowEmpty = false,
            onDismiss = { editingId = null },
            onConfirm = { text ->
                editingId = null
                io { graph.memory.edit(entry.id, text) }
            },
        )
    }
    if (confirmClear) {
        ConfirmDialog(
            title = "Borrar todos los recuerdos",
            text = "El agente olvidará todo lo que ha guardado. Esta acción no se puede deshacer.",
            confirmLabel = "Borrar todo",
            onDismiss = { confirmClear = false },
        ) { io { graph.memory.clear() } }
    }
}

@Composable
private fun MemoryRow(entry: MemoryEntry, onEdit: () -> Unit, onDelete: () -> Unit) {
    ListItem(
        headlineContent = { Text(entry.text) },
        supportingContent = { Text(formatDateTime(entry.createdAt)) },
        leadingContent = { SettingsIcon(Icons.Outlined.Lightbulb) },
        trailingContent = {
            Row {
                IconButton(onClick = onEdit) { Icon(Icons.Outlined.Edit, contentDescription = "Editar") }
                IconButton(onClick = onDelete) { Icon(Icons.Outlined.DeleteOutline, contentDescription = "Eliminar") }
            }
        },
    )
}

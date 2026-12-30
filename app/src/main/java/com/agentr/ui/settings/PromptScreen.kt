package com.agentr.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.agentr.agent.PromptTemplates
import com.agentr.ui.glass.AppAlertDialog

/** What each instruction file is for, in Spanish, for the list. */
private val DESCRIPTIONS = mapOf(
    "system" to "Esquema: el orden de las secciones y qué se incluye en cada caso",
    "identity" to "Quién es Agentr, fecha, móvil y tu nombre",
    "work" to "Cómo elegir la forma de hacer las cosas",
    "screen" to "Control de la pantalla",
    "virtual_screen" to "Pantalla virtual",
    "yolo" to "Sin confirmaciones (modo YOLO)",
    "approvals" to "Cuándo pedir confirmación",
    "ask_user" to "Preguntas con botones",
    "secrets" to "Claves y contraseñas: pedirlas y usarlas sin verlas",
    "rules" to "Reglas generales: permisos, no inventar, idioma",
    "memory" to "Memoria",
    "working_directory" to "Directorio de trabajo",
    "project_instructions" to "Cabecera del AGENTS.md del proyecto",
    "skills" to "Skills",
    "side_chat" to "Conversación paralela (BTW): aviso añadido a cada mensaje",
    "side_delivery" to "Conversación paralela: cómo se entrega al agente principal",
    "voice" to "Modo conversación",
    "voice_car" to "Modo conversación en el coche",
    "voice_reminder" to "Recordatorio añadido a cada mensaje de voz",
)

/** The agent's instruction files: read, edit and restore. Changes apply from the agent's next step. */
@Composable
internal fun PromptScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val names = remember { PromptTemplates.names(context).sortedBy { if (it == "system") "" else it } }
    var editing by remember { mutableStateOf<String?>(null) }

    SettingsPage(title = "Instrucciones del agente", onBack = onBack) {
        item(key = "intro") {
            InfoNote(
                "Lo que el agente lee antes de cada respuesta. «system» es el esquema y los demás son los textos que incluye. " +
                    "Los cambios se guardan solo en Agentr y se aplican desde el siguiente paso del agente; «Restablecer» " +
                    "vuelve al texto original.",
                icon = Icons.Outlined.Description,
            )
        }
        names.forEach { name ->
            item(key = "$name-$version") {
                val changed = PromptTemplates.isOverridden(context, name)
                SettingsLink(
                    icon = Icons.Outlined.EditNote,
                    title = name + if (changed) " · modificado" else "",
                    summary = DESCRIPTIONS[name] ?: "",
                ) { editing = name }
            }
        }
    }

    editing?.let { name ->
        var text by remember(name) { mutableStateOf(PromptTemplates.read(context, name)) }
        LaunchedEffect(name) { text = PromptTemplates.read(context, name) }
        val changed = PromptTemplates.isOverridden(context, name)
        AppAlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(name) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(DESCRIPTIONS[name].orEmpty(), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 320.dp),
                    )
                    if (changed) {
                        TextButton(onClick = {
                            PromptTemplates.reset(context, name)
                            version++
                            editing = null
                        }) { Text("Restablecer el texto original") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (text == PromptTemplates.default(context, name)) PromptTemplates.reset(context, name)
                    else PromptTemplates.save(context, name, text)
                    version++
                    editing = null
                }) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancelar") } },
        )
    }
}

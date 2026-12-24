package com.agentr.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.secrets.SecretText
import com.agentr.ui.glass.AppAlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** The user's saved secrets: names only (a value is never shown again), to add, replace and delete them. */
@Composable
internal fun SecretsScreen(onBack: () -> Unit) {
    val graph = rememberGraph()
    val secrets by remember(graph) { graph.secrets.items }.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }

    SettingsPage(
        title = "Claves y contraseñas",
        onBack = onBack,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                text = { Text("Añadir") },
            )
        },
        bottomPadding = PaddingValues(bottom = 96.dp),
    ) {
        if (secrets.isEmpty()) {
            item {
                EmptyState(
                    icon = Icons.Outlined.Key,
                    title = "Sin claves",
                    text = "El agente te las pide cuando las necesita, o puedes añadirlas aquí. Se guardan cifradas; el agente las usa por su nombre, sin ver el valor.",
                )
            }
        }
        items(secrets.sortedBy { it.name }, key = { it.name }) { s ->
            ListItem(
                headlineContent = { Text(s.name) },
                supportingContent = {
                    Text(
                        listOfNotNull(
                            s.purpose.ifBlank { null },
                            formatDateTime(s.createdAt),
                            if (s.hidden) null else "Muy corta: no se puede ocultar en los resultados",
                        ).joinToString(" · "),
                    )
                },
                leadingContent = { SettingsIcon(Icons.Outlined.Key) },
                trailingContent = {
                    IconButton(onClick = { deleting = s.name }) { Icon(Icons.Outlined.DeleteOutline, contentDescription = "Eliminar ${s.name}") }
                },
            )
        }
    }

    if (adding) SecretDialog(
        exists = { name -> secrets.any { it.name == name } },
        reserved = graph.secrets::isReserved,
        onDismiss = { adding = false },
    ) { name, value, purpose ->
        adding = false
        graph.scope.launch(Dispatchers.IO) { graph.secrets.put(name, value, purpose) }
    }
    deleting?.let { name ->
        ConfirmDialog(
            title = "Eliminar $name",
            text = "El agente ya no podrá usarla, y su valor dejará de ocultarse en los resultados. Esta acción no se puede deshacer.",
            confirmLabel = "Eliminar",
            onDismiss = { deleting = null },
        ) { graph.scope.launch(Dispatchers.IO) { graph.secrets.remove(name) } }
    }
}

@Composable
private fun SecretDialog(
    exists: (String) -> Boolean,
    reserved: (String) -> Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, value: String, purpose: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var value by remember { mutableStateOf("") }
    var purpose by remember { mutableStateOf("") }
    val valid = SecretText.validName(name) && !reserved(name)
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nueva clave") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { t -> name = t.uppercase().map { if (it in 'A'..'Z' || it in '0'..'9') it else '_' }.joinToString("").take(40) },
                    label = { Text("Nombre") },
                    placeholder = { Text("OPENAI_API_KEY") },
                    singleLine = true,
                    isError = name.isNotEmpty() && !valid,
                    supportingText = when {
                        reserved(name) -> { { Text("Este nombre lo usa Agentr") } }
                        name.isNotEmpty() && !valid -> { { Text("Al menos 2 caracteres, empezando por una letra") } }
                        exists(name) -> { { Text("Ya existe: se sustituirá") } }
                        else -> null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text("Clave") },
                    maxLines = 4,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = purpose,
                    onValueChange = { purpose = it },
                    label = { Text("Para qué es (lo ve el agente)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name, value.trim(), purpose) }, enabled = valid && value.isNotBlank()) { Text("Guardar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

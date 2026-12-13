package com.agentr.ui.chat

import com.agentr.ui.glass.AppModalBottomSheet
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentr.core.settings.AppSettings
import com.agentr.core.settings.AuthMethod
import com.agentr.core.settings.ReasoningLevel
import com.agentr.llm.ModelInfo
import kotlinx.coroutines.launch

/** Reasoning level actually applied for [model]: the user's choice when supported, else the model default. */
fun effectiveReasoning(settings: AppSettings, model: ModelInfo?, levels: List<ReasoningLevel>): ReasoningLevel? = when {
    levels.isEmpty() -> null
    settings.reasoning in levels -> settings.reasoning
    else -> model?.defaultReasoning ?: levels.first()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ModelSheet(
    settings: AppSettings,
    method: AuthMethod?,
    models: List<ModelInfo>,
    reasoningLevels: List<ReasoningLevel>,
    onSelectModel: (AuthMethod, ModelInfo) -> Unit,
    onSelectReasoning: (ReasoningLevel) -> Unit,
    onRefresh: suspend (AuthMethod) -> Result<List<ModelInfo>>,
    onConnectAccount: () -> Unit,
    onMoreSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var refreshError by remember { mutableStateOf<String?>(null) }

    AppModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        ) {
            if (method == null) {
                Column(
                    Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Modelo", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "Conecta una cuenta de ChatGPT, de Claude o una clave de API para elegir modelo.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onConnectAccount) {
                        Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Conectar cuenta")
                    }
                }
                return@Column
            }

            val selectedId = settings.modelFor(method)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 24.dp, end = 12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Modelo", style = MaterialTheme.typography.titleLarge)
                    Text(method.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (refreshing) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        IconButton(onClick = {
                            refreshing = true
                            refreshError = null
                            scope.launch {
                                onRefresh(method).onFailure {
                                    refreshError = it.message ?: "No se pudo actualizar la lista de modelos"
                                }
                                refreshing = false
                            }
                        }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Actualizar lista de modelos")
                        }
                    }
                }
            }
            refreshError?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(models, key = { it.id }) { model ->
                    val selected = model.id == selectedId
                    ListItem(
                        headlineContent = { Text(model.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text(
                                model.description?.takeIf { it.isNotBlank() } ?: model.id,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingContent = { RadioButton(selected = selected, onClick = null) },
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier
                            .padding(horizontal = 8.dp)
                            .selectable(selected = selected, role = Role.RadioButton) { onSelectModel(method, model) },
                    )
                }
                if (models.none { it.id == selectedId }) {
                    item(key = "custom") {
                        ListItem(
                            headlineContent = { Text(selectedId) },
                            supportingContent = { Text("Modelo personalizado") },
                            leadingContent = { RadioButton(selected = true, onClick = null) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
                }
            }

            if (reasoningLevels.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
                Text(
                    "Razonamiento",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
                val current = effectiveReasoning(settings, models.firstOrNull { it.id == selectedId }, reasoningLevels)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                ) {
                    reasoningLevels.forEach { level ->
                        val selected = level == current
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectReasoning(level) },
                            label = { Text(level.label) },
                            leadingIcon = if (selected) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                            } else null,
                        )
                    }
                }
            }

            TextButton(
                onClick = onMoreSettings,
                modifier = Modifier.padding(horizontal = 12.dp),
            ) {
                Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Más ajustes")
            }
        }
    }
}

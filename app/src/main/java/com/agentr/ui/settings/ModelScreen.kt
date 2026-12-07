package com.agentr.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.automirrored.outlined.ShortText
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.DataUsage
import com.agentr.ui.components.formatTokens
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.core.settings.ReasoningLevel
import kotlinx.coroutines.launch

private val MAX_TOKENS_RANGE = 256..200_000

@Composable
internal fun ModelScreen(onBack: () -> Unit, onOpenAccount: () -> Unit) {
    val graph = rememberGraph()
    val settings = graph.collectSettings()
    val catalogs by remember(graph) { graph.models.catalogs }.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    val method = settings.authMethod

    SettingsPage(
        title = "Modelo",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (method != null) {
                IconButton(
                    enabled = !refreshing,
                    onClick = {
                        refreshing = true
                        scope.launch {
                            val result = graph.models.refresh(method)
                            refreshing = false
                            snackbar.showSnackbar(
                                result.fold(
                                    { "${it.size} modelos disponibles" },
                                    { "No se pudo actualizar la lista: ${it.userMessage()}" },
                                ),
                            )
                        }
                    },
                ) {
                    if (refreshing) CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                    else Icon(Icons.Outlined.Refresh, contentDescription = "Actualizar modelos")
                }
            }
        },
    ) {
        if (method == null) {
            item {
                EmptyState(
                    icon = Icons.Outlined.AccountCircle,
                    title = "Sin cuenta activa",
                    text = "Conecta una cuenta o una clave de API para elegir el modelo.",
                )
            }
            item {
                Button(onClick = onOpenAccount, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Text("Configurar cuenta")
                }
            }
            return@SettingsPage
        }

        val selected = settings.modelFor(method)
        val models = (catalogs[method] ?: graph.models.models(method)).distinctBy { it.id }
        val known = models.any { it.id == selected }

        item {
            SettingsLink(
                icon = Icons.Outlined.AccountCircle,
                title = "Cuenta en uso",
                summary = method.label,
                onClick = onOpenAccount,
            )
        }

        sectionHeader("Modelos")
        items(models, key = { "model_${it.id}" }) { model ->
            SettingsRadio(
                title = model.name,
                summary = listOfNotNull(model.id.takeIf { it != model.name }, model.description).joinToString(" · ").ifEmpty { null },
                selected = model.id == selected,
            ) {
                graph.updateSettings { it.copy(models = it.models + (method to model.id)) }
            }
        }
        item(key = "custom_model") {
            SettingsTextField(
                icon = Icons.Outlined.Edit,
                title = "Modelo personalizado",
                value = if (known) "" else selected,
                emptySummary = "Escribe el identificador de un modelo que no está en la lista",
                dialogDescription = "Identificador exacto que acepta la API, por ejemplo «gpt-5.2-codex» o «claude-opus-4-5».",
                placeholder = selected,
                validate = { if (it.any(Char::isWhitespace)) "El identificador no puede contener espacios" else null },
            ) { id ->
                graph.updateSettings {
                    it.copy(models = if (id.isEmpty()) it.models - method else it.models + (method to id))
                }
            }
        }

        val levels = graph.models.reasoningLevels(method, selected).ifEmpty { ReasoningLevel.entries }
        sectionHeader("Razonamiento")
        items(levels, key = { "reasoning_${it.name}" }) { level ->
            SettingsRadio(
                title = level.label,
                selected = settings.reasoning == level,
                icon = if (level == ReasoningLevel.OFF) null else Icons.Outlined.Psychology,
            ) {
                graph.updateSettings { it.copy(reasoning = level) }
            }
        }
        item {
            InfoNote("Más razonamiento mejora las tareas complejas a cambio de respuestas más lentas y más tokens.")
        }

        sectionHeader("Límites")
        item(key = "max_tokens") {
            SettingsTextField(
                icon = Icons.AutoMirrored.Outlined.ShortText,
                title = "Tokens máximos de salida",
                value = settings.maxOutputTokens.toString(),
                emptySummary = "",
                dialogDescription = "Longitud máxima de cada respuesta del modelo, incluido el razonamiento " +
                    "(${MAX_TOKENS_RANGE.first}–${MAX_TOKENS_RANGE.last}).",
                keyboardType = KeyboardType.Number,
                validate = { if (it.parseIntIn(MAX_TOKENS_RANGE) == null) "Introduce un número entre ${MAX_TOKENS_RANGE.first} y ${MAX_TOKENS_RANGE.last}" else null },
            ) { value ->
                value.parseIntIn(MAX_TOKENS_RANGE)?.let { tokens -> graph.updateSettings { it.copy(maxOutputTokens = tokens) } }
            }
        }
        item(key = "max_steps") {
            SettingsSlider(
                icon = Icons.Outlined.Repeat,
                title = "Pasos máximos por mensaje",
                value = settings.maxSteps,
                range = 5..200,
                step = 5,
            ) { steps -> graph.updateSettings { it.copy(maxSteps = steps) } }
        }
        item {
            InfoNote("Cada paso es una llamada al modelo. Las tareas que manejan la pantalla suelen necesitar muchos pasos.", icon = Icons.Outlined.SmartToy)
        }

        sectionHeader("Contexto")
        item(key = "auto_compact") {
            SettingsSwitch(
                icon = Icons.Outlined.Compress,
                title = "Compactar contexto automáticamente",
                summary = "Ventana de ${formatTokens(graph.models.contextWindow(method, selected).toLong())} tokens",
                checked = settings.autoCompact,
            ) { on -> graph.updateSettings { it.copy(autoCompact = on) } }
        }
        item(key = "compact_threshold") {
            SettingsSlider(
                icon = Icons.Outlined.DataUsage,
                title = "Umbral de compactación",
                value = settings.compactThresholdPercent,
                range = 50..95,
                step = 5,
                label = { "$it %" },
            ) { percent -> graph.updateSettings { it.copy(compactThresholdPercent = percent) } }
        }
        item {
            InfoNote(
                "Al superar el umbral, Agentr acorta los resultados antiguos de las herramientas y, si no basta, resume " +
                    "la parte antigua de la conversación. Siempre verás el historial completo.",
            )
        }
    }
}

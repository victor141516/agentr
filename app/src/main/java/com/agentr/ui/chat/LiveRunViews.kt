package com.agentr.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentr.agent.ApprovalRequest
import com.agentr.agent.QuestionRequest
import com.agentr.agent.LiveRun
import com.agentr.agent.RunPhase
import com.agentr.ui.components.Markdown
import com.agentr.ui.components.categoryIcon
import com.agentr.ui.components.formatElapsed
import kotlinx.coroutines.delay

/** The in-progress part of a turn: streamed reasoning and text, a pending approval and the animated status line. */
@Composable
fun LiveRunBlock(
    run: LiveRun,
    showHeader: Boolean,
    showReasoning: Boolean,
    haptics: Boolean,
    onApproval: (approved: Boolean, always: Boolean) -> Unit,
    onAnswer: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = modifier.fillMaxWidth().animateContentSize()) {
        if (showHeader) AssistantHeader(model = null)
        if (showReasoning && run.draftReasoning.isNotBlank()) {
            Text(
                text = run.draftReasoning.trim().takeLast(400),
                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (run.draftText.isNotBlank()) {
            // Safe mode: values of the boxes the text points to, for the user's eyes only.
            val graph = com.agentr.ui.settings.rememberGraph()
            Markdown(com.agentr.safety.SafePolicy.renderSlots(run.draftText, marked = true) { id ->
                graph.safety.boxes.content(run.conversationId, id)
            })
        }
        run.pendingApproval?.let { request ->
            ApprovalCard(request, haptics, onApproval)
        }
        run.pendingQuestion?.let { request ->
            QuestionCard(request, haptics, onAnswer)
        }
        run.pendingSecret?.let { request ->
            val graph = com.agentr.ui.settings.rememberGraph()
            SecretCard(request, haptics) { value -> graph.agent.answerSecret(run.conversationId, value) }
        }
        RunStatusLine(run)
    }
}

@Composable
private fun RunStatusLine(run: LiveRun) {
    val icon: ImageVector = when (run.phase) {
        RunPhase.THINKING -> Icons.Rounded.Psychology
        RunPhase.WRITING -> Icons.Rounded.EditNote
        RunPhase.TOOL -> categoryIcon(run.activeTool?.let { rememberToolDisplay(it, "{}").category })
        RunPhase.WAITING_APPROVAL -> Icons.Rounded.Gavel
        RunPhase.WAITING_ANSWER -> Icons.Rounded.QuestionAnswer
        RunPhase.COMPACTING -> Icons.Rounded.Compress
    }
    StatusLine(icon, run.status, run.startedAt, if (run.step > 0) "paso ${run.step}" else null)
}

/**
 * One-line live status: pulsing icon, text and elapsed time (plus an optional suffix). Used for the agent's
 * current step and for work still running in the background.
 */
@Composable
fun StatusLine(icon: ImageVector, status: String, startedAt: Long, suffix: String? = null, modifier: Modifier = Modifier) {
    val elapsed by produceState(System.currentTimeMillis() - startedAt, startedAt) {
        while (true) {
            value = System.currentTimeMillis() - startedAt
            delay(1000)
        }
    }
    val transition = rememberInfiniteTransition(label = "status")
    val pulse by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pulse",
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .heightIn(min = 32.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer {
                        alpha = pulse
                        scaleX = 0.9f + 0.1f * pulse
                        scaleY = 0.9f + 0.1f * pulse
                    },
            )
        }
        Spacer(Modifier.width(8.dp))
        AnimatedContent(
            targetState = status,
            transitionSpec = {
                (fadeIn(tween(220)) + slideInVertically { it / 2 }) togetherWith (fadeOut(tween(120)) + slideOutVertically { -it / 2 })
            },
            label = "statusText",
            modifier = Modifier.weight(1f, fill = false),
        ) { status ->
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = buildString {
                append(formatElapsed(elapsed))
                if (suffix != null) append(" · ").append(suffix)
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApprovalCard(request: ApprovalRequest, haptics: Boolean, onApproval: (approved: Boolean, always: Boolean) -> Unit) {
    val feedback = LocalHapticFeedback.current
    LaunchedEffect(request.id) {
        if (haptics) feedback.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    var showArgs by rememberSaveable(request.id) { mutableStateOf(false) }
    fun respond(approved: Boolean, always: Boolean) {
        if (haptics) feedback.performHapticFeedback(if (approved) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
        onApproval(approved, always)
    }
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Shield, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("¿Permitir esta acción?", style = MaterialTheme.typography.titleMedium)
            }
            val safe = request.safe
            if (safe != null) {
                // Safe mode: what code built from the boxes, never a model's summary.
                Text(request.toolTitle, style = MaterialTheme.typography.labelLarge)
                if (safe.destination.isNotBlank()) Text("Destino: ${safe.destination}", style = MaterialTheme.typography.bodyMedium)
                if (safe.taints) Text(
                    "Si lo permites, esta conversación quedará contaminada y todas las acciones siguientes del agente te pedirán confirmación.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                safe.warnings.filter { !safe.taints || it != com.agentr.safety.SafeRuntime.TAINT_WARNING }
                    .forEach { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                Text(if (safe.dirtyContent) "Contenido real (en amarillo: no fiable):" else "Contenido real:", style = MaterialTheme.typography.labelMedium)
                SafeContentBox(safe.content, dirty = safe.dirtyContent)
                Text("Origen: ${safe.provenance}", style = MaterialTheme.typography.bodySmall)
            } else {
                Text(request.toolTitle, style = MaterialTheme.typography.labelLarge)
                if (request.summary.isNotBlank() && request.summary != request.toolTitle) {
                    Text(request.summary, style = MaterialTheme.typography.bodyMedium)
                }
                TextButton(onClick = { showArgs = !showArgs }) {
                    Text(if (showArgs) "Ocultar detalles" else "Ver detalles")
                }
                AnimatedVisibility(showArgs) {
                    MonoBox(com.agentr.ui.components.prettyJson(request.argumentsJson))
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (safe == null) TextButton(onClick = { respond(approved = true, always = true) }) { Text("Permitir siempre") }
                OutlinedButton(onClick = { respond(approved = false, always = false) }) { Text("Denegar") }
                Button(onClick = { respond(approved = true, always = false) }) { Text("Permitir") }
            }
        }
    }
}

/**
 * A `request_secret` field: what is typed goes to the encrypted store, not to the chat (null = the user declines; empty,
 * only when one is saved with that name = delete it).
 */
@Composable
private fun SecretCard(request: com.agentr.agent.SecretRequest, haptics: Boolean, onValue: (String?) -> Unit) {
    val feedback = LocalHapticFeedback.current
    LaunchedEffect(request.id) {
        if (haptics) feedback.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    // Not rememberSaveable: the value must not end up in the activity's saved state.
    var value by androidx.compose.runtime.remember(request.id) { mutableStateOf("") }
    val short = value.isNotBlank() && value.trim().length < com.agentr.secrets.SecretText.MIN_HIDDEN
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("El agente necesita ${request.name}", style = MaterialTheme.typography.titleMedium)
            }
            if (request.purpose.isNotBlank()) Text(request.purpose, style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Clave") },
                // Several lines allowed: private keys have them.
                maxLines = 4,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password, autoCorrectEnabled = false),
                supportingText = {
                    Text(
                        if (short) "Es muy corta: si aparece en un resultado, el agente la verá."
                        else if (request.exists) "Ya hay una guardada con este nombre: la nueva la sustituye. Si dejas el campo vacío, se borra."
                        else "Se guarda cifrada en el móvil. Ni el agente ni el proveedor de IA la reciben, solo su nombre.",
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = { onValue(null) }) { Text(if (request.exists) "Dejar la actual" else "No darla") }
                Button(
                    onClick = {
                        if (haptics) feedback.performHapticFeedback(HapticFeedbackType.Confirm)
                        onValue(value)
                    },
                    enabled = value.isNotBlank() || request.exists,
                ) { Text(if (!request.exists) "Guardar" else if (value.isBlank()) "Borrar la guardada" else "Sustituir") }
            }
        }
    }
}

/** An `ask_user` question: every option is a button; optionally a field for a different answer. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionCard(request: QuestionRequest, haptics: Boolean, onAnswer: (String) -> Unit) {
    val feedback = LocalHapticFeedback.current
    LaunchedEffect(request.id) {
        if (haptics) feedback.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    var other by rememberSaveable(request.id) { mutableStateOf("") }
    fun answer(text: String) {
        if (text.isBlank()) return
        if (haptics) feedback.performHapticFeedback(HapticFeedbackType.Confirm)
        onAnswer(text)
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    Icons.Rounded.QuestionAnswer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 2.dp).size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(request.question, style = MaterialTheme.typography.titleMedium)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                request.options.forEach { option ->
                    FilledTonalButton(onClick = { answer(option) }) { Text(option) }
                }
            }
            if (request.allowOther) {
                OutlinedTextField(
                    value = other,
                    onValueChange = { other = it },
                    placeholder = { Text("Otra respuesta") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { answer(other) }),
                    trailingIcon = {
                        IconButton(onClick = { answer(other) }, enabled = other.isNotBlank()) {
                            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Responder")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

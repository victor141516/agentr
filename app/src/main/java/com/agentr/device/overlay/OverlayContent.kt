package com.agentr.device.overlay

import android.view.MotionEvent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentr.agent.RunPhase
import com.agentr.graph
import com.agentr.ui.components.categoryIcon
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.runtime.collectAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.draw.rotate
import androidx.compose.material.icons.outlined.Info
import kotlinx.coroutines.delay

private const val CALLOUT_MS = 4_500L
/** Extra time to read a message, per character. */
private const val READING_MS = 35L
private const val MAX_CALLOUT_MS = 15_000L

/** The bubble alone, always the same size, in its own window (so the callout can never resize it). */
@Composable
internal fun BubbleWindow() {
    val ui = AgentOverlay.ui.value ?: return
    Box(Modifier.padding(AgentOverlay.WINDOW_PADDING_DP.dp).size(AgentOverlay.BUBBLE_DP.dp)) {
        Bubble(ui)
    }
}

/**
 * The callout, in its own window anchored to the left of the bubble and top-aligned with it. Nothing shows here unless
 * the user turned the bubble's messages on. Questions and approvals stay; the rest (messages, steps, done…) for a while.
 * It only fades: animating its size would resize the window frame by frame, narrow and tall at first.
 */
@Composable
internal fun CalloutWindow() {
    val ui = AgentOverlay.ui.value ?: return
    val dragging = AgentOverlay.dragging.value
    val dockRight = AgentOverlay.dockRight.value
    val run = ui.run
    val approval = run?.pendingApproval
    val question = run?.pendingQuestion
    val waiting = approval != null || question != null || run?.pendingSecret != null

    var calloutVisible by remember { mutableStateOf(false) }
    LaunchedEffect(
        run?.startedAt, ui.message?.id, ui.step, approval?.id, question?.id, run?.pendingSecret?.id,
        ui.outcome, ui.queued.size, AgentOverlay.calloutRequest.intValue,
    ) {
        calloutVisible = true
        if (!waiting) {
            delay((CALLOUT_MS + (ui.message?.text?.length ?: 0) * READING_MS).coerceAtMost(MAX_CALLOUT_MS))
            calloutVisible = false
        }
    }
    val visible = !dragging && calloutVisible && AgentOverlay.showMessages.value

    // Fixed minimum height = the bubble's, so a one-line callout is centred on it and taller ones grow downwards.
    Box(
        contentAlignment = if (dockRight) Alignment.CenterEnd else Alignment.CenterStart,
        modifier = Modifier.padding(vertical = AgentOverlay.WINDOW_PADDING_DP.dp).heightIn(min = AgentOverlay.BUBBLE_DP.dp),
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = if (dragging) ExitTransition.None else fadeOut(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!dockRight) Spacer(Modifier.width(8.dp))
                Callout(ui)
                if (dockRight) Spacer(Modifier.width(8.dp))
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Bubble(ui: BubbleUi) {
    val context = LocalContext.current
    val run = ui.run
    val working = run != null
    val colors = MaterialTheme.colorScheme
    val waiting = run?.pendingApproval != null || run?.pendingQuestion != null || run?.pendingSecret != null
    val container = when {
        waiting -> colors.tertiaryContainer
        working -> colors.primaryContainer
        ui.outcome is Outcome.Failed -> colors.errorContainer
        else -> colors.primary
    }
    val content = when {
        waiting -> colors.onTertiaryContainer
        working -> colors.onPrimaryContainer
        ui.outcome is Outcome.Failed -> colors.onErrorContainer
        else -> colors.onPrimary
    }
    val icon: ImageVector = when (run?.phase) {
        null -> Icons.Rounded.Mic
        RunPhase.THINKING -> Icons.Rounded.Psychology
        RunPhase.WRITING -> Icons.Rounded.EditNote
        RunPhase.TOOL -> categoryIcon(run.activeTool?.let { context.graph.tools.byName(it)?.category })
        RunPhase.WAITING_APPROVAL -> Icons.Rounded.Gavel
        RunPhase.WAITING_ANSWER -> Icons.Rounded.QuestionAnswer
        RunPhase.COMPACTING -> Icons.Rounded.Compress
    }
    // Hands-free mode still on for this conversation (e.g. the assistant overlay stepped aside so the agent can use
    // the screen): the microphone is open, so say so loudly.
    val conversation by com.agentr.voice.ConversationMode.state.collectAsState()
    val talking = conversation?.conversationId == ui.conversationId
    val label = when {
        talking -> "Agentr te está escuchando (modo conversación). Toca para abrir la conversación"
        AgentOverlay.answersInApp() -> "Agentr espera tu respuesta. Toca para abrir la conversación"
        working -> "Agentr: ${run!!.status}. Toca para hablar con Agentr"
        else -> "Agentr: toca para hablar con Agentr"
    }
    if (talking) {
        ListeningBubble(conversation!!.phase, label)
        return
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(AgentOverlay.BUBBLE_DP.dp)
            .semantics {
                contentDescription = label
                onClick(label = "Hablar con Agentr") { AgentOverlay.onBubbleTap(); true }
            }
            .pointerInteropFilter { e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> AgentOverlay.onTouchDown(e.rawX, e.rawY, e.x, e.y)
                    MotionEvent.ACTION_MOVE -> AgentOverlay.onTouchMove(e.rawX, e.rawY)
                    MotionEvent.ACTION_UP -> if (AgentOverlay.onTouchUp(e.rawX, e.rawY)) AgentOverlay.onBubbleTap()
                    MotionEvent.ACTION_CANCEL -> AgentOverlay.onTouchUp(e.rawX, e.rawY)
                }
                true
            },
    ) {
        Surface(shape = CircleShape, color = container, contentColor = content, shadowElevation = 6.dp, modifier = Modifier.size(48.dp)) {
            Box(contentAlignment = Alignment.Center) {
                AnimatedContent(icon, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "bubble icon") { vector ->
                    Icon(vector, contentDescription = null, modifier = Modifier.size(24.dp))
                }
            }
        }
        if (working) {
            CircularProgressIndicator(
                color = colors.primary,
                strokeWidth = 3.dp,
                modifier = Modifier.size(AgentOverlay.BUBBLE_DP.dp),
            )
        }
        if (ui.others > 0) {
            Badge(modifier = Modifier.align(Alignment.TopEnd)) { Text("+${ui.others}") }
        }
    }
}

/**
 * Bubble while the conversation mode is on: headset over a rotating ring with the assistant's colours, pulsing with
 * the voice while it listens. Tapping it opens the conversation in the app (where the mode can be ended).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ListeningBubble(phase: com.agentr.voice.ConversationMode.Phase, label: String) {
    val level by com.agentr.voice.ConversationMode.level.collectAsState()
    val listening = phase == com.agentr.voice.ConversationMode.Phase.LISTENING
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "listening")
    val spin by t.animateFloat(
        0f, 360f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(3000, easing = androidx.compose.animation.core.LinearEasing)),
        label = "spin",
    )
    val voice by animateFloatAsState(if (listening) level else 0f, label = "voice")
    val ring = listOf(
        androidx.compose.ui.graphics.Color(0xFF4F8CFF), androidx.compose.ui.graphics.Color(0xFF8B5CF6),
        androidx.compose.ui.graphics.Color(0xFFEC4899), androidx.compose.ui.graphics.Color(0xFFF59E0B),
        androidx.compose.ui.graphics.Color(0xFF4F8CFF),
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(AgentOverlay.BUBBLE_DP.dp)
            .semantics {
                contentDescription = label
                onClick(label = "Abrir la conversación") { AgentOverlay.openConversation(); true }
            }
            .pointerInteropFilter { e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> AgentOverlay.onTouchDown(e.rawX, e.rawY, e.x, e.y)
                    MotionEvent.ACTION_MOVE -> AgentOverlay.onTouchMove(e.rawX, e.rawY)
                    MotionEvent.ACTION_UP -> if (AgentOverlay.onTouchUp(e.rawX, e.rawY)) AgentOverlay.openConversation()
                    MotionEvent.ACTION_CANCEL -> AgentOverlay.onTouchUp(e.rawX, e.rawY)
                }
                true
            },
    ) {
        androidx.compose.foundation.Canvas(
            Modifier.size(AgentOverlay.BUBBLE_DP.dp).scale(1f + voice * 0.18f).rotate(spin),
        ) {
            drawCircle(androidx.compose.ui.graphics.Brush.sweepGradient(ring), radius = size.minDimension / 2f)
        }
        Surface(
            shape = CircleShape,
            color = androidx.compose.ui.graphics.Color(0xFF0B0B1A),
            contentColor = androidx.compose.ui.graphics.Color.White,
            shadowElevation = 6.dp,
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Headset, contentDescription = null, modifier = Modifier.size(24.dp))
            }
        }
    }
}

@Composable
private fun Callout(ui: BubbleUi) {
    val run = ui.run
    val approval = run?.pendingApproval
    val question = run?.pendingQuestion
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 6.dp,
        modifier = Modifier
            .widthIn(max = 280.dp)
            .clickable(onClickLabel = "Abrir la conversación") { AgentOverlay.openConversation() },
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(start = 16.dp, end = if (run != null && approval == null && question == null) 4.dp else 16.dp, top = 10.dp, bottom = 10.dp),
        ) {
            when {
                approval != null -> {
                    Caption("Agentr necesita tu permiso")
                    Text(
                        "¿Permitir «${approval.toolTitle}»?",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(approval.summary, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        OutlinedButton(onClick = { AgentOverlay.answerApproval(false) }) { Text("Denegar") }
                        Button(onClick = { AgentOverlay.answerApproval(true) }) { Text("Permitir") }
                    }
                }

                run?.pendingSecret != null -> {
                    Caption("Agentr necesita una clave")
                    Text(run.pendingSecret.name, style = MaterialTheme.typography.titleSmall)
                    Text("Toca aquí para escribirla en la conversación", style = MaterialTheme.typography.bodyMedium)
                }

                question != null -> {
                    Caption("Agentr te pregunta")
                    Text(question.question, style = MaterialTheme.typography.titleSmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .heightIn(max = 280.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        question.options.forEach { option ->
                            FilledTonalButton(onClick = { AgentOverlay.answerQuestion(option) }, modifier = Modifier.fillMaxWidth()) {
                                Text(option, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (question.allowOther) {
                        Text(
                            "O toca la burbuja para responder por voz",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                run != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Caption(if (run.step > 0) "Agentr · paso ${run.step}" else "Agentr")
                        ui.message?.let { MessageText(it) }
                        (ui.step ?: if (ui.message == null) "Pensando…" else null)?.let { step ->
                            Text(
                                step,
                                style = if (ui.message == null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                                color = if (ui.message == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (ui.queued.isNotEmpty()) {
                            Text(
                                "Mensaje en cola: «${ui.queued.last()}»",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FilledTonalIconButton(
                        onClick = { AgentOverlay.stop() },
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        modifier = Modifier.padding(start = 4.dp).size(36.dp),
                    ) { Icon(Icons.Rounded.Stop, contentDescription = "Detener agente", modifier = Modifier.size(18.dp)) }
                }

                else -> {
                    val (icon, title) = when (val o = ui.outcome) {
                        is Outcome.Failed -> Icons.Rounded.ErrorOutline to "Error: ${o.message}"
                        Outcome.Stopped -> Icons.Rounded.Close to "Detenido"
                        else -> Icons.Rounded.CheckCircle to "Listo"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    ui.message?.let { MessageText(it) }
                    Text(
                        "Toca la burbuja para responder por voz",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** The start of the agent's message (the rest is a tap away, in the app); untrusted values in their colour. */
@Composable
private fun MessageText(message: BubbleMessage) {
    val text = remember(message) {
        androidx.compose.ui.text.buildAnnotatedString {
            message.pieces().forEach { (piece, dirty) ->
                if (dirty) pushStyle(androidx.compose.ui.text.SpanStyle(background = com.agentr.ui.theme.DirtyColors.highlight))
                append(piece)
                if (dirty) pop()
            }
        }
    }
    Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 8, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
}

/**
 * Drop targets shown at the bottom while the bubble is dragged: ⓘ toggles the messages beside it (crossed
 * out while they are shown, meaning "drop here to hide them") and ✕ hides the bubble until the next run.
 */
@Composable
internal fun DropTargets() {
    val showMessages = AgentOverlay.showMessages.value
    Row(
        horizontalArrangement = Arrangement.spacedBy(AgentOverlay.TARGET_GAP_DP.dp),
        modifier = Modifier.padding(AgentOverlay.WINDOW_PADDING_DP.dp),
    ) {
        DropTarget(
            over = AgentOverlay.overInfo.value,
            overColor = MaterialTheme.colorScheme.primaryContainer,
            overContent = MaterialTheme.colorScheme.onPrimaryContainer,
            description = if (showMessages) "Soltar aquí para ocultar los mensajes" else "Soltar aquí para mostrar los mensajes",
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(28.dp))
                if (showMessages) {
                    val stroke = androidx.compose.material3.LocalContentColor.current
                    androidx.compose.foundation.Canvas(Modifier.size(30.dp)) {
                        drawLine(stroke, androidx.compose.ui.geometry.Offset(size.width * 0.12f, size.height * 0.12f),
                            androidx.compose.ui.geometry.Offset(size.width * 0.88f, size.height * 0.88f), strokeWidth = 2.5.dp.toPx(),
                            cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    }
                }
            }
        }
        DropTarget(
            over = AgentOverlay.overDismiss.value,
            overColor = MaterialTheme.colorScheme.errorContainer,
            overContent = MaterialTheme.colorScheme.onErrorContainer,
            description = "Soltar aquí para ocultar la burbuja",
        ) {
            Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(28.dp))
        }
    }
}

@Composable
private fun DropTarget(
    over: Boolean,
    overColor: androidx.compose.ui.graphics.Color,
    overContent: androidx.compose.ui.graphics.Color,
    description: String,
    content: @Composable () -> Unit,
) {
    val scale by animateFloatAsState(if (over) 1.2f else 1f, label = "target scale")
    Surface(
        shape = CircleShape,
        color = if (over) overColor else MaterialTheme.colorScheme.inverseSurface,
        contentColor = if (over) overContent else MaterialTheme.colorScheme.inverseOnSurface,
        shadowElevation = 6.dp,
        modifier = Modifier.size(AgentOverlay.TARGET_DP.dp).scale(scale).semantics { contentDescription = description },
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}

package com.agentr.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMerge
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.agent.SideChats
import com.agentr.core.model.Conversation
import com.agentr.core.model.Role
import com.agentr.core.model.SideChat
import com.agentr.core.settings.AppSettings
import com.agentr.core.stripMarkdown
import com.agentr.graph
import com.agentr.safety.SafePolicy
import com.agentr.ui.components.Markdown
import com.agentr.voice.CloudDictation

/**
 * The main conversation while a side one is open, like the card behind in a pile: it moves a little out of the screen to the
 * left, turns slightly, with its right side further away, and goes out of focus. [progress] goes from 0 (in front) to 1. It cannot be used meanwhile, so it is hidden from
 * accessibility too.
 */
internal fun Modifier.behindSideChat(progress: State<Float>): Modifier = graphicsLayer {
    val p = progress.value
    transformOrigin = TransformOrigin(0f, 0.5f)
    translationX = -size.width * 0.08f * p
    scaleX = 1f - 0.06f * p
    scaleY = 1f - 0.06f * p
    // Positive: the right edge goes away from the viewer. The default camera is so close that a few degrees look like many.
    cameraDistance = 12f * density
    rotationY = 14f * p
    shape = RoundedCornerShape(28.dp)
    clip = true
}.graphicsLayer {
    // In a layer of its own, inside the one that cuts the corners, so their edge stays sharp.
    val radius = 10.dp.toPx() * progress.value
    renderEffect = if (radius < 0.5f) null else BlurEffect(radius, radius, TileMode.Clamp)
}.clearAndSetSemantics { }

/** A side conversation ("BTW"): a simple chat that slides in from the right over the main one. */
@Composable
internal fun SideChatPanel(
    conversation: Conversation, sideId: String, settings: AppSettings, composer: SideComposer, open: Boolean, progress: State<Float>,
    onVoice: () -> Unit, onClose: () -> Unit,
) {
    val graph = LocalContext.current.graph
    val side = conversation.sideChats.firstOrNull { it.id == sideId }
    val runs by graph.sideChats.runs.collectAsStateWithLifecycle()
    val run = runs[sideId]
    BackHandler(enabled = open, onBack = onClose)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = progress.value }
                .background(Color.Black.copy(alpha = 0.3f))
                .clickable(remember { MutableInteractionSource() }, indication = null, enabled = open, onClickLabel = "Volver a la conversación", onClick = onClose),
        )
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp),
            shadowElevation = 16.dp,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .widthIn(max = 640.dp)
                .fillMaxWidth(0.84f)
                .fillMaxHeight()
                // A little more than its width, so its shadow is out of the screen too.
                .graphicsLayer { translationX = (1f - progress.value) * size.width * 1.1f },
        ) {
            Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, end = 8.dp, top = 4.dp)) {
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, contentDescription = "Cerrar conversación paralela") }
                    Column(Modifier.weight(1f)) {
                        Text("BTW", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "En paralelo, sin herramientas",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (side != null) DeliverButton(conversation.id, side, busy = run != null)
                }
                SideMessages(conversation.id, side, run, settings, Modifier.weight(1f))
                SideInput(composer, settings.sendWithEnter, running = run != null, onVoice = onVoice, onStop = { graph.sideChats.stop(sideId) })
            }
        }
    }
}

@Composable
private fun SideMessages(conversationId: String, side: SideChat?, run: com.agentr.agent.LiveRun?, settings: AppSettings, modifier: Modifier) {
    val graph = LocalContext.current.graph
    val messages = side?.messages.orEmpty()
    if (messages.isEmpty()) {
        Box(modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
            Text(
                "Pregunta algo sin interrumpir la conversación principal. El agente sabe todo lo que habéis hablado hasta ahora, pero aquí solo puede responder.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        return
    }
    val rows = remember(messages) {
        buildChatItems(messages, { text, marked -> SafePolicy.renderSlots(text, marked) { graph.safety.boxes.content(conversationId, it) } })
            .filter { it is ChatItem.User || it is ChatItem.Text || it is ChatItem.Error }.asReversed()
    }
    val state = rememberLazyListState()
    // What was just sent is at the bottom.
    LaunchedEffect(messages.size) { if (messages.last().role == Role.USER) state.scrollToItem(0) }
    LazyColumn(
        state = state,
        reverseLayout = true,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        item(key = "live") {
            if (run != null) LiveRunBlock(
                run = run, showHeader = false, showReasoning = settings.showReasoning, haptics = settings.haptics,
                onApproval = { _, _ -> }, onAnswer = {},
            ) else Spacer(Modifier.height(1.dp))
        }
        items(rows, key = { it.key }) { item ->
            when (item) {
                is ChatItem.User -> UserMessage(item.message, canEdit = false, onEdit = {}, onOpenImage = {})
                is ChatItem.Text -> Markdown(item.text)
                is ChatItem.Error -> ErrorCard(item.message, canRetry = run == null, onRetry = { graph.sideChats.retry(conversationId, side!!.id) })
                else -> Unit
            }
        }
    }
}

@Composable
private fun SideInput(composer: SideComposer, sendWithEnter: Boolean, running: Boolean, onVoice: () -> Unit, onStop: () -> Unit) {
    val dictation = composer.dictation
    val listening = dictation.session
    val phase = listening?.phase?.collectAsStateWithLifecycle()?.value
    dictation.error?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 28.dp))
    }
    TextField(
        value = composer.input,
        onValueChange = { composer.input = it; dictation.error = null },
        readOnly = listening != null,
        placeholder = {
            Text(
                when (phase) {
                    CloudDictation.Phase.CONNECTING -> "Conectando…"
                    CloudDictation.Phase.LISTENING -> "Te escucho…"
                    CloudDictation.Phase.TRANSCRIBING -> "Transcribiendo…"
                    null -> "Por cierto…"
                },
            )
        },
        maxLines = 6,
        shape = RoundedCornerShape(28.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Sentences,
            imeAction = if (sendWithEnter) ImeAction.Send else ImeAction.Default,
        ),
        keyboardActions = KeyboardActions(onSend = { composer.send() }),
        leadingIcon = if (listening == null) null else {
            { IconButton(onClick = dictation::cancel) { Icon(Icons.Rounded.Close, contentDescription = "Cancelar dictado") } }
        },
        trailingIcon = {
            Row {
                if (listening != null) DictationButton(listening, dictation::finish) else MicButton(onVoice)
                if (running) IconButton(onClick = onStop) { Icon(Icons.Rounded.Stop, contentDescription = "Detener") }
                else IconButton(
                    onClick = composer::send,
                    enabled = if (listening != null) !dictation.sending else composer.input.text.isNotBlank(),
                ) { Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Enviar") }
            }
        },
        modifier = Modifier.fillMaxWidth().padding(12.dp),
    )
}

/** Hands [side] to the main agent; says so once it has it. [busy]: an answer is still being written. */
@Composable
private fun DeliverButton(conversationId: String, side: SideChat, busy: Boolean) {
    val graph = LocalContext.current.graph
    val waiting by graph.agent.sideDeliveries.collectAsStateWithLifecycle()
    val queued = side.id in waiting[conversationId].orEmpty()
    TextButton(
        onClick = { graph.agent.deliverSideChat(conversationId, side.id) },
        enabled = !queued && !busy && SideChats.canDeliver(side),
    ) {
        Icon(Icons.AutoMirrored.Rounded.CallMerge, contentDescription = "Entregar al agente principal", modifier = Modifier.size(20.dp))
        Text(
            when {
                queued -> "En espera"
                SideChats.canDeliver(side) || side.deliveredUpTo == null -> "Entregar"
                else -> "Entregada"
            },
            maxLines = 1,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

/** A side conversation in the main one, where it started: opens it again or hands it to the agent. */
@Composable
internal fun SideChatCard(conversationId: String, side: SideChat, onOpen: () -> Unit) {
    val graph = LocalContext.current.graph
    val runs by graph.sideChats.runs.collectAsStateWithLifecycle()
    val busy = side.id in runs
    Surface(
        onClick = onOpen,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.small, modifier = Modifier.size(32.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Icon(Icons.AutoMirrored.Rounded.CallSplit, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text("BTW", style = MaterialTheme.typography.labelLarge)
                Text(
                    remember(side.messages) { firstQuestion(side) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DeliverButton(conversationId, side, busy)
        }
    }
}

/** The message that handed a side conversation to the agent: a reference to it instead of its text. */
@Composable
internal fun SideDeliveredCard(side: SideChat?, onOpen: (String) -> Unit) {
    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.CenterEnd) {
        Surface(
            onClick = { side?.let { onOpen(it.id) } },
            enabled = side != null,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 24.dp, bottomEnd = 6.dp),
            modifier = Modifier.fillMaxWidth(0.85f),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Icon(Icons.AutoMirrored.Rounded.CallMerge, contentDescription = null, modifier = Modifier.size(20.dp))
                Column {
                    Text(SideChats.DELIVERED, style = MaterialTheme.typography.bodyMedium)
                    if (side != null) Text(
                        remember(side.messages) { firstQuestion(side) },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun firstQuestion(side: SideChat) =
    side.messages.firstOrNull { it.role == Role.USER }?.text.orEmpty().take(200).stripMarkdown().replace('\n', ' ')

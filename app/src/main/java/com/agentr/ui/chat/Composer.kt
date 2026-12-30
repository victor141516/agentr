package com.agentr.ui.chat

import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Schedule
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import com.agentr.graph
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import androidx.compose.animation.core.animateFloatAsState
import com.agentr.ui.glass.AppGlassPanel
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.getValue
import androidx.compose.ui.draw.scale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.voice.CloudDictation
import com.agentr.voice.VoiceInput
import com.agentr.voice.ConversationMode
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.ui.text.TextRange
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.sp

@Composable
fun Composer(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    attachments: List<Uri>,
    running: Boolean,
    canSend: Boolean,
    sendWithEnter: Boolean,
    onAttach: () -> Unit,
    onRemoveAttachment: (Uri) -> Unit,
    onOpenAttachment: (Uri) -> Unit,
    onVoice: () -> Unit,
    /** Cloud dictation in progress: its transcript streams into [value]. */
    dictation: VoiceInput.Session?,
    onFinishDictation: () -> Unit,
    onCancelDictation: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    /** Message queued while the agent works: shown above the field; [onEditQueued] brings it back to edit. */
    queued: String? = null,
    onQueue: () -> Unit = {},
    onEditQueued: () -> Unit = {},
    /** Hands-free mode of this chat: the transcript shows in the field, the mic becomes the headset, sending is automatic. */
    conversation: ConversationMode.State? = null,
    onEndConversation: () -> Unit = {},
    onInterruptConversation: () -> Unit = {},
    /** Sends the message being held (the user asked to talk with pauses) without waiting for its phrase. */
    onSendHeld: () -> Unit = {},
    /** AI-suggested next message: the empty box's placeholder; a swipe to the right or a double tap on the box writes it in. */
    suggestion: String? = null,
    /** The agent's task list: shown at the top of the box, above a divider; unfolding it makes the box grow. */
    todo: List<com.agentr.core.model.TodoItem> = emptyList(),
) {
    AppGlassPanel(
        classicColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Column(Modifier.animateContentSize()) {
            AnimatedVisibility(todo.isNotEmpty()) {
                Column {
                    TodoHeader(todo, running = running)
                    androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                }
            }
            AnimatedVisibility(queued != null) {
                QueuedMessage(queued.orEmpty(), onEditQueued)
            }
            conversation?.hold?.let { hold -> HoldNotice(hold, canSend = conversation.saying.isNotBlank(), onSend = onSendHeld) }
            AnimatedVisibility(attachments.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp),
                ) {
                    items(attachments, key = { it.toString() }) { uri ->
                        AttachmentPreview(uri, onRemove = { onRemoveAttachment(uri) }, onOpen = { onOpenAttachment(uri) })
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.padding(4.dp),
            ) {
                if (dictation != null) {
                    IconButton(onClick = onCancelDictation) {
                        Icon(Icons.Rounded.Close, contentDescription = "Cancelar dictado")
                    }
                } else {
                    IconButton(onClick = onAttach, enabled = !running) {
                        Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = "Adjuntar imágenes")
                    }
                }
                val offered = suggestion?.takeIf { dictation == null && conversation == null && !running && value.text.isEmpty() }
                val acceptOffered = { offered?.let { onValueChange(TextFieldValue(it, TextRange(it.length))) } ?: Unit }
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .acceptSuggestionOnSwipe(enabled = offered != null, onAccept = acceptOffered)
                        .padding(horizontal = 4.dp, vertical = 12.dp),
                ) {
                    val phase = dictation?.phase?.collectAsStateWithLifecycle()?.value
                    // Conversation mode: what the user is saying right now, in any phase.
                    val listeningText = conversation?.saying.orEmpty()
                    val shown = if (conversation != null) TextFieldValue(listeningText, TextRange(listeningText.length)) else value
                    if (offered != null) SuggestionPlaceholder(offered)
                    else if (shown.text.isEmpty()) {
                        Text(
                            text = when {
                                conversation?.phase == ConversationMode.Phase.LISTENING -> "Te escucho…"
                                conversation?.phase == ConversationMode.Phase.THINKING -> "Pensando…"
                                conversation?.phase == ConversationMode.Phase.SPEAKING -> "Respondiendo…"
                                phase == CloudDictation.Phase.CONNECTING -> "Conectando…"
                                phase == CloudDictation.Phase.LISTENING -> "Te escucho…"
                                phase == CloudDictation.Phase.TRANSCRIBING -> "Transcribiendo…"
                                running -> "El agente está trabajando…"
                                else -> "Pide algo a Agentr…"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = if (conversation?.phase == ConversationMode.Phase.SPEAKING) {
                                Modifier.clickable(onClickLabel = "Interrumpir", onClick = onInterruptConversation)
                            } else Modifier,
                        )
                    }
                    if (conversation == null) BasicTextField(
                        value = shown,
                        onValueChange = onValueChange,
                        readOnly = dictation != null,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        maxLines = 6,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = if (sendWithEnter) ImeAction.Send else ImeAction.Default,
                        ),
                        keyboardActions = KeyboardActions(onSend = { if (canSend && !running) onSend() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .acceptSuggestionOnDoubleTap(enabled = offered != null, onAccept = acceptOffered)
                            .semantics {
                                contentDescription = "Mensaje"
                                if (offered != null) {
                                    stateDescription = "Sugerencia: $offered"
                                    customActions = listOf(CustomAccessibilityAction("Escribir la sugerencia") { acceptOffered(); true })
                                }
                            }
                            .onPreviewKeyEvent { event ->
                                if (sendWithEnter && event.key == Key.Enter && !event.isShiftPressed) {
                                    if (event.type == KeyEventType.KeyDown && canSend && !running) onSend()
                                    true
                                } else false
                            },
                    ) else if (shown.text.isNotEmpty()) {
                        // Up to six lines high; a longer transcription scrolls so its end (what is being said) stays visible.
                        val scroll = rememberScrollState()
                        LaunchedEffect(scroll) { snapshotFlow { scroll.maxValue }.collect { scroll.scrollTo(it) } }
                        val style = MaterialTheme.typography.bodyLarge
                        val maxHeight = with(LocalDensity.current) { (style.lineHeight * 6).toDp() }
                        Text(
                            shown.text,
                            style = style,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .heightIn(max = maxHeight)
                                .verticalScroll(scroll)
                                .semantics { contentDescription = "Transcripción" },
                        )
                    }
                }
                // The mic is always available: with text in the field, a new dictation is appended after it (also while
                // the agent works, to dictate the next message ahead of time).
                AnimatedVisibility(true) {
                    if (conversation != null) {
                        ConversationButton(conversation, onEndConversation)
                    } else if (dictation != null) {
                        DictationButton(dictation, onFinishDictation)
                    } else {
                        MicButton(onVoice)
                    }
                }
                // While the agent works, a written message can be queued for when it finishes its current step.
                AnimatedVisibility(running && conversation == null && dictation == null && value.text.isNotBlank() && queued == null) {
                    IconButton(onClick = onQueue) {
                        Icon(Icons.Rounded.Schedule, contentDescription = "Encolar mensaje", tint = MaterialTheme.colorScheme.primary)
                    }
                }
                // In conversation mode sending is automatic; only "stop" is offered while the agent works.
                if (conversation == null || running) FilledIconButton(
                    onClick = if (running) onStop else onSend,
                    enabled = running || canSend,
                    colors = if (running) {
                        IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    } else IconButtonDefaults.filledIconButtonColors(),
                    modifier = Modifier.size(48.dp),
                ) {
                    AnimatedContent(running, transitionSpec = { scaleIn() togetherWith scaleOut() }, label = "sendStop") { isRunning ->
                        if (isRunning) Icon(
                            Icons.Rounded.Stop,
                            contentDescription = if (queued != null) "Detener y enviar el mensaje encolado" else "Detener",
                        )
                        else Icon(Icons.Rounded.ArrowUpward, contentDescription = "Enviar")
                    }
                }
            }
        }
    }
}

/** The suggested message as a placeholder, ending in the hint that a swipe to the right writes it. */
@Composable
private fun SuggestionPlaceholder(text: String) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        buildAnnotatedString {
            append(text)
            // Non-breaking space: the hint never starts a line on its own.
            append("\u00A0\u00A0")
            appendInlineContent("swipe", " ")
        },
        inlineContent = mapOf(
            "swipe" to InlineTextContent(Placeholder(25.sp, 15.sp, PlaceholderVerticalAlign.TextCenter)) {
                Icon(SwipeRightPill, contentDescription = null, tint = color.copy(alpha = 0.7f), modifier = Modifier.fillMaxSize())
            },
        ),
        style = MaterialTheme.typography.bodyLarge,
        color = color,
    )
}

/** A filled pill with an arrow to the right cut out of it. */
private val SwipeRightPill: ImageVector by lazy {
    ImageVector.Builder(name = "SwipeRightPill", defaultWidth = 30.dp, defaultHeight = 18.dp, viewportWidth = 30f, viewportHeight = 18f)
        .addPath(
            pathData = addPathNodes(
                "M9,0 H21 A9,9 0 0 1 21,18 H9 A9,9 0 0 1 9,0 Z " +
                    "M8.6,8 H17.8 L14.5,4.7 L15.8,3.4 L21.4,9 L15.8,14.6 L14.5,13.3 L17.8,10 H8.6 Z",
            ),
            pathFillType = PathFillType.EvenOdd,
            fill = SolidColor(Color.Black),
        )
        .build()
}

/**
 * A swipe to the right anywhere on the box calls [onAccept] once it is long enough. From the moment it is clearly
 * horizontal the box keeps the gesture, so the field does not take the focus nor open the keyboard.
 */
@Composable
private fun Modifier.acceptSuggestionOnSwipe(enabled: Boolean, onAccept: () -> Unit): Modifier {
    val accept by rememberUpdatedState(onAccept)
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val graph = androidx.compose.ui.platform.LocalContext.current.graph
    if (!enabled) return this
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var swiping = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (swiping) change.consume()
                    break
                }
                val moved = change.position - down.position
                if (!swiping && moved.getDistance() > viewConfiguration.touchSlop) {
                    // Vertical, or to the left: not ours.
                    if (moved.x <= 2 * kotlin.math.abs(moved.y)) break
                    swiping = true
                }
                if (!swiping) continue
                change.consume()
                if (moved.x >= SWIPE_TO_ACCEPT.toPx()) {
                    if (graph.settings.current.haptics) haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
                    accept()
                    break
                }
            }
        }
    }
}

private val SWIPE_TO_ACCEPT = 56.dp

/**
 * Two quick taps on the field call [onAccept]. Watches the touches without consuming them, so the field still gets
 * focus and its keyboard as usual.
 */
private fun Modifier.acceptSuggestionOnDoubleTap(enabled: Boolean, onAccept: () -> Unit): Modifier =
    if (!enabled) this else pointerInput(onAccept) {
        var lastUp = 0L
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
            val slop = viewConfiguration.touchSlop
            if ((up.position - down.position).getDistance() > slop) return@awaitEachGesture
            if (up.uptimeMillis - lastUp <= viewConfiguration.doubleTapTimeoutMillis) {
                lastUp = 0L
                onAccept()
            } else lastUp = up.uptimeMillis
        }
    }

/**
 * The dictation button. A long press opens the list of connected audio devices to choose the one used by dictation
 * (microphone) and the conversation mode (microphone and voice); with the Android engine (which cannot pick one) it only explains that.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun MicButton(onVoice: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val graph = context.graph
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    var menu by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<List<com.agentr.voice.AudioDevices.Device>?>(null) }
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(androidx.compose.foundation.shape.CircleShape)
                .combinedClickable(
                    onClickLabel = "Dictar por voz",
                    onLongClickLabel = "Elegir dispositivo de audio",
                    onClick = onVoice,
                    onLongClick = {
                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                        val engine = settings.voiceEngine
                        if (engine == com.agentr.core.settings.VoiceEngine.SYSTEM) {
                            android.widget.Toast.makeText(
                                context, "Elegir el dispositivo de audio no está disponible con el motor de transcripción ${engine.label}", android.widget.Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            menu = graph.audioDevices.available()
                        }
                    },
                ),
        ) {
            Icon(Icons.Rounded.Mic, contentDescription = "Dictar por voz")
        }
        androidx.compose.material3.DropdownMenu(expanded = menu != null, onDismissRequest = { menu = null }) {
            val chosen = androidx.compose.runtime.remember(menu) { graph.audioDevices.current().key }
            Text(
                "Dispositivo de audio",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            menu?.forEach { device ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(device.label) },
                    leadingIcon = {
                        androidx.compose.material3.RadioButton(selected = device.key == chosen, onClick = null)
                    },
                    onClick = {
                        menu = null
                        graph.audioDevices.choose(device)
                    },
                )
            }
        }
    }
}

/** The conversation mode is letting the user talk with pauses: what ends the message, and a button to send it now. */
@Composable
private fun HoldNotice(hold: com.agentr.voice.TalkHold, canSend: Boolean, onSend: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp).heightIn(min = 36.dp),
    ) {
        Text(
            "Esperando a que digas «${hold.phrases.first()}»",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        if (canSend) androidx.compose.material3.TextButton(onClick = onSend) { Text("Enviar ya") }
    }
}

/** The queued message, first line only and in smaller type, with a button to take it back into the field. */
@Composable
private fun QueuedMessage(text: String, onEdit: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp),
    ) {
        Icon(Icons.Rounded.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
        Text(
            text.lineSequence().first(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "Mensaje encolado: $text" },
        )
        IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Rounded.Edit, contentDescription = "Quitar de la cola y editar", modifier = Modifier.size(18.dp))
        }
    }
}

/** Headset that replaces the microphone in conversation mode; pulses while listening, ends the mode when tapped. */
@Composable
private fun ConversationButton(state: ConversationMode.State, onEnd: () -> Unit) {
    val pulse by rememberInfiniteTransition(label = "headset").animateFloat(
        initialValue = 1f, targetValue = 1.18f, label = "scale",
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
    )
    IconButton(onClick = onEnd) {
        Icon(
            Icons.Rounded.Headset,
            contentDescription = "Terminar modo conversación",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.scale(if (state.phase == ConversationMode.Phase.LISTENING) pulse else 1f),
        )
    }
}

/** Stop button pulsing with the microphone level: ends the dictation and leaves the text in the composer. */
@Composable
internal fun DictationButton(dictation: VoiceInput.Session, onFinish: () -> Unit) {
    val phase by dictation.phase.collectAsStateWithLifecycle()
    val level by dictation.level.collectAsStateWithLifecycle()
    val scale by animateFloatAsState(1f + level * 0.3f, label = "dictation level")
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(48.dp)) {
        if (phase == CloudDictation.Phase.LISTENING) {
            Box(
                Modifier
                    .size(40.dp)
                    .scale(scale)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
            )
            IconButton(onClick = onFinish) {
                Icon(Icons.Rounded.Stop, contentDescription = "Detener dictado", tint = MaterialTheme.colorScheme.primary)
            }
        } else {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
        }
    }
}

@Composable
private fun AttachmentPreview(uri: Uri, onRemove: () -> Unit, onOpen: () -> Unit) {
    Box(Modifier.size(72.dp)) {
        AsyncImage(
            model = uri,
            contentDescription = "Imagen adjunta",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(64.dp)
                .align(Alignment.BottomStart)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .clickable(onClick = onOpen),
        )
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(28.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.85f))
                .clickable(onClickLabel = "Quitar imagen", onClick = onRemove),
        ) {
            Icon(
                Icons.Rounded.Close,
                contentDescription = "Quitar imagen",
                tint = MaterialTheme.colorScheme.inverseOnSurface,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

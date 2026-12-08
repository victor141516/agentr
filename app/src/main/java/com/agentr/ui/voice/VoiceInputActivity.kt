package com.agentr.ui.voice

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.agentr.agent.AgentManager
import com.agentr.graph
import com.agentr.ui.theme.AgentrTheme
import java.util.Locale
import androidx.lifecycle.lifecycleScope
import com.agentr.core.settings.VoiceEngine
import com.agentr.voice.CloudDictation
import com.agentr.voice.ConversationMode
import androidx.activity.enableEdgeToEdge
import com.agentr.ui.chat.ConversationPanel
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue

/**
 * Voice capture over the current app with the engine chosen in Ajustes, showing the transcript as it grows.
 * From the floating bubble it sends to the bubble's conversation (queued if the agent is still working);
 * as [AssistantActivity] every request starts a new conversation. "Escribir" switches to the keyboard.
 */
open class VoiceInputActivity : ComponentActivity() {

    /** Assistant mode: requests start a new conversation instead of continuing one. */
    protected open val assistant: Boolean = false

    private sealed interface VoiceState {
        data object Starting : VoiceState
        data object Listening : VoiceState
        data object Processing : VoiceState
        data class Failed(val message: String, val permission: Boolean = false) : VoiceState
    }

    private val state = mutableStateOf<VoiceState>(VoiceState.Starting)
    private val partial = mutableStateOf("")
    /** Keyboard mode: the transcript (or nothing) in an editable field. */
    private val typing = mutableStateOf(false)
    private val draft = mutableStateOf(TextFieldValue(""))
    /** "Escribir" was pressed during a cloud dictation: its final text goes to the editor instead of being sent. */
    private var editAfterStop = false
    private val level = mutableFloatStateOf(0f)
    private var recognizer: SpeechRecognizer? = null
    private var cloud: CloudDictation? = null
    private var cloudJob: Job? = null
    private var engine = VoiceEngine.SYSTEM
    /** Conversation to send to; null in assistant mode (a new one is created). */
    private var conversationId: String? = null
    private var delivered = false

    /** A permission prompt or the system voice dialog is on top: do not treat onStop as "user left". */
    private var awaitingResult = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        awaitingResult = false
        if (granted) startListening() else state.value = VoiceState.Failed("Agentr necesita permiso de micrófono para dictar.", permission = true)
    }

    /** Fallback when no in-process recognizer is available: the system's voice-input dialog. */
    private val systemDialog = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        awaitingResult = false
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (text.isNullOrBlank()) finish() else deliver(text)
    }

    /**
     * Assistant button: hands-free conversation mode in a new conversation (needs the microphone permission and a
     * connected account; otherwise the classic dictation sheet is used). Pressing it again while the mode is on
     * interrupts the reading so the user can speak. Returns true when handled.
     */
    private fun startConversationMode(): Boolean {
        val settings = graph.settings.current
        if (!settings.assistantConversation) return false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val method = settings.authMethod ?: return false
        if (!graph.auth.state.value.isConfigured(method)) return false
        if (ConversationMode.activeConversationId != null) {
            ConversationMode.interrupt()
            finish()
            return true
        }
        val id = graph.conversations.create().id
        ConversationMode.start(this, graph, id)
        enableEdgeToEdge(
            androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        overlayActivity = true
        ConversationMode.overlayVisible.value = true
        frostBackground()
        setContent { AgentrTheme { ConversationSheet() } }
        // The overlay stays for the whole conversation (questions, answers, background commands) and only gets out
        // of the way when the mode ends or the agent starts using the screen (tapping, opening apps…).
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(ConversationMode.state, ConversationMode.usingScreen) { s, screen -> s == null || screen }
                .first { it }
            closedByApp = true
            finish()
        }
        return true
    }

    @Composable
    private fun ConversationSheet() {
        val s by ConversationMode.state.collectAsState()
        val level by ConversationMode.level.collectAsState()
        fun cancel() { ConversationMode.stop(null); finish() }
        AssistantOverlay(state = s, level = level, onCancel = ::cancel)
    }

    private fun requestMicrophone() {
        awaitingResult = true
        permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        conversationId = if (assistant) null else intent.getStringExtra(EXTRA_CONVERSATION) ?: return finish()
        if (assistant && startConversationMode()) return
        engine = graph.settings.current.voiceEngine
        setContent { AgentrTheme { VoiceSheet() } }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startListening()
        else requestMicrophone()
    }

    private fun recognizerIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Habla con Agentr")

    private fun startListening() {
        partial.value = ""
        if (engine != VoiceEngine.SYSTEM) return startCloud()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            try {
                awaitingResult = true
                systemDialog.launch(recognizerIntent())
            } catch (_: ActivityNotFoundException) {
                state.value = VoiceState.Failed("Este dispositivo no tiene reconocimiento de voz.")
            }
            return
        }
        state.value = VoiceState.Starting
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(listener)
            startListening(recognizerIntent())
        }
    }

    private fun startCloud() {
        state.value = VoiceState.Starting
        cloudJob?.cancel()
        val dictation = CloudDictation(graph, engine).also { cloud = it }
        cloudJob = lifecycleScope.launch {
            val mirror = launch {
                launch {
                    dictation.phase.collect {
                        state.value = when (it) {
                            CloudDictation.Phase.CONNECTING -> VoiceState.Starting
                            CloudDictation.Phase.LISTENING -> VoiceState.Listening
                            CloudDictation.Phase.TRANSCRIBING -> VoiceState.Processing
                        }
                    }
                }
                launch { dictation.partial.collect { partial.value = it } }
                launch { dictation.level.collect { level.floatValue = it } }
            }
            val result = try {
                Result.success(dictation.run())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                mirror.cancel()
            }
            when {
                editAfterStop -> {
                    editAfterStop = false
                    openEditor(result.getOrNull() ?: partial.value)
                }
                result.isSuccess -> result.getOrThrow().let { text ->
                    if (text.isBlank()) state.value = VoiceState.Failed("No he oído nada.") else deliver(text)
                }
                else -> state.value = VoiceState.Failed(result.exceptionOrNull()?.message ?: "No se pudo transcribir el audio.")
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { state.value = VoiceState.Listening }
        override fun onBeginningOfSpeech() { state.value = VoiceState.Listening }
        override fun onRmsChanged(rmsdB: Float) { level.floatValue = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() { state.value = VoiceState.Processing }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { partial.value = it }
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.ifBlank { null } ?: partial.value
            if (text.isBlank()) state.value = VoiceState.Failed("No te he entendido.") else deliver(text)
        }

        override fun onError(error: Int) {
            if (partial.value.isNotBlank() && error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                deliver(partial.value)
                return
            }
            state.value = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceState.Failed("No he oído nada.")
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> VoiceState.Failed("Falta el permiso de micrófono.", permission = true)
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> VoiceState.Failed("Sin conexión para reconocer la voz.")
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> VoiceState.Failed("El reconocimiento de voz está ocupado.")
                else -> VoiceState.Failed("No se pudo reconocer la voz (código $error).")
            }
        }
    }

    private fun deliver(text: String) {
        if (delivered) return
        delivered = true
        val id = conversationId
        val message = if (id == null) {
            graph.agent.send(graph.conversations.create().id, text.trim())
            "Agentr se pone a ello"
        } else {
            val result = graph.agent.sendOrQueue(id, text.trim())
            if (result == AgentManager.Delivery.QUEUED) "Se enviará cuando Agentr termine" else "Enviado a Agentr"
        }
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
    }

    /** Sends what has been said so far, without waiting for the end of speech. */
    private fun sendNow() {
        if (typing.value) {
            draft.value.text.takeIf { it.isNotBlank() }?.let(::deliver)
            return
        }
        cloud?.let {
            it.stop()
            return
        }
        val text = partial.value
        if (text.isBlank()) return
        recognizer?.cancel()
        deliver(text)
    }

    /** Stops listening and lets the user type or fix the transcript. */
    private fun startTyping() {
        val dictation = cloud
        if (dictation != null && cloudJob?.isActive == true && state.value == VoiceState.Listening) {
            editAfterStop = true
            dictation.stop()
            return
        }
        cloudJob?.cancel()
        recognizer?.cancel()
        openEditor(partial.value)
    }

    private fun openEditor(text: String) {
        draft.value = TextFieldValue(text, TextRange(text.length))
        typing.value = true
    }

    /** Back from the keyboard to dictation. */
    private fun resumeDictation() {
        typing.value = false
        startListening()
    }

    override fun onStop() {
        super.onStop()
        if (overlayActivity) {
            ConversationMode.overlayVisible.value = false
            // The user left the assistant (back, home, recents…): end the conversation mode too. When the app
            // itself closes it (the agent needs the screen, or the mode already ended) the mode carries on.
            if (!closedByApp && !isChangingConfigurations) ConversationMode.stop(null)
        }
        // Leaving the screen cancels the capture; the bubble stays available.
        if (!isChangingConfigurations && !awaitingResult) finish()
    }

    private var overlayActivity = false
    /** The overlay is being closed by the app (screen tools or end of the mode), not by the user. */
    private var closedByApp = false

    /**
     * Frosted glass: the app behind is subtly blurred (Android 12+ cross-window blur) while the assistant stays
     * sharp. When the device or battery saver disables blur, the overlay's own gradient is enough.
     */
    private fun frostBackground() {
        val radius = (7 * resources.displayMetrics.density).toInt()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        fun apply(enabled: Boolean) {
            window.attributes = window.attributes.apply { blurBehindRadius = if (enabled) radius else 0 }
        }
        val wm = getSystemService(android.view.WindowManager::class.java)
        apply(wm.isCrossWindowBlurEnabled)
        val listener = java.util.function.Consumer<Boolean> { apply(it) }
        window.decorView.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) = wm.addCrossWindowBlurEnabledListener(listener)
            override fun onViewDetachedFromWindow(v: android.view.View) = wm.removeCrossWindowBlurEnabledListener(listener)
        })
    }

    override fun onDestroy() {
        if (overlayActivity) ConversationMode.overlayVisible.value = false
        recognizer?.destroy()
        recognizer = null
        cloudJob?.cancel()
        super.onDestroy()
    }

    @Composable
    private fun VoiceSheet() {
        val current = state.value
        val text = partial.value
        val listening = current == VoiceState.Listening
        val scale by animateFloatAsState(if (listening) 1f + level.floatValue * 0.35f else 1f, label = "mic level")
        Box(
            contentAlignment = Alignment.BottomCenter,
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = "Cancelar") { finish() }
                .imePadding(),
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(remember { MutableInteractionSource() }, indication = null) {},
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(horizontal = 24.dp, vertical = 24.dp),
                ) {
                    val failed = current as? VoiceState.Failed
                    if (typing.value) {
                        Editor()
                        return@Column
                    }
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(96.dp)) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                            modifier = Modifier.size(80.dp).scale(scale),
                        ) {}
                        Surface(
                            shape = CircleShape,
                            color = if (failed != null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primary,
                            contentColor = if (failed != null) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(64.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(if (failed != null) Icons.Rounded.MicOff else Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(30.dp))
                            }
                        }
                    }
                    Text(
                        when (current) {
                            VoiceState.Starting -> if (engine == VoiceEngine.SYSTEM) "Preparando el micrófono…" else "Conectando con ${engine.label}…"
                            VoiceState.Listening -> if (assistant) "¿En qué te ayudo?" else "Te escucho"
                            VoiceState.Processing -> if (engine == VoiceEngine.SYSTEM) "Procesando…" else "Transcribiendo…"
                            is VoiceState.Failed -> current.message
                        },
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text.ifBlank {
                            when {
                                failed != null -> ""
                                engine == VoiceEngine.CODEX && listening -> "Habla; el texto aparece en cada pausa"
                                assistant -> "Pídeme lo que sea: lo hago en el móvil por ti"
                                else -> "Di lo que quieres que haga Agentr"
                            }
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (text.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.heightIn(min = 24.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { finish() }) { Text("Cancelar") }
                        IconButton(onClick = ::startTyping) { Icon(Icons.Rounded.Keyboard, contentDescription = "Escribir") }
                        when {
                            failed?.permission == true -> Button(onClick = ::requestMicrophone) { Text("Conceder permiso") }
                            failed != null -> Button(onClick = ::startListening) { Text("Reintentar") }
                            else -> Button(onClick = ::sendNow, enabled = if (cloud != null) listening else text.isNotBlank()) { Text("Enviar") }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Editor() {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        OutlinedTextField(
            value = draft.value,
            onValueChange = { draft.value = it },
            placeholder = { Text(if (assistant) "¿Qué hago por ti?" else "Escribe tu mensaje") },
            maxLines = 6,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { finish() }) { Text("Cancelar") }
            IconButton(onClick = ::resumeDictation) { Icon(Icons.Rounded.Mic, contentDescription = "Dictar") }
            Button(onClick = ::sendNow, enabled = draft.value.text.isNotBlank()) { Text("Enviar") }
        }
    }

    companion object {
        private const val EXTRA_CONVERSATION = "conversation"

        /** From the bubble: dictate and send to [conversationId]. */
        fun intent(context: Context, conversationId: String): Intent =
            Intent(context, VoiceInputActivity::class.java)
                .putExtra(EXTRA_CONVERSATION, conversationId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}

/** Opened by the phone's assistant gesture (power button, corner swipe…) when Agentr is the digital assistant app. */
class AssistantActivity : VoiceInputActivity() {
    override val assistant = true
}

package com.agentr.voice

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.agentr.AppGraph
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.settings.VoiceEngine
import com.agentr.tools.normalizeName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Hands-free loop: listen → send → wait for the agent → read the answer aloud → listen again.
 * Runs on the app scope (it survives leaving the chat) while [ConversationService] keeps the
 * microphone allowed in the background.
 */
object ConversationMode {
    enum class Phase { LISTENING, THINKING, SPEAKING }

    data class State(val conversationId: String, val phase: Phase, val partial: String = "", val engine: String = "")

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()
    /** Last reason the mode ended, for a snackbar (consumed by the UI). */
    val lastEnd = MutableStateFlow<String?>(null)

    private var job: Job? = null
    @Volatile private var currentDictation: CloudDictation? = null
    @Volatile private var skipListening = false

    fun isActive(conversationId: String) = _state.value?.conversationId == conversationId
    val activeConversationId: String? get() = _state.value?.conversationId

    private const val SILENCE_END_MS = 1_500L
    private const val NO_SPEECH_MS = 30_000L
    private const val MAX_EMPTY_ROUNDS = 2
    private const val SPEECH_LEVEL = 0.25f
    private val STOP_WORDS = setOf("para", "parar", "terminar", "termina", "fin", "salir", "adios", "stop", "basta")

    fun start(context: Context, graph: AppGraph, conversationId: String) {
        stop(null)
        _state.value = State(conversationId, Phase.LISTENING)
        ConversationService.start(context)
        job = graph.scope.launch {
            try {
                loop(context.applicationContext, graph, conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish("Modo conversación detenido: ${e.message ?: "error"}")
            }
        }
    }

    /** Ends the mode (button, notification or voice command). */
    fun stop(reason: String? = "Modo conversación terminado") {
        val j = job
        job = null
        currentDictation?.stop()
        j?.cancel()
        if (_state.value != null) finish(reason)
    }

    /** Tap while it speaks or thinks: shut up and listen right away. */
    fun interrupt() {
        val s = _state.value ?: return
        if (s.phase == Phase.SPEAKING) ReadAloud.stop()
        if (s.phase == Phase.LISTENING) currentDictation?.stop()
    }

    private fun finish(reason: String?) {
        ReadAloud.stop()
        _state.value = null
        lastEnd.value = reason
    }

    private suspend fun loop(context: Context, graph: AppGraph, conversationId: String) {
        var emptyRounds = 0
        while (true) {
            // 1. Listen.
            set(conversationId, Phase.LISTENING)
            beep()
            val heard = listen(context, graph, conversationId).trim()
            if (heard.isBlank()) {
                if (++emptyRounds >= MAX_EMPTY_ROUNDS) { finish("Modo conversación terminado por inactividad"); return }
                continue
            }
            emptyRounds = 0
            if (normalizeName(heard).trim(' ', '.', '!', '¡') in STOP_WORDS) { finish("Modo conversación terminado"); return }

            // 2. Send and wait for the agent.
            set(conversationId, Phase.THINKING, heard)
            if (graph.agent.runs.value[conversationId] != null) graph.agent.runs.first { it[conversationId] == null }
            graph.agent.send(conversationId, heard)
            graph.agent.runs.first { it[conversationId] != null }
            graph.agent.runs.first { it[conversationId] == null }

            // 3. Read the answer.
            val answer = lastAnswer(graph, conversationId)
            if (answer.isNotBlank()) {
                set(conversationId, Phase.SPEAKING)
                val key = "conv-${System.currentTimeMillis()}"
                ReadAloud.speak(context, key, answer, graph.settings.current.ttsVoice, graph.settings.current.ttsRatePercent)
                ReadAloud.speaking.first { it != key }
            }
        }
    }

    private fun set(id: String, phase: Phase, partial: String = "") {
        _state.value = _state.value?.copy(phase = phase, partial = partial) ?: State(id, phase, partial)
    }

    /** Text of the assistant messages after the last user message. */
    private fun lastAnswer(graph: AppGraph, conversationId: String): String {
        val messages = graph.conversations.get(conversationId)?.messages.orEmpty()
        val lastUser = messages.indexOfLast { it.role == Role.USER }
        return messages.drop(lastUser + 1).filter { it.role == Role.ASSISTANT }
            .flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text } }
            .joinToString("\n\n").trim()
    }

    // ---- Listening ---------------------------------------------------------------------------------

    /** Cloud engine (Claude, then Codex) when signed in; otherwise the system recognizer. */
    private fun pickEngine(graph: AppGraph): VoiceEngine {
        val auth = graph.auth.state.value
        val preferred = graph.settings.current.voiceEngine
        return when {
            preferred == VoiceEngine.CLAUDE && auth.claude != null -> VoiceEngine.CLAUDE
            preferred == VoiceEngine.CODEX && auth.codex != null -> VoiceEngine.CODEX
            auth.claude != null -> VoiceEngine.CLAUDE
            auth.codex != null -> VoiceEngine.CODEX
            else -> VoiceEngine.SYSTEM
        }
    }

    private suspend fun listen(context: Context, graph: AppGraph, conversationId: String): String {
        val engine = pickEngine(graph)
        _state.value = _state.value?.copy(engine = engine.label)
        return if (engine == VoiceEngine.SYSTEM) listenSystem(context) else listenCloud(graph, engine, conversationId)
    }

    /** Records with Claude/Codex and ends it after a pause following speech (CloudDictation never ends on its own). */
    private suspend fun listenCloud(graph: AppGraph, engine: VoiceEngine, conversationId: String): String =
        kotlinx.coroutines.coroutineScope {
            val dictation = CloudDictation(graph, engine)
            currentDictation = dictation
            val watcher = launch {
                val started = System.currentTimeMillis()
                var lastActivity = started
                var heardSpeech = false
                var lastPartial = ""
                while (true) {
                    delay(100)
                    val now = System.currentTimeMillis()
                    val partial = dictation.partial.value
                    if (partial != lastPartial) { lastPartial = partial; lastActivity = now; if (partial.isNotBlank()) heardSpeech = true }
                    if (dictation.level.value > SPEECH_LEVEL) { lastActivity = now; heardSpeech = true }
                    _state.value?.let { if (it.phase == Phase.LISTENING) _state.value = it.copy(partial = partial) }
                    if (heardSpeech && now - lastActivity > SILENCE_END_MS) { dictation.stop(); break }
                    if (!heardSpeech && now - started > NO_SPEECH_MS) { dictation.stop(); break }
                }
            }
            try {
                dictation.run()
            } finally {
                watcher.cancel()
                currentDictation = null
            }
        }

    /** Android's recognizer ends by itself at the end of the phrase. */
    private suspend fun listenSystem(context: Context): String = withContext(Dispatchers.Main) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) throw IllegalStateException("No hay reconocimiento de voz disponible")
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        try {
            suspendCancellableCoroutine { cont ->
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (cont.isActive) cont.resume(text)
                    }
                    override fun onPartialResults(partial: Bundle?) {
                        val text = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        _state.value?.let { _state.value = it.copy(partial = text) }
                    }
                    override fun onError(error: Int) { if (cont.isActive) cont.resume("") }
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                recognizer.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
                        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
                )
                cont.invokeOnCancellation { recognizer.cancel() }
            }
        } finally {
            recognizer.destroy()
        }
    }

    private fun beep() = runCatching {
        ToneGenerator(AudioManager.STREAM_MUSIC, 40).apply { startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
            .also { Thread { Thread.sleep(300); it.release() }.start() }
    }
}

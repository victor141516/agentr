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
import com.agentr.tools.shell.ShellJob
import com.agentr.tools.shell.ShellJobs
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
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

    data class State(
        val conversationId: String,
        val phase: Phase,
        val partial: String = "",
        val engine: String = "",
        /** Agent's reply of this turn as it arrives (streamed text, early sentences and the final answer). */
        val reply: String = "",
        /** What the user is saying while the agent thinks or speaks (it will be queued or become the next turn). */
        val overheard: String = "",
    )

    internal val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()
    /**
     * Tools that read or change what is on screen (UI control, screenshots, opening apps, intents, dialogs…).
     * When the agent calls one, the full-screen assistant overlay gets out of the way and the bubble takes over.
     */
    private val SCREEN_TOOLS = setOf(
        "read_screen", "find_elements", "take_screenshot", "ocr_screen", "tap", "long_press", "double_tap", "type_text",
        "swipe", "scroll", "press_key", "wait", "get_current_app", "launch_app", "open_url", "start_intent", "open_settings",
        "share_text", "compose_email", "whatsapp_message", "make_call", "show_alarms", "uninstall_app", "ask_user",
    )

    /** True from the moment the agent uses a screen tool in this mode until the mode ends. */
    val usingScreen = MutableStateFlow(false)

    /** The full-screen assistant overlay is on screen (set by the activity). */
    val overlayVisible = MutableStateFlow(false)

    fun isScreenTool(name: String) = name in SCREEN_TOOLS

    /** Before a screen tool runs: make sure the overlay is gone so the agent sees and touches the real app. */
    suspend fun awaitScreenFree(toolName: String) {
        if (toolName !in SCREEN_TOOLS || !overlayVisible.value) return
        usingScreen.value = true
        kotlinx.coroutines.withTimeoutOrNull(3_000) { overlayVisible.first { !it } }
        delay(350) // window close animation
    }

    /** Microphone level 0..1 while listening (for visuals). */
    val level = MutableStateFlow(0f)
    /** Last reason the mode ended, for a snackbar (consumed by the UI). */
    val lastEnd = MutableStateFlow<String?>(null)

    private var job: Job? = null
    @Volatile private var currentDictation: CloudDictation? = null
    @Volatile private var skipListening = false

    fun isActive(conversationId: String) = _state.value?.conversationId == conversationId
    val activeConversationId: String? get() = _state.value?.conversationId

    private const val SILENCE_END_MS = 1_500L
    /** With Claude the punctuation ends the turn; volume only acts as a fallback after this much quiet. */
    private const val CLAUDE_FALLBACK_SILENCE_MS = 6_000L
    /** Claude's text ends in . ? ! and has not changed for this long: the phrase is over. */
    private const val PUNCTUATED_STABLE_MS = 700L
    /** Text without final punctuation that has not changed for this long (a pause mid-sentence). */
    private const val UNPUNCTUATED_STABLE_MS = 2_000L
    /** The microphone must also be quiet this long, so speaking on right after a period is not cut. */
    private const val MIC_QUIET_MS = 400L
    /** Wait after an answer before listening when audio goes to external speakers (Bluetooth latency + room echo). */
    private const val EXTERNAL_TAIL_MS = 700L
    private val SENTENCE_END = Regex("[.?!…][\"'»”)\\]]*$")
    private const val NO_SPEECH_MS = 30_000L
    private const val MAX_EMPTY_ROUNDS = 2
    private const val SPEECH_LEVEL = 0.25f
    private val STOP_WORDS = setOf("para", "parar", "terminar", "termina", "fin", "salir", "adios", "stop", "basta")

    fun start(context: Context, graph: AppGraph, conversationId: String) {
        stop(null)
        usingScreen.value = false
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
        pendingBargeIn?.let { it.dictation.stop(); it.result.cancel() }
        pendingBargeIn = null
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
        usingScreen.value = false
        _state.value = null
        lastEnd.value = reason
    }

    private suspend fun loop(context: Context, graph: AppGraph, conversationId: String) {
        var emptyRounds = 0
        while (true) {
            // 1. Listen, unless a background job finished meanwhile: then the agent reports it first.
            val finished = ShellJobs.unreported(conversationId)
            if (finished.isNotEmpty()) {
                finished.forEach { it.reported = true }
                runTurn(context, graph, conversationId, jobNotice(finished), shown = "(aviso: terminó ${finished.joinToString { it.id }})")
                continue
            }
            // A barge-in while the answer was playing already holds the user's next phrase: keep that recording.
            val bargeIn = pendingBargeIn
            pendingBargeIn = null
            // External speakers (car, Bluetooth): their audio lags and the phone's echo canceller cannot see it, so
            // let the tail of the answer die out before opening the microphone.
            if (bargeIn == null && AudioRoute.external(context)) delay(EXTERNAL_TAIL_MS)
            set(conversationId, Phase.LISTENING)
            VoiceTrace.newTurn("motor: ${pickEngine(graph).label}${if (bargeIn != null) " (interrupción por voz)" else ""}")
            if (bargeIn == null) beep()
            val echoSource = ReadAloud.spokenText
            val heard = (if (bargeIn != null) bargeIn.finish() else listenOrJob(context, graph, conversationId))?.trim() ?: continue
            VoiceTrace.mark("heard", heard)
            // External speakers: the start of the recording may hold the tail of the agent's own voice.
            val cleaned = if (AudioRoute.external(context)) EchoFilter.stripEcho(heard, echoSource) else heard
            if (cleaned != heard) VoiceTrace.mark("echo_stripped", "«$heard» → «$cleaned»")
            if (heard.isNotBlank() && cleaned.isBlank()) continue // only echo: listen again without counting a silent round
            if (cleaned.isBlank()) {
                if (++emptyRounds >= MAX_EMPTY_ROUNDS) { finish("Modo conversación terminado por inactividad"); return }
                continue
            }
            emptyRounds = 0
            if (normalizeName(cleaned).trim(' ', '.', '!', '¡') in STOP_WORDS) { finish("Modo conversación terminado"); return }

            // 2-3. Send, wait for the agent and read the answer.
            runTurn(context, graph, conversationId, cleaned, shown = cleaned)
            VoiceTrace.endTurn()
        }
    }

    private suspend fun runTurn(context: Context, graph: AppGraph, conversationId: String, message: String, shown: String) {
        set(conversationId, Phase.THINKING, shown)
        if (graph.agent.runs.value[conversationId] != null) graph.agent.runs.first { it[conversationId] == null }
        VoiceTrace.mark("send")
        val spoken = HashSet<String>()
        graph.agent.send(conversationId, message)
        graph.agent.runs.first { it[conversationId] != null }
        VoiceTrace.mark("agent_start")
        // While the agent works, read at once the text that comes with tool calls ("Vale, miro el código…").
        coroutineScope {
            // Show the reply as it is written: persisted assistant text of this turn plus the live draft.
            val shown = launch {
                kotlinx.coroutines.flow.combine(graph.conversations.observe(conversationId), graph.agent.runs) { c, runs ->
                    val msgs = c?.messages.orEmpty()
                    val lastUser = msgs.indexOfLast { it.role == Role.USER }
                    val done = msgs.drop(lastUser + 1).filter { it.role == Role.ASSISTANT }
                        .flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text.trim() } }.filter { it.isNotEmpty() }
                    val draft = runs[conversationId]?.draftText?.trim().orEmpty()
                    (if (draft.isNotEmpty() && done.lastOrNull() != draft) done + draft else done).joinToString("\n\n")
                }.collect { setReply(it) }
            }
            val early = launch {
                graph.conversations.observe(conversationId).collect { c ->
                    val msgs = c?.messages.orEmpty()
                    val lastUser = msgs.indexOfLast { it.role == Role.USER }
                    msgs.drop(lastUser + 1)
                        .also { list ->
                            if (list.any { m -> m.role == Role.ASSISTANT && m.parts.any { it is Part.ToolCall && it.name in SCREEN_TOOLS } }) {
                                usingScreen.value = true
                            }
                        }
                        .filter { m -> m.role == Role.ASSISTANT && m.id !in spoken && m.parts.any { it is Part.ToolCall } }
                        .forEach { m ->
                            spoken += m.id
                            val text = m.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }.trim()
                            // Once the user has interrupted, nothing more of this turn is spoken.
                            if (text.isNotEmpty() && pendingBargeIn == null) {
                                VoiceTrace.mark("tts_early", "${text.length} caracteres")
                                if (ReadAloud.speaking.value != null) ReadAloud.speaking.first { it == null }
                                val key = "conv-early-${m.id}"
                                ReadAloud.speak(context, key, text, graph.settings.current.ttsVoice, graph.settings.current.ttsRatePercent)
                                // Listen while it speaks (same barge-in as the final answer), without blocking new text.
                                if (thinkingCapture?.dictation?.partial?.value.isNullOrBlank()) {
                                    graph.scope.launch { listenWhileSpeaking(graph, key)?.let { pendingBargeIn = it } }
                                }
                            }
                        }
                }
            }
            val listening = launch { listenWhileThinking(graph, conversationId) }
            graph.agent.runs.first { it[conversationId] == null }
            // The user was mid-phrase when the agent finished: that recording becomes their next turn.
            val capture = thinkingCapture
            listening.cancel()
            if (capture != null) {
                if (capture.dictation.partial.value.isNotBlank() && pendingBargeIn == null) {
                    pendingBargeIn = capture
                } else {
                    capture.dictation.stop()
                    capture.result.cancel()
                }
            }
            early.cancel()
            shown.cancel()
        }
        setReply(lastAnswer(graph, conversationId))
        VoiceTrace.mark("agent_end")
        val answer = lastAnswer(graph, conversationId, skip = spoken)
        // The user interrupted an early sentence: the turn ends here and their phrase is the next turn.
        if (answer.isNotBlank() && pendingBargeIn == null) {
            // Let the early sentence finish instead of cutting it.
            if (ReadAloud.speaking.value != null) ReadAloud.speaking.first { it == null }
            set(conversationId, Phase.SPEAKING)
            val key = "conv-${System.currentTimeMillis()}"
            VoiceTrace.mark("tts_request", "${answer.length} caracteres")
            ReadAloud.speak(context, key, answer, graph.settings.current.ttsVoice, graph.settings.current.ttsRatePercent)
            speakWithBargeIn(graph, conversationId, key)
            VoiceTrace.mark("tts_done")
        }
    }

    private fun setOverheard(text: String) {
        _state.value?.let { if (it.overheard != text) _state.value = it.copy(overheard = text) }
    }

    /** Recording open while the agent thinks or works (see [listenWhileThinking]). */
    @Volatile private var thinkingCapture: BargeIn? = null

    /**
     * While the agent thinks or works (not while it speaks: that has its own barge-in), keep listening (Claude only).
     * Each phrase the user says is queued for after the agent's current step, like the chat's queue button; speech
     * still in progress when the run ends becomes the next turn (handled by the caller).
     */
    private suspend fun listenWhileThinking(graph: AppGraph, conversationId: String) {
        if (pickEngine(graph) != VoiceEngine.CLAUDE) return
        while (true) {
            ReadAloud.speaking.first { it == null }
            if (pendingBargeIn != null) return
            val dictation = CloudDictation(graph, VoiceEngine.CLAUDE)
            val result = graph.scope.async { runCatching { dictation.run() }.getOrDefault("") }
            thinkingCapture = BargeIn(dictation, result)
            var lastText = ""
            var lastChange = System.currentTimeMillis()
            var complete = false
            try {
                while (!result.isCompleted) {
                    delay(50)
                    val text = dictation.partial.value
                    val now = System.currentTimeMillis()
                    if (text != lastText) { lastText = text; lastChange = now; setOverheard(text) }
                    // The agent started speaking before the user said anything: free the microphone for its barge-in.
                    if (text.isBlank() && ReadAloud.speaking.value != null) { dictation.stop(); break }
                    val ended = SENTENCE_END.containsMatchIn(text.trimEnd())
                    val still = now - lastChange
                    if (text.isNotBlank() && ((ended && still >= PUNCTUATED_STABLE_MS) || still >= UNPUNCTUATED_STABLE_MS)) {
                        VoiceTrace.mark("stop", "fin de frase (mientras piensa)")
                        complete = true
                        dictation.finishNow()
                    }
                }
                val said = result.await().trim()
                setOverheard("")
                if (complete && said.isNotBlank() && _state.value?.conversationId == conversationId) {
                    VoiceTrace.mark("queued_voice", said)
                    // Several phrases while it works pile up into one queued message.
                    val before = graph.agent.pending.value[conversationId]
                    graph.agent.queue(conversationId, if (before.isNullOrBlank()) said else "$before\n\n$said")
                }
            } finally {
                thinkingCapture = null
            }
        }
    }

    /** Live capture started while the agent was speaking, kept as the user's next turn. */
    private var pendingBargeIn: BargeIn? = null

    /**
     * A recording that began during the agent's speech. [finish] waits for the end of the phrase (Claude's
     * punctuation, like a normal turn) and returns the whole text, beginning included.
     */
    private class BargeIn(val dictation: CloudDictation, val result: kotlinx.coroutines.Deferred<String>) {
        suspend fun finish(): String {
            var lastText = ""
            var lastChange = System.currentTimeMillis()
            while (!result.isCompleted) {
                delay(50)
                val text = dictation.partial.value
                val now = System.currentTimeMillis()
                if (text != lastText) { lastText = text; lastChange = now }
                ConversationMode._state.value?.let { if (it.phase == Phase.LISTENING) ConversationMode._state.value = it.copy(partial = text) }
                ConversationMode.level.value = dictation.level.value
                val ended = SENTENCE_END.containsMatchIn(text.trimEnd())
                val still = now - lastChange
                if (text.isNotBlank() && ((ended && still >= PUNCTUATED_STABLE_MS) || still >= UNPUNCTUATED_STABLE_MS)) {
                    VoiceTrace.mark("stop", "fin de frase (interrupción)")
                    dictation.finishNow()
                }
            }
            return result.await()
        }
    }

    /**
     * Waits for the answer [key] to finish while listening with echo cancellation (Claude only). If the
     * transcription returns words, the user is talking: the voice stops, the turn ends and that recording
     * becomes the next user turn. Tools already running in the background keep going.
     */
    private suspend fun speakWithBargeIn(graph: AppGraph, conversationId: String, key: String) {
        listenWhileSpeaking(graph, key)?.let { pendingBargeIn = it }
    }

    /**
     * Waits until the speech [key] ends while transcribing the microphone with echo cancellation (Claude only).
     * Returns the live recording when the user started talking over it (the voice has been stopped), else null.
     */
    private suspend fun listenWhileSpeaking(graph: AppGraph, key: String): BargeIn? {
        if (pickEngine(graph) != VoiceEngine.CLAUDE) { ReadAloud.speaking.first { it != key }; return null }
        // Over car or Bluetooth speakers the phone's echo canceller cannot remove the answer, so the microphone hears
        // it: words matching what the agent is saying are its echo and do not count as the user talking.
        val external = AudioRoute.external(graph.app)
        val spoken = ReadAloud.spokenText
        if (ReadAloud.speaking.value != key) return null
        val dictation = CloudDictation(graph, VoiceEngine.CLAUDE, echoCancel = true)
        val result = graph.scope.async { runCatching { dictation.run() }.getOrDefault("") }
        val heard = try {
            var echoLogged = ""
            kotlinx.coroutines.flow.combine(ReadAloud.speaking, dictation.partial) { s, p -> s to p }
                .first { (s, p) ->
                    if (s != key) return@first true
                    if (p.isBlank()) return@first false
                    if (!external || EchoFilter.isUserSpeech(p, spoken)) return@first true
                    if (p != echoLogged) { echoLogged = p; VoiceTrace.mark("echo_ignored", p) }
                    false
                }
        } catch (e: CancellationException) {
            dictation.stop(); result.cancel(); throw e
        }
        val interrupted = heard.first == key && heard.second.isNotBlank() && _state.value != null
        return if (interrupted) {
            VoiceTrace.mark("barge_in", heard.second)
            ReadAloud.stop()
            // Show what the user says as they go on (the agent may still be working until the turn ends).
            graph.scope.launch {
                while (!result.isCompleted && _state.value != null) {
                    if (_state.value?.phase != Phase.LISTENING) setOverheard(dictation.partial.value)
                    delay(100)
                }
            }
            BargeIn(dictation, result)
        } else {
            dictation.stop()
            result.cancel()
            null
        }
    }

    /** Message sent on the user's behalf when background jobs finish. */
    private fun jobNotice(jobs: List<ShellJob>): String = buildString {
        append("[Aviso automático de Agentr, no lo ha dicho el usuario] Han terminado trabajos de shell en segundo plano: ")
        append(jobs.joinToString("; ") { "${it.id} (${it.status()}, `${it.command.take(80)}`)" })
        append(". Revisa su salida con shell_output y cuéntale al usuario el resultado en una o dos frases.")
    }

    /**
     * Listens; returns null (without sending anything) when a background job of this conversation finishes
     * before the user has started speaking, so the loop can report it.
     */
    private suspend fun listenOrJob(context: Context, graph: AppGraph, conversationId: String): String? = coroutineScope {
        val listening = async { listen(context, graph, conversationId) }
        val watcher = launch {
            while (true) {
                delay(500)
                if (ShellJobs.unreported(conversationId).isNotEmpty() && _state.value?.partial.isNullOrBlank()) {
                    currentDictation?.stop()
                    listening.cancel()
                    break
                }
            }
        }
        try {
            listening.await()
        } catch (e: CancellationException) {
            if (!isActive) throw e
            null
        } finally {
            watcher.cancel()
        }
    }

    private fun set(id: String, phase: Phase, partial: String = "") {
        // A new listening clears the previous reply; thinking/speaking keep it on screen.
        _state.value = _state.value?.copy(
            phase = phase,
            partial = partial,
            reply = if (phase == Phase.LISTENING) "" else _state.value?.reply.orEmpty(),
            overheard = if (phase == Phase.LISTENING) "" else _state.value?.overheard.orEmpty(),
        )
            ?: State(id, phase, partial)
    }

    private fun setReply(text: String) {
        _state.value?.let { if (it.reply != text) _state.value = it.copy(reply = text) }
    }

    /** Text of the assistant messages after the last user message. */
    private fun lastAnswer(graph: AppGraph, conversationId: String, skip: Set<String> = emptySet()): String {
        val messages = graph.conversations.get(conversationId)?.messages.orEmpty()
        val lastUser = messages.indexOfLast { it.role == Role.USER }
        return messages.drop(lastUser + 1).filter { it.role == Role.ASSISTANT && it.id !in skip }
            .flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text } }
            .joinToString("\n\n").trim()
    }

    // ---- Listening ---------------------------------------------------------------------------------

    /** Cloud engine (Claude, then Codex, then Gemini) when signed in; otherwise the system recognizer. */
    private fun pickEngine(graph: AppGraph): VoiceEngine {
        val auth = graph.auth.state.value
        val preferred = graph.settings.current.voiceEngine
        return when {
            preferred == VoiceEngine.CLAUDE && auth.claude != null -> VoiceEngine.CLAUDE
            preferred == VoiceEngine.CODEX && auth.codex != null -> VoiceEngine.CODEX
            preferred == VoiceEngine.GEMINI && (auth.google != null || auth.geminiKeyHint != null) -> VoiceEngine.GEMINI
            auth.claude != null -> VoiceEngine.CLAUDE
            auth.codex != null -> VoiceEngine.CODEX
            auth.google != null || auth.geminiKeyHint != null -> VoiceEngine.GEMINI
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
            val useEndpoint = engine == VoiceEngine.CLAUDE
            val silenceEnd = if (useEndpoint) CLAUDE_FALLBACK_SILENCE_MS else SILENCE_END_MS
            val watcher = launch {
                val started = System.currentTimeMillis()
                var lastActivity = started
                var heardSpeech = false
                var lastPartial = ""
                var lastTextChange = started
                var lastVoice = 0L
                while (true) {
                    delay(50)
                    val now = System.currentTimeMillis()
                    val partial = dictation.partial.value
                    level.value = dictation.level.value
                    if (partial != lastPartial) { lastPartial = partial; lastActivity = now; lastTextChange = now; if (partial.isNotBlank()) heardSpeech = true }
                    if (dictation.level.value > SPEECH_LEVEL) { lastActivity = now; lastVoice = now; heardSpeech = true }
                    _state.value?.let { if (it.phase == Phase.LISTENING) _state.value = it.copy(partial = partial) }
                    // Claude punctuates each phrase when it ends: send once the text ends a sentence and stays still.
                    if (useEndpoint && partial.isNotBlank()) {
                        val ended = SENTENCE_END.containsMatchIn(partial.trimEnd())
                        val still = now - lastTextChange
                        val quiet = now - lastVoice >= MIC_QUIET_MS
                        if (ended && still >= PUNCTUATED_STABLE_MS && quiet) { VoiceTrace.mark("stop", "puntuación + ${still} ms sin cambios"); dictation.finishNow(); break }
                        if (!ended && still >= UNPUNCTUATED_STABLE_MS && quiet) { VoiceTrace.mark("stop", "sin puntuación, ${still} ms sin cambios"); dictation.finishNow(); break }
                    }
                    if (heardSpeech && now - lastActivity > silenceEnd) { VoiceTrace.mark("stop", "silencio por volumen"); dictation.stop(); break }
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

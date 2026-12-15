package com.agentr.voice

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import com.agentr.AppGraph
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.core.settings.VoiceEngine
import com.agentr.tools.normalizeName
import com.agentr.tools.shell.ShellJob
import com.agentr.tools.shell.ShellJobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/**
 * Hands-free conversation: the microphone ([VoiceInput], one continuous session) stays on for the whole mode, and
 * every phrase the user says is handled by a single rule, according to what the agent is doing:
 *
 * - LISTENING (the agent is idle): the phrase is sent as the user's next message.
 * - SPEAKING: the agent stops talking and the phrase is sent (barge-in); the tools still running keep going.
 * - THINKING (the agent works): the phrase is queued for after the agent's current step (like the chat's queue
 *   button); several phrases join into one queued message.
 *
 * The live transcript is [State.heard] in every phase. Runs on the app scope (it survives leaving the chat) while
 * [ConversationService] keeps the microphone allowed in the background.
 */
object ConversationMode {
    enum class Phase { LISTENING, THINKING, SPEAKING }

    data class State(
        val conversationId: String,
        val phase: Phase,
        /** What the user is saying right now (live), in any phase. */
        val heard: String = "",
        /** The user's last message of this turn (shown while the agent works). */
        val said: String = "",
        val engine: String = "",
        /** Agent's reply of this turn as it arrives (streamed text, early sentences and the final answer). */
        val reply: String = "",
    )

    private val _state = MutableStateFlow<State?>(null)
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

    /** Microphone level 0..1 (for visuals). */
    val level = MutableStateFlow(0f)
    /** Last reason the mode ended, for a snackbar (consumed by the UI). */
    val lastEnd = MutableStateFlow<String?>(null)

    private var job: Job? = null
    private var mic: VoiceInput.Session? = null
    private var appContext: Context? = null

    fun isActive(conversationId: String) = _state.value?.conversationId == conversationId
    val activeConversationId: String? get() = _state.value?.conversationId

    private const val IDLE_MS = 5 * 60_000L
    private val STOP_WORDS = setOf("para", "parar", "terminar", "termina", "fin", "salir", "adios", "stop", "basta")

    fun start(context: Context, graph: AppGraph, conversationId: String) {
        stop(null)
        usingScreen.value = false
        val engine = pickEngine(graph)
        _state.value = State(conversationId, Phase.LISTENING, engine = engine.label)
        ConversationService.start(context)
        appContext = context.applicationContext
        AudioRoute.enterCall(context.applicationContext)
        val session = VoiceInput.startContinuous(context.applicationContext, graph, engine)
        mic = session
        job = graph.scope.launch {
            val mirror = launch {
                launch { session.text.collect { t -> update { it.copy(heard = t) } } }
                launch { session.level.collect { level.value = it } }
            }
            try {
                run(context.applicationContext, graph, conversationId, session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish("Modo conversación detenido: ${e.message ?: "error"}")
            } finally {
                mirror.cancel()
            }
        }
    }

    /** Ends the mode (button, notification or voice command). */
    fun stop(reason: String? = "Modo conversación terminado") {
        val j = job
        job = null
        mic?.let(VoiceInput::cancel)
        mic = null
        j?.cancel()
        if (_state.value != null) finish(reason)
    }

    /** Tap while it speaks: shut up and listen. */
    fun interrupt() {
        if (_state.value?.phase == Phase.SPEAKING) ReadAloud.stop()
    }

    private fun finish(reason: String?) {
        ReadAloud.stop()
        appContext?.let(AudioRoute::exitCall)
        appContext = null
        mic?.let(VoiceInput::cancel)
        mic = null
        usingScreen.value = false
        _state.value = null
        lastEnd.value = reason
    }

    private inline fun update(change: (State) -> State) {
        _state.value?.let { _state.value = change(it) }
    }

    // ---- The loop ----------------------------------------------------------------------------------------------

    /** Messages the loop must send to the agent: the user's phrases (or a background-job notice). */
    private sealed interface Next {
        data class Say(val text: String) : Next
        data class Jobs(val jobs: List<ShellJob>) : Next
    }

    private suspend fun run(context: Context, graph: AppGraph, conversationId: String, session: VoiceInput.Session) {
        // Phrases to send as the next turn (barge-ins and phrases said while idle land here).
        val next = Channel<String>(Channel.UNLIMITED)
        kotlinx.coroutines.coroutineScope {
            // The one rule for everything the user says.
            launch {
                for (phrase in session.phrases) {
                    VoiceTrace.mark("heard", phrase)
                    val external = AudioRoute.echoRisk(context)
                    val spokenNow = ReadAloud.spokenText
                    VoiceTrace.mark("echo_check", "externo=$external fase=${_state.value?.phase} recordado=${EchoFilter.words(spokenNow).size} palabras")
                    val clean = if (external) EchoFilter.stripEcho(phrase, spokenNow) else phrase
                    if (clean != phrase) VoiceTrace.mark("echo_filtered", if (clean.isBlank()) "todo era eco" else "queda: $clean")
                    else if (!external) VoiceTrace.mark("echo_off", "auriculares: sin filtro")
                    if (clean.isBlank()) continue
                    if (normalizeName(clean).trim(' ', '.', '!', '¡') in STOP_WORDS) {
                        finish("Modo conversación terminado")
                        return@launch
                    }
                    when (_state.value?.phase) {
                        Phase.THINKING -> {
                            VoiceTrace.mark("queued_voice", clean)
                            val before = graph.agent.pending.value[conversationId]
                            graph.agent.queue(conversationId, if (before.isNullOrBlank()) clean else "$before\n\n$clean")
                        }
                        Phase.SPEAKING -> {
                            VoiceTrace.mark("barge_in", clean)
                            ReadAloud.stop()
                            next.send(clean)
                        }
                        else -> next.send(clean)
                    }
                }
                // The microphone failed for good.
                finish("Modo conversación detenido: no se pudo usar el micrófono")
            }
            // While the agent speaks, a phrase already underway means the user is talking: stop the voice at once.
            launch {
                combine(ReadAloud.speaking, session.text) { speaking, text -> speaking != null && text.isNotBlank() }
                    .collect { talkingOver ->
                        if (talkingOver && _state.value?.phase == Phase.SPEAKING) {
                            val text = session.text.value
                            // External speakers: only words the agent is not saying count (the voice may be just starting).
                            if (!AudioRoute.echoRisk(context) || (ReadAloud.spokenText.isNotBlank() && EchoFilter.isUserSpeech(text, ReadAloud.spokenText))) {
                                VoiceTrace.mark("barge_in", text)
                                ReadAloud.stop()
                            }
                        }
                    }
            }

            while (true) {
                setPhase(Phase.LISTENING)
                VoiceTrace.newTurn("motor: ${session.engine.label}")
                beep()
                // Wait for what comes first: the user's phrase, a finished background job, or a long silence.
                val item: Next = kotlinx.coroutines.coroutineScope {
                    val jobs = async {
                        while (true) {
                            val done = ShellJobs.unreported(conversationId)
                            if (done.isNotEmpty()) return@async done
                            delay(500)
                        }
                        @Suppress("UNREACHABLE_CODE") emptyList<ShellJob>()
                    }
                    val picked: Next = select {
                        next.onReceive { Next.Say(it) }
                        jobs.onAwait { Next.Jobs(it) }
                        onTimeout(IDLE_MS) { Next.Say("") }
                    }
                    jobs.cancel()
                    picked
                }
                when (item) {
                    is Next.Jobs -> {
                        item.jobs.forEach { it.reported = true }
                        turn(context, graph, conversationId, jobNotice(item.jobs), shown = "(aviso: terminó ${item.jobs.joinToString { it.id }})")
                    }
                    is Next.Say -> {
                        if (item.text.isBlank()) {
                            finish("Modo conversación terminado por inactividad")
                            return@coroutineScope
                        }
                        turn(context, graph, conversationId, item.text, shown = item.text)
                    }
                }
                VoiceTrace.endTurn()
            }
        }
    }

    /** Sends [message], follows the agent until it finishes and reads the reply aloud (interruptible). */
    private suspend fun turn(context: Context, graph: AppGraph, conversationId: String, message: String, shown: String) {
        update { it.copy(phase = Phase.THINKING, said = shown, reply = "") }
        if (graph.agent.runs.value[conversationId] != null) graph.agent.runs.first { it[conversationId] == null }
        VoiceTrace.mark("send")
        // This turn's reply is every assistant message after this point (messages queued meanwhile included).
        val start = graph.conversations.get(conversationId)?.messages?.size ?: 0
        graph.agent.send(conversationId, message)
        graph.agent.runs.first { it[conversationId] != null }
        VoiceTrace.mark("agent_start")
        if (ReadAloud.speaking.value != null) ReadAloud.speaking.first { it == null }
        var key = "conv-${System.currentTimeMillis()}"
        // The reply is read while it is written: each finished sentence goes to the voice at once. Once the user
        // talks over it (ReadAloud.stop), the rest of that reply is no longer read; but if what they said is queued
        // into this same run (a new user message), the answer to it is read again from there.
        var started = false
        var interrupted = false
        var lastReply = ""
        var base = 0
        var users = 1
        kotlinx.coroutines.coroutineScope {
            // Persisted assistant text of this turn plus the live draft: shown on screen and fed to the voice.
            val reader = launch {
                combine(graph.conversations.observe(conversationId), graph.agent.runs) { c, runs ->
                    val turnMessages = c?.messages.orEmpty().drop(start)
                    if (turnMessages.any { m -> m.role == Role.ASSISTANT && m.parts.any { it is Part.ToolCall && it.name in SCREEN_TOOLS } }) {
                        usingScreen.value = true
                    }
                    fun texts(ms: List<com.agentr.core.model.ChatMessage>) = ms.filter { it.role == Role.ASSISTANT }
                        .flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text.trim() } }.filter { it.isNotEmpty() }
                    val done = texts(turnMessages)
                    val draft = runs[conversationId]?.draftText?.trim().orEmpty()
                    val doneText = done.joinToString("\n\n")
                    // Where the reply to the latest user message (a queued one, after the first) starts in the text.
                    val lastUser = turnMessages.indexOfLast { it.role == Role.USER }
                    val before = texts(turnMessages.take(lastUser.coerceAtLeast(0))).joinToString("\n\n")
                    val segment = if (before.isEmpty()) 0 else before.length + 2
                    val userCount = turnMessages.count { it.role == Role.USER }
                    // Saved messages are final: their last sentence is read even without anything after it.
                    val text = if (draft.isNotEmpty() && done.lastOrNull() != draft) {
                        if (doneText.isEmpty()) draft else "$doneText\n\n$draft"
                    } else doneText
                    Reply(text, doneText.length, userCount, segment)
                }.collect { (r, settled, userCount, segment) ->
                    lastReply = r
                    update { it.copy(reply = r) }
                    if (userCount > users) {
                        users = userCount
                        if (interrupted || (started && ReadAloud.speaking.value != key)) {
                            // The user talked over the reply and their words reached this run: read the new answer.
                            interrupted = false
                            started = false
                            base = segment
                            key = "conv-${System.currentTimeMillis()}"
                        }
                    }
                    if (interrupted || r.length <= base || r.substring(base).isBlank()) return@collect
                    if (!started) {
                        val s = graph.settings.current
                        if (!ReadAloud.beginStream(context, key, s.ttsVoice, s.ttsRatePercent)) { interrupted = true; return@collect }
                        started = true
                        VoiceTrace.mark("tts_request", "streaming")
                    }
                    if (ReadAloud.speaking.value != key) { interrupted = true; return@collect }
                    ReadAloud.feedStream(key, r.substring(base), (settled - base).coerceAtLeast(0))
                }
            }
            // SPEAKING while the voice sounds, THINKING while the agent works in silence.
            val phase = launch {
                ReadAloud.voiceBusy.collect { busy ->
                    update {
                        when {
                            busy && it.phase == Phase.THINKING -> it.copy(phase = Phase.SPEAKING)
                            !busy && it.phase == Phase.SPEAKING -> it.copy(phase = Phase.THINKING)
                            else -> it
                        }
                    }
                }
            }
            graph.agent.runs.first { it[conversationId] == null }
            reader.cancel()
            VoiceTrace.mark("agent_end")
            val answer = lastAnswer(graph, conversationId, start)
            update { it.copy(reply = answer) }
            if (started && !interrupted && ReadAloud.speaking.value == key) {
                // The final text, in case the last draft update was missed; then wait for the voice to finish.
                val full = if (answer.startsWith(lastReply)) answer else lastReply
                ReadAloud.endStream(key, full.substring(base.coerceAtMost(full.length)))
                update { it.copy(phase = Phase.SPEAKING) }
                ReadAloud.speaking.first { it != key }
                VoiceTrace.mark("tts_done")
            }
            phase.cancel()
        }
    }

    /** Reads [text] aloud and waits for it (or for the user to talk over it). Phase is SPEAKING meanwhile. */
    private suspend fun speak(context: Context, graph: AppGraph, key: String, text: String) {
        if (ReadAloud.speaking.value != null) ReadAloud.speaking.first { it == null }
        val previous = _state.value?.phase ?: return
        update { it.copy(phase = Phase.SPEAKING) }
        VoiceTrace.mark("tts_request", "${text.length} caracteres")
        val s = graph.settings.current
        ReadAloud.speak(context, key, text, s.ttsVoice, s.ttsRatePercent)
        ReadAloud.speaking.first { it != key }
        VoiceTrace.mark("tts_done")
        // Early sentences are spoken while the agent still works: back to THINKING after them.
        update { if (it.phase == Phase.SPEAKING) it.copy(phase = previous) else it }
    }

    private fun setPhase(phase: Phase) {
        update { it.copy(phase = phase, said = if (phase == Phase.LISTENING) "" else it.said, reply = if (phase == Phase.LISTENING) "" else it.reply) }
    }

    /** Message sent on the user's behalf when background jobs finish. */
    private fun jobNotice(jobs: List<ShellJob>): String = buildString {
        append("[Aviso automático de Agentr, no lo ha dicho el usuario] Han terminado trabajos de shell en segundo plano: ")
        append(jobs.joinToString("; ") { "${it.id} (${it.status()}, `${it.command.take(80)}`)" })
        append(". Revisa su salida con shell_output y cuéntale al usuario el resultado en una o dos frases.")
    }

    /** This turn's reply so far: [text], its saved (final) prefix length, user messages seen and where the latest answer starts. */
    private data class Reply(val text: String, val settled: Int, val users: Int, val segment: Int)

    /** Text of the assistant messages after the last user message. */
    private fun lastAnswer(graph: AppGraph, conversationId: String, start: Int): String {
        val messages = graph.conversations.get(conversationId)?.messages.orEmpty()
        return messages.drop(start).filter { it.role == Role.ASSISTANT }
            .flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text.trim() } }.filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    /** Cloud engine (the preferred one, else Claude, Codex, Gemini) when signed in; otherwise the system recognizer. */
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

    private fun beep() = runCatching {
        ToneGenerator(AudioManager.STREAM_MUSIC, 40).apply { startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
            .also { Thread { Thread.sleep(300); it.release() }.start() }
    }
}

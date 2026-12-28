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
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import com.agentr.agent.AgentManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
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
 * With a [TalkHold] (the agent's let_user_talk tool) the phrases are first joined in [State.held], and only the whole
 * message goes through that rule.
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
        /** The user asked to talk with pauses: when their message is over. */
        val hold: TalkHold? = null,
        /** What they have said so far of the message being held. */
        val held: String = "",
        /** The agent hangs up (hang_up tool) when this turn ends, unless the user says something first. */
        val ending: Boolean = false,
    ) {
        /** The whole message being said, live. */
        val saying: String get() = joinSaid(held, heard)
    }

    private fun joinSaid(before: String, more: String) = listOf(before, more).filter { it.isNotBlank() }.joinToString(" ")

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    /**
     * Tools that read or change what is on screen (UI control, screenshots, opening apps, intents, dialogs…).
     * When the agent calls one, the full-screen assistant overlay gets out of the way and the bubble takes over.
     */
    private val SCREEN_TOOLS = setOf(
        "read_screen", "screen_act", "find_elements", "take_screenshot", "ocr_screen", "tap", "long_press", "double_tap", "type_text",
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
    /** Between a phrase leaving the live text and its arrival as a finished one. */
    private const val SETTLE_MS = 500L
    /** Before hanging up: Bluetooth headphones play the last words with some delay. */
    private const val HANG_UP_MS = 600L

    /** When the live text last changed, and when it last had a new word. */
    @Volatile private var lastTextAt = 0L
    @Volatile private var lastWordAt = 0L
    /** "Send now" was tapped with a phrase still being said. */
    @Volatile private var sendRequested = false

    /** Sets (or removes, with null) how the user's messages end; false when the mode is not on in [conversationId]. */
    fun setHold(conversationId: String, hold: TalkHold?): Boolean {
        if (!isActive(conversationId)) return false
        update { it.copy(hold = hold) }
        return true
    }

    /** Ends the mode once the current turn has finished and been read; false when it is not on in [conversationId]. */
    fun endAfterTurn(conversationId: String): Boolean {
        if (!isActive(conversationId)) return false
        update { it.copy(ending = true) }
        return true
    }

    /** Sends the message being held without waiting for its phrase. */
    fun sendNow() {
        if (_state.value?.saying.isNullOrBlank()) return
        sendRequested = true
        mic?.segment?.takeIf { mic?.text?.value?.isNotBlank() == true }?.finishNow()
    }

    /** Takes the held message out, once; a hold for a single message goes with it. */
    private fun takeHeld(): String {
        var message = ""
        _state.update { s ->
            message = s?.held.orEmpty()
            s?.copy(held = "", hold = s.hold?.takeIf { it.everyMessage })
        }
        return message
    }
    private val STOP_WORDS = setOf("para", "parar", "terminar", "termina", "fin", "salir", "adios", "stop", "basta")

    fun start(context: Context, graph: AppGraph, conversationId: String) {
        stop(null)
        usingScreen.value = false
        sendRequested = false
        val engine = pickEngine(graph)
        _state.value = State(conversationId, Phase.LISTENING, engine = engine.label)
        ConversationService.start(context)
        appContext = context.applicationContext
        AudioRoute.enterCall(context.applicationContext)
        AmbientMusic.start(graph)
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
        AmbientMusic.stop()
        appContext?.let(AudioRoute::exitCall)
        appContext = null
        mic?.let(VoiceInput::cancel)
        mic = null
        usingScreen.value = false
        _state.value = null
        lastEnd.value = reason
    }

    private inline fun update(change: (State) -> State) {
        _state.update { s -> s?.let { change(it) } }
    }

    // ---- The loop ----------------------------------------------------------------------------------------------

    /** Messages the loop must send to the agent: the user's phrases (or a background-job notice). */
    private sealed interface Next {
        data class Say(val text: String) : Next
        data class Jobs(val jobs: List<ShellJob>) : Next
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // Channel.isEmpty
    private suspend fun run(context: Context, graph: AppGraph, conversationId: String, session: VoiceInput.Session) {
        // Phrases to send as the next turn (barge-ins and phrases said while idle land here).
        val next = Channel<String>(Channel.UNLIMITED)

        /** A whole message of the user, according to what the agent is doing. */
        suspend fun deliver(message: String) {
            when (_state.value?.phase) {
                Phase.THINKING -> {
                    VoiceTrace.mark("queued_voice", message)
                    val before = graph.agent.pending.value[conversationId]
                    graph.agent.queue(conversationId, if (before.isNullOrBlank()) message else "$before\n\n$message")
                }
                Phase.SPEAKING -> {
                    VoiceTrace.mark("barge_in", message)
                    ReadAloud.stop()
                    next.send(message)
                }
                else -> next.send(message)
            }
        }

        suspend fun release(why: String) {
            val message = takeHeld()
            sendRequested = false
            if (message.isBlank()) return
            VoiceTrace.mark("hold_release", why)
            deliver(message)
        }

        kotlinx.coroutines.coroutineScope {
            launch {
                session.text.collect { t ->
                    lastTextAt = System.currentTimeMillis()
                    if (t.isNotBlank()) lastWordAt = lastTextAt
                }
            }
            // The one rule for everything the user says.
            launch {
                for (phrase in session.phrases) {
                    VoiceTrace.mark("heard", phrase)
                    // The agent's own voice never gets here: call audio lets the platform echo canceller remove it.
                    val clean = phrase.trim()
                    if (clean.isEmpty()) continue
                    val s = _state.value ?: return@launch
                    // Inside a held message a lone "para" is just a pause after that word.
                    if (s.held.isBlank() && normalizeName(clean).trim(' ', '.', '!', '¡') in STOP_WORDS) {
                        finish("Modo conversación terminado")
                        return@launch
                    }
                    if (s.hold == null && s.held.isBlank()) {
                        deliver(clean)
                        continue
                    }
                    update { it.copy(held = joinSaid(it.held, clean)) }
                    val held = _state.value ?: return@launch
                    if (sendRequested || held.hold == null || held.hold.releasedBy(held.held)) release("frase")
                    else VoiceTrace.mark("held", clean)
                }
                // The microphone failed for good.
                finish("Modo conversación detenido: no se pudo usar el micrófono")
            }
            // A held message also ends by hand, or after a long silence.
            launch {
                while (true) {
                    delay(250)
                    val s = _state.value ?: return@launch
                    val now = System.currentTimeMillis()
                    if (session.text.value.isNotBlank() || now - lastTextAt < SETTLE_MS) continue
                    when {
                        s.held.isBlank() -> sendRequested = false
                        s.hold == null || sendRequested -> release("a mano")
                        now - lastWordAt >= s.hold.timeoutMs -> release("tiempo máximo")
                    }
                }
            }
            // While the agent speaks, words from the transcription mean the user is talking: stop the voice at once. Noise
            // alone never does.
            launch {
                combine(ReadAloud.speaking, session.text) { speaking, text -> speaking != null && text.isNotBlank() }
                    .collect { talkingOver ->
                        if (talkingOver && _state.value?.phase == Phase.SPEAKING) {
                            VoiceTrace.mark("barge_in", session.text.value)
                            ReadAloud.stop()
                        }
                    }
            }

            while (true) {
                setPhase(Phase.LISTENING)
                VoiceTrace.newTurn("motor: ${session.engine.label}")
                if (_state.value?.held.isNullOrBlank()) beep()
                // Wait for what comes first: the user's message, a finished background job, or a long silence.
                val item: Next = kotlinx.coroutines.coroutineScope {
                    val other = async { jobsOrIdle(conversationId, session) }
                    val picked: Next = select {
                        next.onReceive { Next.Say(it) }
                        other.onAwait { it }
                    }
                    other.cancel()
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
                if (_state.value?.ending == true) {
                    delay(HANG_UP_MS)
                    val talking = !next.isEmpty || _state.value?.saying?.isNotBlank() == true || System.currentTimeMillis() - lastTextAt < SETTLE_MS
                    if (!talking) {
                        stop()
                        return@coroutineScope
                    }
                    update { it.copy(ending = false) }
                }
            }
        }
    }

    /** Finished background jobs, or an empty phrase after a long silence; never while the user is saying something. */
    private suspend fun jobsOrIdle(conversationId: String, session: VoiceInput.Session): Next {
        val since = System.currentTimeMillis()
        while (true) {
            if (session.text.value.isBlank() && _state.value?.held.isNullOrBlank()) {
                val done = ShellJobs.unreported(conversationId)
                if (done.isNotEmpty()) return Next.Jobs(done)
                if (System.currentTimeMillis() - maxOf(since, lastTextAt) > IDLE_MS) return Next.Say("")
            }
            delay(500)
        }
    }

    /** Sends [message], follows the agent until it finishes and reads the reply aloud while it is written (interruptible). */
    private suspend fun turn(context: Context, graph: AppGraph, conversationId: String, message: String, shown: String) {
        update { it.copy(phase = Phase.THINKING, said = shown, reply = "") }
        if (graph.agent.runs.value[conversationId] != null) graph.agent.runs.first { it[conversationId] == null }
        if (ReadAloud.speaking.value != null) ReadAloud.speaking.first { it == null }
        // The reply as the model writes it: one text that only grows, and a pointer up to where it went to the voice.
        // Each finished sentence goes to the voice once (the voice queues them). If the user talks over it, the rest
        // of that answer is dropped; if their words reach this same run, the answer to them is read from there.
        val text = StringBuilder()
        val all = StringBuilder()
        var sent = 0
        var key = "conv-${System.currentTimeMillis()}"
        var started = false
        var interrupted = false
        // The message being written has already got the voice ready.
        var prepared = false

        /** The user is in the middle of a held message: the rest of the answer stays written, not read over them. */
        fun yieldToUser() {
            if (interrupted || _state.value?.held.isNullOrBlank()) return
            interrupted = true
            if (started && ReadAloud.speaking.value == key) ReadAloud.stop()
        }

        /** Opens the reading, or its next message, as soon as text starts to arrive: connecting takes most of a second. */
        suspend fun prepareVoice() {
            yieldToUser()
            if (interrupted || prepared) return
            prepared = true
            if (started) { ReadAloud.prepare(key); return }
            val s = graph.settings.current
            if (!ReadAloud.beginStream(context, key, s.ttsVoice, s.ttsRatePercent)) { interrupted = true; return }
            started = true
            VoiceTrace.mark("tts_request", "streaming")
        }

        suspend fun toVoice(everything: Boolean) {
            yieldToUser()
            if (interrupted) return
            if (started && ReadAloud.speaking.value != key) { interrupted = true; return }
            val end = if (everything) text.length else SpeechText.completedPrefix(text.toString(), sent)
            if (end <= sent) return
            val piece = text.substring(sent, end)
            sent = end
            if (piece.isBlank()) return
            prepareVoice()
            if (interrupted) return
            // Safe mode: the user hears the boxes' values where the text points to them (the model never gets them).
            ReadAloud.say(key, com.agentr.safety.SafePolicy.renderSlots(piece, marked = false) { id ->
                graph.safety.boxes.content(conversationId, id)
            })
        }

        kotlinx.coroutines.coroutineScope {
            // Subscribed before sending, so no text is missed.
            val reader = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                graph.agent.replyEvents.filter { it.conversationId == conversationId }
                    .takeWhile { it !is AgentManager.ReplyEvent.RunEnd }
                    .collect { ev ->
                        when (ev) {
                            is AgentManager.ReplyEvent.Text -> {
                                text.append(ev.text)
                                all.append(ev.text)
                                update { it.copy(reply = all.toString().trim()) }
                                if (ev.text.isNotBlank()) prepareVoice()
                                toVoice(everything = false)
                            }
                            // The message is complete: read it to its end now, while the tools run. The next one queues after it.
                            is AgentManager.ReplyEvent.StepEnd -> {
                                toVoice(everything = true)
                                if (prepared && !interrupted) ReadAloud.flush(key)
                                prepared = false
                                text.append("\n\n")
                                all.append("\n\n")
                            }
                            is AgentManager.ReplyEvent.UserMessage -> {
                                // They said something else before the agent hung up: it has to decide again.
                                update { it.copy(ending = false) }
                                if (interrupted || (started && ReadAloud.speaking.value != key)) {
                                    interrupted = false
                                    started = false
                                    prepared = false
                                    text.setLength(0)
                                    sent = 0
                                    key = "conv-${System.currentTimeMillis()}"
                                }
                            }
                            is AgentManager.ReplyEvent.RunEnd -> Unit
                        }
                    }
            }
            // The overlay moves aside while the agent uses screen tools.
            val screen = launch {
                graph.conversations.observe(conversationId).collect { c ->
                    val lastUser = c?.messages.orEmpty().indexOfLast { it.role == Role.USER }
                    if (c?.messages.orEmpty().drop(lastUser + 1).any { m -> m.role == Role.ASSISTANT && m.parts.any { it is Part.ToolCall && it.name in SCREEN_TOOLS } }) {
                        usingScreen.value = true
                    }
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
            VoiceTrace.mark("send")
            graph.agent.send(conversationId, message)
            VoiceTrace.mark("agent_start")
            reader.join()
            screen.cancel()
            VoiceTrace.mark("agent_end")
            toVoice(everything = true)
            if (started && !interrupted && ReadAloud.speaking.value == key) {
                ReadAloud.endStream(key)
                update { it.copy(phase = Phase.SPEAKING) }
                ReadAloud.speaking.first { it != key }
                VoiceTrace.mark("tts_done")
            }
            phase.cancel()
        }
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

    /** Call audio like everything else in the mode: media sound would pull a Bluetooth headset out of the call. */
    private fun beep() = runCatching {
        ToneGenerator(AudioManager.STREAM_VOICE_CALL, 40).apply { startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
            .also { Thread { Thread.sleep(300); it.release() }.start() }
    }
}
